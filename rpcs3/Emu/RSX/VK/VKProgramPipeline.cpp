#include "stdafx.h"
#include "Utilities/mutex.h"
#include "VKProgramPipeline.h"
#include "VKResourceManager.h"
#include "vkutils/descriptors.h"
#include "vkutils/device.h"
#include "vkutils/image.h"
#include "vkutils/sampler.h"

#include "../Program/SPIRVCommon.h"

#include <atomic>
#include <cstdlib>
#include <map>
#include <unordered_set>
#include <utility>
#include <mutex>

namespace vk
{
	// ARMSX3: game pipelines the driver failed to create, whose draws were skipped (try_link)
	std::atomic<u32> g_skipped_pipelines = 0;

	// Set when that happens on Qualcomm's own driver, for the app's notice suggesting Turnip
	// (_armsx3_takeDriverHint)
	std::atomic<bool> g_driver_hint_pending = false;

	static thread_local bool s_pipeline_failed = false;

	void note_pipeline_failure()
	{
		s_pipeline_failed = true;
	}

	bool take_pipeline_failure()
	{
		return std::exchange(s_pipeline_failed, false);
	}

	static shared_mutex s_failed_programs_mutex;
	static std::unordered_set<u64> s_failed_programs;

	void note_failed_programs(u32 vp_id, u32 fp_id)
	{
		std::lock_guard lock(s_failed_programs_mutex);
		s_failed_programs.insert((u64{vp_id} << 32) | fp_id);
	}

	bool programs_failed(u32 vp_id, u32 fp_id)
	{
		reader_lock lock(s_failed_programs_mutex);
		return s_failed_programs.contains((u64{vp_id} << 32) | fp_id);
	}

	// Set while link() runs try_link() for a pipeline that must not fail (overlays, compute), which
	// the test switch below leaves alone
	static thread_local bool s_link_must_succeed = false;

	// The last failure of program::try_link on this thread, for link() to stop with
	static thread_local VkResult s_last_link_result = VK_SUCCESS;

	namespace glsl
	{
		using namespace ::glsl;

#ifdef __ANDROID__
		namespace
		{
			// ARMSX3: descriptor pools shared by a game's draw programs, one for each set of per-set
			// descriptor counts.
			//
			// Each program used to get a pool of its own on its first draw, growing by subpools. On
			// Turnip every VkDescriptorPool is a buffer object of its own, mapped into the process,
			// and Android lets a process hold about 65,000 mappings (vm.max_map_count). A tester far
			// into The Last of Us loaded 14,800 programs from the shader cache; minutes later the
			// texture cache's mprotect failed with ENOMEM while 4.5 GB was free, and the game died.
			// Shared, there are as many pools as distinct descriptor counts, a few dozen.
			//
			// Only programs that only the RSX thread binds share them (use_shared_descriptor_pools,
			// set for the draws the pipeline compiler builds from pipeline_props): a pool is not
			// thread safe, and overlay and compute passes also run on threads that flush the texture
			// cache. The map is locked because programs are made on the compiler threads.
			std::mutex g_shared_pools_mutex;
			std::map<std::vector<std::pair<u32, u32>>, std::unique_ptr<vk::descriptor_pool>> g_shared_pools;

			vk::descriptor_pool* get_shared_descriptor_pool(const rsx::simple_array<VkDescriptorPoolSize>& sizes)
			{
				std::vector<std::pair<u32, u32>> key;
				key.reserve(sizes.size());

				for (const auto& size : sizes)
				{
					key.emplace_back(static_cast<u32>(size.type), size.descriptorCount);
				}

				std::lock_guard lock(g_shared_pools_mutex);
				auto& pool = g_shared_pools[key];

				if (!pool)
				{
					// Larger first subpools than a program's own (16 sets): many programs fill them,
					// and every move to another subpool makes each program open a new set.
					pool = std::make_unique<vk::descriptor_pool>();
					pool->create(*vk::g_render_device, sizes, 256u, 4096u);
				}

				return pool.get();
			}
		}
#endif

