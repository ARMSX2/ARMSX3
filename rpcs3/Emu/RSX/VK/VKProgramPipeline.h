#pragma once

#include "VulkanAPI.h"
#include "Emu/RSX/Program/GLSLTypes.h"

#include "vkutils/descriptors.h"
#include "vkutils/ex.h"

#include <atomic>
#include <string>
#include <vector>
#include <variant>

namespace vk
{
	// ARMSX3: game pipelines the driver failed to create this session, whose draws were skipped
	// (glsl::program::try_link), and whether one failed on Qualcomm's own driver since the app last
	// asked (_armsx3_takeDriverHint)
	extern std::atomic<u32> g_skipped_pipelines;
	extern std::atomic<bool> g_driver_hint_pending;

	// Set on the compiling thread when a game pipeline is not created; read and cleared by the
	// completion callback that runs next on the same thread (VKTraits::build_pipeline)
	void note_pipeline_failure();
	bool take_pipeline_failure();

	// The vertex and fragment program pairs whose pipeline failed, so a draw skipped for that
	// reason does not show the shader compilation hint as if it were still compiling
	void note_failed_programs(u32 vp_id, u32 fp_id);
	bool programs_failed(u32 vp_id, u32 fp_id);

	namespace glsl
	{
		enum program_input_type : u32
		{
			input_type_uniform_buffer = 0,
			input_type_texel_buffer,
			input_type_texture,
			input_type_storage_buffer,
			input_type_storage_texture,
			input_type_push_constant,
			input_type_attachment,

			// Meta
			input_type_max_enum,
			input_type_undefined = 0xffff'ffff
		};

		struct bound_sampler
		{
			VkFormat format = VK_FORMAT_UNDEFINED;
			VkImage image = VK_NULL_HANDLE;
			VkComponentMapping mapping{};
		};

		struct bound_buffer
		{
			VkFormat format = VK_FORMAT_UNDEFINED;
			VkBuffer buffer = nullptr;
			u64 offset = 0;
			u64 size = 0;
		};

		struct push_constant_ref
		{
			u32 offset = 0;
			u32 size = 0;
		};

		struct program_input
		{
			::glsl::program_domain domain = ::glsl::glsl_invalid_program;
			program_input_type type = input_type_undefined;

			using bound_data_t = std::variant<bound_buffer, bound_sampler, push_constant_ref>;
			bound_data_t bound_data;

			u32 set = 0;
			u32 location = umax;
			std::string name = "undefined";

			VkFlags ex_stages = 0;

			inline bound_buffer& as_buffer() { return *std::get_if<bound_buffer>(&bound_data); }
			inline bound_sampler& as_sampler() { return *std::get_if<bound_sampler>(&bound_data); }
			inline push_constant_ref& as_push_constant() { return *std::get_if<push_constant_ref>(&bound_data); }

			inline const bound_buffer& as_buffer() const { return *std::get_if<bound_buffer>(&bound_data); }
			inline const bound_sampler& as_sampler() const { return *std::get_if<bound_sampler>(&bound_data); }
			inline const push_constant_ref& as_push_constant() const { return *std::get_if<push_constant_ref>(&bound_data); }

			static program_input make(
				::glsl::program_domain domain,
				const std::string& name,
				program_input_type type,
				u32 set,
				u32 location,
				const bound_data_t& data = bound_buffer{})
			{
				return program_input
				{
					.domain = domain,
					.type = type,
					.bound_data = data,
					.set = set,
					.location = location,
					.name = name
				};
			}

			static program_input make(
				::glsl::program_domain domain,
				std::string&& name,
				program_input_type type,
				u32 set,
				u32 location,
				const bound_data_t& data = bound_buffer{})
			{
				return program_input
				{
					.domain = domain,
					.type = type,
					.bound_data = data,
					.set = set,
					.location = location,
					.name = std::move(name)
				};
			}
		};

		class shader
		{
			::glsl::program_domain type = ::glsl::program_domain::glsl_vertex_program;
			VkShaderModule m_handle = VK_NULL_HANDLE;
			std::string m_source;
			std::vector<u32> m_compiled;

		public:
			shader() = default;
			~shader() = default;

			void create(::glsl::program_domain domain, const std::string& source);

			VkShaderModule compile();

			// ARMSX3: compile() for a game's vertex and fragment programs. A shader glslang rejects
			// is logged and gives VK_NULL_HANDLE instead of stopping the game; the draws that need it
			// are skipped (pipe_compiler::int_compile_graphics_pipe).
			VkShaderModule try_compile();

			void destroy();

			const std::string& get_source() const;
			const std::vector<u32> get_compiled() const;

			VkShaderModule get_handle() const;
		};

		using descriptor_image_array_t = rsx::simple_array<VkDescriptorImageInfoEx>;
		using descriptor_slot_t = std::variant<
			VkDescriptorImageInfoEx,
			VkDescriptorBufferInfoEx,
			VkDescriptorBufferViewEx,
			descriptor_image_array_t>;