		void destroy_shared_descriptor_pools()
		{
#ifdef __ANDROID__
			std::lock_guard lock(g_shared_pools_mutex);

			for (auto& [key, pool] : g_shared_pools)
			{
				pool->destroy();
			}

			g_shared_pools.clear();
#endif
		}

		bool operator == (const descriptor_slot_t& a, const VkDescriptorImageInfoEx& b)
		{
			const auto ptr = std::get_if<VkDescriptorImageInfoEx>(&a);
			return !!ptr &&
				ptr->resourceId == b.resourceId &&
				ptr->imageView == b.imageView &&
				ptr->sampler == b.sampler &&
				ptr->imageLayout == b.imageLayout;
		}

		bool operator == (const descriptor_slot_t& a, const VkDescriptorBufferInfoEx& b)
		{
			const auto ptr = std::get_if<VkDescriptorBufferInfoEx>(&a);
			return !!ptr &&
				ptr->resourceId == b.resourceId &&
				ptr->buffer == b.buffer &&
				ptr->offset == b.offset &&
				ptr->range == b.range;
		}

		bool operator == (const descriptor_slot_t& a, const VkDescriptorBufferViewEx& b)
		{
			const auto ptr = std::get_if<VkDescriptorBufferViewEx>(&a);
			return !!ptr && ptr->resourceId == b.resourceId;
		}

		bool operator == (const descriptor_slot_t& a, const std::span<const VkDescriptorImageInfoEx>& b)
		{
			const auto ptr = std::get_if<descriptor_image_array_t>(&a);
			return !!ptr && ptr->size() == b.size() && !std::memcmp(ptr->data(), b.data(), b.size_bytes());
		}

		VkDescriptorType to_descriptor_type(program_input_type type)
		{
			switch (type)
			{
			case input_type_uniform_buffer:
				return VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
			case input_type_texel_buffer:
				return VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
			case input_type_texture:
				return VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
			case input_type_storage_buffer:
				return VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
			case input_type_storage_texture:
				return VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
			case input_type_attachment:
				return VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT;
			default:
				fmt::throw_exception("Unexpected program input type %d", static_cast<int>(type));
			}
		}

		VkShaderStageFlags to_shader_stage_flags(::glsl::program_domain domain)
		{
			switch (domain)
			{
			case glsl_vertex_program:
				return VK_SHADER_STAGE_VERTEX_BIT;
			case glsl_fragment_program:
				return VK_SHADER_STAGE_FRAGMENT_BIT;
			case glsl_compute_program:
				return VK_SHADER_STAGE_COMPUTE_BIT;
			default:
				fmt::throw_exception("Unexpected domain %d", static_cast<int>(domain));
			}
		}

		const char* to_string(::glsl::program_domain domain)
		{
			switch (domain)
			{
			case glsl_vertex_program:
				return "vertex";
			case glsl_fragment_program:
				return "fragment";
			case glsl_compute_program:
				return "compute";
			default:
				fmt::throw_exception("Unexpected domain %d", static_cast<int>(domain));
			}
		}

		void shader::create(::glsl::program_domain domain, const std::string& source)
		{
			type     = domain;
			m_source = source;
		}

		VkShaderModule shader::compile()
		{
			if (!try_compile())
			{
				fmt::throw_exception("Failed to compile %s shader", to_string(type));
			}

			return m_handle;
		}