		struct descriptor_table_t
		{
			VkDevice m_device = VK_NULL_HANDLE;
			std::array<std::vector<program_input>, input_type_max_enum> m_inputs;

			std::unique_ptr<vk::descriptor_pool> m_descriptor_pool;
			VkDescriptorSetLayout m_descriptor_set_layout = VK_NULL_HANDLE;
			vk::descriptor_set m_descriptor_set{};
			rsx::simple_array<VkDescriptorPoolSize> m_descriptor_pool_sizes;
			rsx::simple_array<VkDescriptorType> m_descriptor_types;

			u32 m_descriptor_template_typemask = 0u;
			rsx::simple_array<VkWriteDescriptorSet> m_descriptor_template;
			u64 m_descriptor_template_cache_id = umax;

			std::vector<descriptor_slot_t> m_descriptor_slots;
			std::vector<bool> m_descriptors_dirty;
			bool m_any_descriptors_dirty = false;

			// ARMSX3: a game's draw programs on Android allocate from a pool shared by every draw
			// program whose sets hold the same descriptors (see allocate_descriptor_set), not from
			// one of their own. m_descriptor_set_generation is that pool's generation when the set
			// was allocated; commit() opens a new set once the pool has moved on.
			bool m_use_shared_pool = false;
			vk::descriptor_pool* m_shared_pool = nullptr;
			u64 m_descriptor_set_generation = 0;

			void init(VkDevice dev);
			void destroy();

			void validate() const;

			void create_descriptor_set_layout();
			void create_descriptor_pool();
			void create_descriptor_template();
			void update_descriptor_template();

			VkDescriptorSet allocate_descriptor_set();
			VkDescriptorSet commit();

			template <typename T>
			inline void notify_descriptor_slot_updated(u32 slot, const T& data)
			{
				m_descriptors_dirty[slot] = true;
				m_descriptor_slots[slot] = data;
				m_any_descriptors_dirty = true;
			}
		};

		enum binding_set_index : u32
		{
			// For separate shader objects
			binding_set_index_vertex = 0,
			binding_set_index_fragment = 1,

			// Aliases
			binding_set_index_compute = 0,
			binding_set_index_unified = 0,

			// Meta
			binding_set_index_max_enum = 2,
		};

		class program
		{
			VkDevice m_device = VK_NULL_HANDLE;
			VkPipeline m_pipeline = VK_NULL_HANDLE;
			VkPipelineLayout m_pipeline_layout = VK_NULL_HANDLE;

			std::variant<VkGraphicsPipelineCreateInfo, VkComputePipelineCreateInfo> m_info;
			std::array<descriptor_table_t, binding_set_index_max_enum> m_sets;
			bool m_linked = false;

			void init();
			void create_pipeline_layout();

			program& load_uniforms(const std::vector<program_input>& inputs);

		public:

			program(VkDevice dev, const VkGraphicsPipelineCreateInfo& create_info, const std::vector<program_input> &vertex_inputs, const std::vector<program_input>& fragment_inputs);
			program(VkDevice dev, const VkComputePipelineCreateInfo& create_info, const std::vector<program_input>& compute_inputs);
			program(const program&) = delete;
			program(program&& other) = delete;
			~program();

			program& link(VkPipelineCache pipeline_cache, bool separate_stages);

			// ARMSX3: link() for a game's draw programs. A pipeline the driver fails to create is
			// logged and returns false instead of stopping the game (a lost device still stops it).
			bool try_link(VkPipelineCache pipeline_cache, bool separate_stages);
			program& bind(const vk::command_buffer& cmd, VkPipelineBindPoint bind_point);

			// ARMSX3: allocate this program's descriptor sets from the shared pools (Android). Only
			// for programs that only the RSX thread binds: a game's draws.
			void use_shared_descriptor_pools();

			bool has_uniform(program_input_type type, std::string_view uniform_name);
			std::pair<u32, u32> get_uniform_location(::glsl::program_domain domain, program_input_type type, std::string_view uniform_name);

			void bind_uniform(const VkDescriptorImageInfoEx& image_descriptor, u32 set_id, u32 binding_point);
			void bind_uniform(const VkDescriptorBufferInfoEx& buffer_descriptor, u32 set_id, u32 binding_point);
			void bind_uniform(const VkDescriptorBufferViewEx& buffer_view, u32 set_id, u32 binding_point);

			void bind_uniform_array(const std::span<const VkDescriptorImageInfoEx>& image_descriptors,u32 set_id, u32 binding_point);

			inline VkPipelineLayout layout() const { return m_pipeline_layout; }
			inline VkPipeline value() const { return m_pipeline; }
		};

		// ARMSX3: destroys the shared descriptor pools. With the renderer, after its programs.
		void destroy_shared_descriptor_pools();
	}
}