		VkShaderModule shader::try_compile()
		{
			ensure(m_handle == VK_NULL_HANDLE);

			// ARMSX3_TEST_SKIP_SHADERS=N: every Nth game shader fails as glslang failing would, to test
			// the skipped-draw path (driver_env.txt)
			static const u32 test_skip_every = []() -> u32
			{
				const char* env = std::getenv("ARMSX3_TEST_SKIP_SHADERS");
				return env ? static_cast<u32>(std::strtoul(env, nullptr, 10)) : 0u;
			}();
			static std::atomic<u32> test_count = 0;
			const bool test_fail = test_skip_every && (test_count.fetch_add(1, std::memory_order_relaxed) + 1) % test_skip_every == 0;

			if (test_fail || !spirv::compile_glsl_to_spv(m_compiled, m_source, type, ::glsl::glsl_rules_vulkan))
			{
				rsx_log.error("Failed to compile %s shader%s; the draws that use it are skipped. Its source:", to_string(type), test_fail ? " (ARMSX3_TEST_SKIP_SHADERS)" : "");
				rsx_log.error("%s", m_source);
				return VK_NULL_HANDLE;
			}

			VkShaderModuleCreateInfo vs_info;
			vs_info.codeSize = m_compiled.size() * sizeof(u32);
			vs_info.pNext    = nullptr;
			vs_info.sType    = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
			vs_info.pCode    = m_compiled.data();
			vs_info.flags    = 0;

			vkCreateShaderModule(*g_render_device, &vs_info, nullptr, &m_handle);

#ifdef __ANDROID__
			// ARMSX3: nothing reads the GLSL or the SPIR-V once the module exists (get_source is for
			// the shader log, before compile; get_compiled has no caller), so free them now rather
			// than with the program. Kept, they were two allocations per shader for its whole life,
			// and on Android every allocation over 64 KB is a mapping of its own (Scudo's secondary,
			// plus a guard): The Last of Us far in loads 14,800 programs, and perf_monitor counted
			// ~24,000 of those blocks and as many unnamed mappings when the process reached the
			// kernel's 65,530 and the texture cache's mprotect failed.
			std::string().swap(m_source);
			std::vector<u32>().swap(m_compiled);
#endif

			return m_handle;
		}

		void shader::destroy()
		{
			m_source.clear();
			m_compiled.clear();

			if (m_handle)
			{
				vkDestroyShaderModule(*g_render_device, m_handle, nullptr);
				m_handle = nullptr;
			}
		}

		const std::string& shader::get_source() const
		{
			return m_source;
		}

		const std::vector<u32> shader::get_compiled() const
		{
			return m_compiled;
		}

		VkShaderModule shader::get_handle() const
		{
			return m_handle;
		}

		void program::init()
		{
			m_linked = false;
		}

		program::program(VkDevice dev, const VkGraphicsPipelineCreateInfo& create_info, const std::vector<program_input> &vertex_inputs, const std::vector<program_input>& fragment_inputs)
			: m_device(dev), m_info(create_info)
		{
			init();

			load_uniforms(vertex_inputs);
			load_uniforms(fragment_inputs);
		}

		program::program(VkDevice dev, const VkComputePipelineCreateInfo& create_info, const std::vector<program_input>& compute_inputs)
			: m_device(dev), m_info(create_info)
		{
			init();

			load_uniforms(compute_inputs);
		}

		program::~program()
		{
			vkDestroyPipeline(m_device, m_pipeline, nullptr);

			if (m_pipeline_layout)
			{
				vkDestroyPipelineLayout(m_device, m_pipeline_layout, nullptr);

				for (auto& set : m_sets)
				{
					set.destroy();
				}
			}
		}

		program& program::load_uniforms(const std::vector<program_input>& inputs)
		{
			ensure(!m_linked); // "Cannot change uniforms in already linked program!"

			for (auto &item : inputs)
			{
				ensure(item.set < binding_set_index_max_enum);                         // Ensure we have a valid set id
				ensure(item.location < 128u || item.type == input_type_push_constant); // Arbitrary limit but useful to catch possibly uninitialized values
				m_sets[item.set].m_inputs[item.type].push_back(item);
			}

			return *this;
		}

		program& program::link(VkPipelineCache pipeline_cache, bool separate_objects)
		{
			s_link_must_succeed = true;
			const bool linked = try_link(pipeline_cache, separate_objects);
			s_link_must_succeed = false;

			if (!linked)
			{
				die_with_error(s_last_link_result);
			}

			return *this;
		}

		bool program::try_link(VkPipelineCache pipeline_cache, bool separate_objects)
		{
			auto p_graphics_info = std::get_if<VkGraphicsPipelineCreateInfo>(&m_info);
			auto p_compute_info = !p_graphics_info ? std::get_if<VkComputePipelineCreateInfo>(&m_info) : nullptr;
			const bool is_graphics_pipe = p_graphics_info != nullptr;

			if (!is_graphics_pipe) [[ likely ]]
			{
				// We only support compute and graphics, so disable this for compute
				separate_objects = false;
			}

			if (!separate_objects)
			{
				// Collapse all sets into set 0 if validation passed
				auto& sink = m_sets[0];
				for (auto& set : m_sets)
				{
					if (&set == &sink)
					{
						continue;
					}

					for (auto& type_arr : set.m_inputs)
					{
						if (type_arr.empty())
						{
							continue;
						}

						auto type = type_arr.front().type;
						auto& dst = sink.m_inputs[type];
						dst.insert(dst.end(), type_arr.begin(), type_arr.end());

						// Clear
						type_arr.clear();
					}
				}

				sink.validate();
				sink.init(m_device);
			}
			else
			{
				for (auto& set : m_sets)
				{
					for (auto& type_arr : set.m_inputs)
					{
						if (type_arr.empty())
						{
							continue;
						}

						// Real set
						set.validate();
						set.init(m_device);
						break;
					}
				}
			}

			create_pipeline_layout();
			ensure(m_pipeline_layout);

			// Hand the driver its persistent cache so a pipeline it has compiled before --
			// in this run or a previous one -- costs a lookup instead of a compile. The pipe
			// compilers pass it in (g_pipeline_cache borrows it); any other caller falls back to
			// it here. A cache is owned by the device that created it, so check identity rather
			// than assuming there is only ever one. VK_NULL_HANDLE simply means "no cache".
			const VkPipelineCache cache = pipeline_cache ? pipeline_cache :
				(g_render_device && static_cast<VkDevice>(*g_render_device) == m_device)
					? g_render_device->get_pipeline_cache()
					: VK_NULL_HANDLE;

			VkResult result;
			bool test_failure = false;
			if (is_graphics_pipe)
			{
				VkGraphicsPipelineCreateInfo create_info = *p_graphics_info;
				create_info.layout = m_pipeline_layout;
				result = vkCreateGraphicsPipelines(m_device, cache, 1, &create_info, nullptr, &m_pipeline);

				// ARMSX3_TEST_SKIP_PIPELINES=N: every Nth graphics pipeline fails as the Qualcomm
				// driver's do, to test the skipped-draw path and the app's driver notice (driver_env.txt)
				static const u32 test_skip_every = []() -> u32
				{
					const char* env = std::getenv("ARMSX3_TEST_SKIP_PIPELINES");
					return env ? static_cast<u32>(std::strtoul(env, nullptr, 10)) : 0u;
				}();
				static std::atomic<u32> test_count = 0;
				if (result == VK_SUCCESS && test_skip_every && !s_link_must_succeed &&
					(test_count.fetch_add(1, std::memory_order_relaxed) + 1) % test_skip_every == 0)
				{
					vkDestroyPipeline(m_device, m_pipeline, nullptr);
					m_pipeline = VK_NULL_HANDLE;
					result = VK_ERROR_UNKNOWN;
					test_failure = true;
				}
			}
			else
			{
				VkComputePipelineCreateInfo create_info = *p_compute_info;
				create_info.layout = m_pipeline_layout;
				result = vkCreateComputePipelines(m_device, cache, 1, &create_info, nullptr, &m_pipeline);
			}

			if (result != VK_SUCCESS)
			{
				s_last_link_result = result;
				m_pipeline = VK_NULL_HANDLE;

				// Nothing more can draw on a lost device
				if (result == VK_ERROR_DEVICE_LOST)
				{
					die_with_error(result);
				}

				const u32 count = g_skipped_pipelines.fetch_add(1, std::memory_order_relaxed) + 1;
				rsx_log.error("VK: the driver could not create a %s pipeline (VkResult %d, %u so far this session)%s",
					is_graphics_pipe ? "graphics" : "compute", static_cast<s32>(result), count, test_failure ? " (ARMSX3_TEST_SKIP_PIPELINES)" : "");

				// Turnip creates the pipelines Qualcomm's driver fails on (LittleBigPlanet Karting on
				// an Adreno 735 with driver 512.762)
				if (is_graphics_pipe && (test_failure ||
					(g_render_device && g_render_device->gpu().get_driver_vendor() == driver_vendor::ADRENO)))
				{
					g_driver_hint_pending.store(true, std::memory_order_relaxed);
				}

				return false;
			}

			m_linked = true;
			return true;
		}

		bool program::has_uniform(program_input_type type, std::string_view uniform_name)
		{
			for (auto& set : m_sets)
			{
				const auto& uniform = set.m_inputs[type];
				return std::any_of(uniform.cbegin(), uniform.cend(), [&uniform_name](const auto& u)
				{
					return u.name == uniform_name;
				});
			}

			return false;
		}

		std::pair<u32, u32> program::get_uniform_location(::glsl::program_domain domain, program_input_type type, std::string_view uniform_name)
		{
			for (unsigned i = 0; i < ::size32(m_sets); ++i)
			{
				const auto& type_arr = m_sets[i].m_inputs[type];
				const auto result = std::find_if(type_arr.cbegin(), type_arr.cend(), [&](const auto& u)
				{
					return u.domain == domain && u.name == uniform_name;
				});

				if (result != type_arr.end())
				{
					return { i, result->location };
				}
			}

			return { umax, umax };
		}

		void program::bind_uniform(const VkDescriptorImageInfoEx& image_descriptor, u32 set_id, u32 binding_point)
		{
			if (m_sets[set_id].m_descriptor_slots[binding_point] == image_descriptor)
			{
				return;
			}

			m_sets[set_id].notify_descriptor_slot_updated(binding_point, image_descriptor);
		}

		void program::bind_uniform(const VkDescriptorBufferInfoEx &buffer_descriptor, u32 set_id, u32 binding_point)
		{
			if (m_sets[set_id].m_descriptor_slots[binding_point] == buffer_descriptor)
			{
				return;
			}

			m_sets[set_id].notify_descriptor_slot_updated(binding_point, buffer_descriptor);
		}

		void program::bind_uniform(const VkDescriptorBufferViewEx& buffer_view, u32 set_id, u32 binding_point)
		{
			if (m_sets[set_id].m_descriptor_slots[binding_point] == buffer_view)
			{
				return;
			}

			m_sets[set_id].notify_descriptor_slot_updated(binding_point, buffer_view);
		}

		void program::bind_uniform_array(const std::span<const VkDescriptorImageInfoEx>& image_descriptors, u32 set_id, u32 binding_point)
		{
			if (m_sets[set_id].m_descriptor_slots[binding_point] == image_descriptors)
			{
				return;
			}

			m_sets[set_id].notify_descriptor_slot_updated(binding_point, image_descriptors);
		}

		void program::create_pipeline_layout()
		{
			ensure(!m_linked);
			ensure(m_pipeline_layout == VK_NULL_HANDLE);

			rsx::simple_array<VkPushConstantRange> push_constants{};
			rsx::simple_array<VkDescriptorSetLayout> set_layouts{};

			for (auto& set : m_sets)
			{
				if (!set.m_device)
				{
					continue;
				}

				set.create_descriptor_set_layout();
				set_layouts.push_back(set.m_descriptor_set_layout);

				for (const auto& input : set.m_inputs[input_type_push_constant])
				{
					const auto& range = input.as_push_constant();
					push_constants.push_back({
						.stageFlags = to_shader_stage_flags(input.domain),
						.offset = range.offset,
						.size = range.size
						});
				}
			}

			VkPipelineLayoutCreateInfo create_info
			{
				.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
				.flags = 0,
				.setLayoutCount = set_layouts.size(),
				.pSetLayouts = set_layouts.data(),
				.pushConstantRangeCount = push_constants.size(),
				.pPushConstantRanges = push_constants.data()
			};
			CHECK_RESULT(vkCreatePipelineLayout(m_device, &create_info, nullptr, &m_pipeline_layout));
		}

		void program::use_shared_descriptor_pools()
		{
#ifdef __ANDROID__
			for (auto& set : m_sets)
			{
				// Before the first draw: nothing has been allocated from a pool of its own yet
				ensure(!set.m_descriptor_pool);
				set.m_use_shared_pool = true;
			}
#endif
		}

		program& program::bind(const vk::command_buffer& cmd, VkPipelineBindPoint bind_point)
		{
			VkDescriptorSet bind_sets[binding_set_index_max_enum];
			unsigned count = 0;

			for (auto& set : m_sets)
			{
				if (!set.m_device)
				{
					continue;
				}

				bind_sets[count++] = set.commit();   // Commit variable changes and return handle to the new set
			}

			cmd.bind_pipeline(m_pipeline, bind_point);
			cmd.bind_descriptor_sets({ bind_sets, count }, bind_point, m_pipeline_layout);
			return *this;
		}

		void descriptor_table_t::destroy()
		{
			if (!m_device)
			{
				return;
			}

			if (m_descriptor_set_layout)
			{
				vkDestroyDescriptorSetLayout(m_device, m_descriptor_set_layout, nullptr);
			}

			if (m_descriptor_pool)
			{
				m_descriptor_pool->destroy();
				m_descriptor_pool.reset();
			}

			m_device = VK_NULL_HANDLE;
		}

		void descriptor_table_t::init(VkDevice dev)
		{
			m_device = dev;

			size_t bind_slots_count = 0;
			for (auto& type_arr : m_inputs)
			{
				if (type_arr.empty() || type_arr.front().type == input_type_push_constant)
				{
					continue;
				}

				bind_slots_count += type_arr.size();
			}

			m_descriptor_slots.resize(bind_slots_count);
			std::fill(m_descriptor_slots.begin(), m_descriptor_slots.end(), descriptor_slot_t{});

			m_descriptors_dirty.resize(bind_slots_count);
			std::fill(m_descriptors_dirty.begin(), m_descriptors_dirty.end(), false);
		}

		VkDescriptorSet descriptor_table_t::allocate_descriptor_set()
		{
#ifdef __ANDROID__
			if (m_use_shared_pool)
			{
				if (!m_shared_pool)
				{
					m_shared_pool = get_shared_descriptor_pool(m_descriptor_pool_sizes);
				}

				// One set at a time: the pool's set cache holds a single layout's sets, and every
				// program here brings a layout of its own. The generation is read after allocate(),
				// which may itself have moved the pool to another subpool.
				const VkDescriptorSet set = m_shared_pool->allocate(m_descriptor_set_layout, VK_FALSE);
				m_descriptor_set_generation = m_shared_pool->generation();
				return set;
			}
#endif

			if (!m_descriptor_pool)
			{
				create_descriptor_pool();
			}

			return m_descriptor_pool->allocate(m_descriptor_set_layout);
		}

		void descriptor_table_t::create_descriptor_template()
		{
			auto push_descriptor_slot = [this](unsigned idx, VkWriteDescriptorSet& writer)
			{
				const auto& slot = m_descriptor_slots[idx];
				const VkDescriptorType type = m_descriptor_types[idx];

				writer.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
				writer.dstBinding = idx;
				writer.descriptorCount = 1;
				writer.descriptorType = type;

				if (auto ptr = std::get_if<VkDescriptorImageInfoEx>(&slot))
				{
					m_descriptor_set.push(*ptr, type, idx);
					return;
				}

				if (auto ptr = std::get_if<VkDescriptorBufferInfoEx>(&slot))
				{
					m_descriptor_set.push(*ptr, type, idx);
					return;
				}

				if (auto ptr = std::get_if<VkDescriptorBufferViewEx>(&slot))
				{
					m_descriptor_set.push(ptr->view, type, idx);
					return;
				}

				if (auto ptr = std::get_if<descriptor_image_array_t>(&slot))
				{
					// We need to convert the VkDescriptorImageInfoEx entries back to the native vulkan variants since we're going to be flushing an array with no stride check
					auto vk_data = ptr->map(FN(static_cast<VkDescriptorImageInfo>(x)));

					writer.descriptorCount = ptr->size();
					m_descriptor_set.push(vk_data.data(), vk_data.size(), type, idx);
					return;
				}

				fmt::throw_exception("Unexpected descriptor structure at index %u", idx);
			};

			m_descriptor_template_typemask = 0u;
			m_descriptor_template.clear();

			for (unsigned i = 0; i < m_descriptor_slots.size(); ++i)
			{
				m_descriptor_template_typemask |= (1u << static_cast<u32>(m_descriptor_types[i]));
				VkWriteDescriptorSet _template{};

				push_descriptor_slot(i, _template);
				m_descriptors_dirty[i] = false;
				m_descriptor_template.push_back(_template);
			}

			m_descriptor_template_cache_id = umax;
			ensure(m_descriptor_template.size() == m_descriptor_slots.size());
		}

		void descriptor_table_t::update_descriptor_template()
		{
			auto update_descriptor_slot = [this](unsigned idx)
			{
				const auto& slot = m_descriptor_slots[idx];

				if (auto ptr = std::get_if<VkDescriptorImageInfoEx>(&slot))
				{
					m_descriptor_template[idx].pImageInfo = m_descriptor_set.store(*ptr);
					return;
				}

				if (auto ptr = std::get_if<VkDescriptorBufferInfoEx>(&slot))
				{
					m_descriptor_template[idx].pBufferInfo = m_descriptor_set.store(*ptr);
					return;
				}

				if (auto ptr = std::get_if<VkDescriptorBufferViewEx>(&slot))
				{
					m_descriptor_template[idx].pTexelBufferView = m_descriptor_set.store(ptr->view);
					return;
				}

				if (auto ptr = std::get_if<descriptor_image_array_t>(&slot))
				{
					auto vk_data = ptr->map(FN(static_cast<VkDescriptorImageInfo>(x))); // This can be optimized to update only changed ids but this is an interpreter-only feature for now
					ensure(m_descriptor_template[idx].descriptorCount == ptr->size());
					m_descriptor_template[idx].pImageInfo = m_descriptor_set.store(vk_data);
					return;
				}

				fmt::throw_exception("Unexpected descriptor structure at index %u", idx);
			};

			{
				std::lock_guard lock(m_descriptor_set);
				const bool cache_is_valid = m_descriptor_template_cache_id == m_descriptor_set.cache_id();

				for (unsigned i = 0; i < m_descriptor_slots.size(); ++i)
				{
					m_descriptor_template[i].dstSet = m_descriptor_set.value();
					if (!m_descriptors_dirty[i] && cache_is_valid)
					{
						continue;
					}

					// Update
					update_descriptor_slot(i);
					m_descriptors_dirty[i] = false;
				}
			}

			// Push
			m_descriptor_set.push(m_descriptor_template, m_descriptor_template_typemask);
			m_descriptor_template_cache_id = m_descriptor_set.cache_id();
		}

		VkDescriptorSet descriptor_table_t::commit()
		{
			if (!m_descriptor_set)
			{
				m_any_descriptors_dirty = true;
				std::fill(m_descriptors_dirty.begin(), m_descriptors_dirty.end(), false);
			}
#ifdef __ANDROID__
			else if (m_shared_pool && m_shared_pool->generation() != m_descriptor_set_generation)
			{
				// ARMSX3: another program moved the shared pool on, and the subpool this set lives in
				// is reset once the GPU is past it. Open a new set: the template update below writes
				// every descriptor into it, as for any new set.
				m_any_descriptors_dirty = true;
			}
#endif

			// Check if we need to actually open a new set
			if (!m_any_descriptors_dirty)
			{
				return m_descriptor_set.value();
			}

			m_descriptor_set = allocate_descriptor_set();

			if (!m_descriptor_template.empty()) [[ likely ]]
			{
				// Run pointer updates. Optimized for cached back-to-back updates which are quite frequent.
				update_descriptor_template();
			}
			else
			{
				// Creating the template also seeds initial values
				create_descriptor_template();
			}

			m_descriptor_set.on_bind();
			m_any_descriptors_dirty = false;

			return m_descriptor_set.value();
		}

		void descriptor_table_t::create_descriptor_set_layout()
		{
			ensure(m_descriptor_set_layout == VK_NULL_HANDLE);

			rsx::simple_array<VkDescriptorSetLayoutBinding> bindings;
			bindings.reserve(16);

			m_descriptor_pool_sizes.clear();
			m_descriptor_pool_sizes.reserve(input_type_max_enum);

			std::unordered_map<u32, VkDescriptorType> descriptor_type_map;

			auto descriptor_count = [](std::string_view name) -> u32
			{
				const auto start = name.find_last_of("[");
				if (start == std::string::npos)
				{
					return 1;
				}

				const auto end = name.find_last_of("]");
				ensure(end != std::string::npos && start < end, "Invalid variable name");

				const std::string_view array_size = name.substr(start + 1, end - start - 1);
				if (const auto count = std::atoi(array_size.data());
					count > 0)
				{
					return count;
				}

				return 1;
			};

			for (const auto& type_arr : m_inputs)
			{
				if (type_arr.empty() || type_arr.front().type == input_type_push_constant)
				{
					continue;
				}

				VkDescriptorType type = to_descriptor_type(type_arr.front().type);
				m_descriptor_pool_sizes.push_back({ .type = type });

				for (const auto& input : type_arr)
				{
					VkDescriptorSetLayoutBinding binding
					{
						.binding = input.location,
						.descriptorType = type,
						.descriptorCount = descriptor_count(input.name),
						.stageFlags = to_shader_stage_flags(input.domain) | input.ex_stages
					};
					bindings.push_back(binding);

					descriptor_type_map[input.location] = type;
					m_descriptor_pool_sizes.back().descriptorCount += binding.descriptorCount;
				}
			}

			m_descriptor_types.resize(::size32(m_descriptors_dirty));

			for (u32 i = 0; i < ::size32(m_descriptors_dirty); ++i)
			{
				if (descriptor_type_map.find(i) == descriptor_type_map.end())
				{
					fmt::throw_exception("Invalid input structure. Some input bindings were not declared!");
				}
				m_descriptor_types[i] = descriptor_type_map[i];
			}

			m_descriptor_set_layout = vk::descriptors::create_layout(bindings);
		}

		void descriptor_table_t::create_descriptor_pool()
		{
			m_descriptor_pool = std::make_unique<descriptor_pool>();
			m_descriptor_pool->create(*vk::g_render_device, m_descriptor_pool_sizes, 16u, 4096u);
		}

		void descriptor_table_t::validate() const
		{
			// Check for overlapping locations
			std::set<u32> taken_locations;

			for (auto& type_arr : m_inputs)
			{
				if (type_arr.empty() ||
					type_arr.front().type == input_type_push_constant)
				{
					continue;
				}

				for (const auto& input : type_arr)
				{
					ensure(taken_locations.find(input.location) == taken_locations.end(), "Overlapping input locations found.");
					taken_locations.insert(input.location);
				}
			}
		}
	}
}
