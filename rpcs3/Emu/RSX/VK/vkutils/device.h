#pragma once

#include "../VulkanAPI.h"
#include "chip_class.h"
#include "pipeline_binding_table.h"
#include "memory.h"

#ifdef __APPLE__
#include <chrono>
#include <mutex>
#endif
#include <util/atomic.hpp>

#include <string>
#include <thread>
#include <vector>
#include <unordered_map>

#define DESCRIPTOR_MAX_DRAW_CALLS 32768

namespace vk
{
	struct gpu_formats_support
	{
		bool d24_unorm_s8 : 1;
		bool d32_sfloat_s8 : 1;
		bool bgra8_linear : 1;
		bool argb8_linear : 1;
	};

	struct gpu_shader_types_support
	{
		bool allow_float64 : 1;
		bool allow_float16 : 1;
		bool allow_int8 : 1;
	};

	struct memory_type_mapping
	{
		std::vector<memory_heap_info> heaps;

		memory_type_info host_visible_coherent;
		memory_type_info device_local;
		memory_type_info device_bar;

		u64 device_local_total_bytes;
		u64 host_visible_total_bytes;
		u64 device_bar_total_bytes;
	};

	struct descriptor_indexing_features
	{
		bool supported = false;
		u64 update_after_bind_mask = 0;

		descriptor_indexing_features(bool supported = false)
			: supported(supported) {}

		operator bool() const { return supported; }
	};

	struct custom_border_color_features
	{
		bool supported = false;
		bool swizzle_extension_supported = false;
		bool require_border_color_remap = true;  // Assume that without the swizzle extension and explicit remap the device just samples border color as replacement.

		operator bool() const { return supported; }
	};

	struct multidraw_features
	{
		bool supported;
		u32 max_batch_size;

		operator bool() const { return supported; }
	};

	class physical_device
	{
		VkInstance parent = VK_NULL_HANDLE;
		VkPhysicalDevice dev = VK_NULL_HANDLE;
		VkPhysicalDeviceProperties props{};
		VkPhysicalDeviceFeatures features{};
		VkPhysicalDeviceMemoryProperties memory_properties{};
		VkPhysicalDeviceVulkan12Properties props12{ VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_PROPERTIES };
		std::vector<VkQueueFamilyProperties> queue_props;

		mutable std::unordered_map<VkFormat, VkFormatProperties> format_properties;
		gpu_shader_types_support shader_types_support{};
		VkPhysicalDeviceDriverPropertiesKHR driver_properties{};

		u32 descriptor_max_draw_calls = DESCRIPTOR_MAX_DRAW_CALLS;
		descriptor_indexing_features descriptor_indexing_support{};

		custom_border_color_features custom_border_color_support{};
		// VK_EXT_shader_uniform_buffer_unsized_array. RPCS3's shaders declare
		// runtime-sized arrays inside uniform blocks, which needs this.
		bool unsized_array_support = false;
		// Largest range bindable as a uniform buffer. When unsized_array_support is
		// false the shader generators need it to emit a concrete array bound: the
		// data heaps bind a window of exactly this size and index into it, so
		// (this / element size) IS the highest index a shader can legally see.
		u32 max_ubo_range = 16384;
		// Set only on PowerVR, where max_ubo_range was clamped. Everywhere else the renderer's
		// uniform windows use the driver's own limit, exactly as before the clamp existed.
		bool ubo_window_clamped = false;

		multidraw_features multidraw_support{};

		struct
		{
			bool barycentric_coords = false;
			bool conditional_rendering = false;
			bool debug_utils = false;
			bool external_memory_host = false;
			bool extended_dynamic_state = false;
			bool framebuffer_loops = false;
			bool memory_budget = false;

			// bmdhacks' MaliSX2 driver (open-source Vulkan for Mali), told apart from Arm's own blob,
			// whose identity it reports (vendor 0x13B5, ARM_PROPRIETARY, r44p1), by "malisx2" in
			// driverInfo. Only rules written for Arm's blob need it; it is ARM_MALI everywhere else.
			bool malisx2 = false;
			// VK_EXT_rasterization_order_attachment_access, colour reads, used on MaliSX2 only: a draw
			// that reads its own colour target as an input attachment (programmable blending) sees
			// every earlier fragment at that pixel without a barrier. On MaliSX2 each in-pass barrier
			// is a fullscreen draw of its own on arch 9 and later, and this is what ARMSX2 runs there.
			bool rasterization_order_color = false;
			bool store_op_none = false;             // VK_EXT_load_store_op_none, used on MaliSX2 only
			bool shader_stencil_export = false;
			bool surface_capabilities_2 = false;
			bool synchronization_2 = false;
			bool unrestricted_depth_range = false;

			// VK_ANDROID_external_memory_android_hardware_buffer together with its dependency
			// VK_EXT_queue_family_foreign, which unlike the other three was never promoted to core.
			// True only when the device offers both, and then both ARE requested at vkCreateDevice,
			// so this flag always means "enabled on the logical device": ARMSX3 remote play shares
			// captured frames with the video encoder as AHardwareBuffers (VKPresent.cpp).
			//
			// Frame generation used AHardwareBuffers too, back when it ran on its own VkDevice, and
			// this was once latched from the physical device alone while the extension stayed off,
			// the latch-without-enable shape that produced a null-function-pointer crash elsewhere
			// in this header. Keep the probe and the request together.
			bool external_memory_ahb = false;
			// ZeroFG's handoff (ZeroFG/VKZeroFG.h) also signals sync files; the rest of what it needs
			// (the two above, synchronization2) the device already asks for.
			bool external_semaphore_fd = false;
#ifdef __APPLE__
			// ZeroFG's handoff on MoltenVK shares Metal textures and shared events instead.
			bool metal_objects = false;
#endif

			// What the Lossless Scaling shaders themselves need, independent of how the images
			// are shared. Eden gates on exactly these two; see the note in device.cpp.
			bool vulkan_memory_model = false;
			bool null_descriptor = false;
			bool extended_device_fault = false;
			bool texture_compression_bc = false;
			bool portability = false;
			bool provoking_vertex_last = false;
			bool provoking_vertex_per_pipeline = false;
			bool shader_draw_parameters = false;
			bool shader_denorm_preserve_f32 = false;
		} optional_features_support;

		friend class render_device;
	private:
		void get_physical_device_features(bool allow_extensions);
		void get_physical_device_properties_0(bool allow_extensions);
		void get_physical_device_properties_1(bool allow_extensions);

	public:

		physical_device() = default;
		~physical_device() = default;

		void create(VkInstance context, VkPhysicalDevice pdev, bool allow_extensions);

		std::string get_name() const;

		driver_vendor get_driver_vendor() const;
		std::string get_driver_version() const;
		chip_class get_chip_class() const;

		u32 get_queue_count() const;

		// Device properties. These structs can be large so use with care.
		const VkQueueFamilyProperties& get_queue_properties(u32 queue);
		const VkPhysicalDeviceMemoryProperties& get_memory_properties() const;
		const VkPhysicalDeviceLimits& get_limits() const;

		operator VkPhysicalDevice() const;
		operator VkInstance() const;

		VkPhysicalDeviceType get_type() const { return props.deviceType; }
	};

	/**
	 * Memory the GPU pools may size themselves against.
	 *
	 * On a discrete GPU this is simply the device local heap: a 3GB texture cache out of 8GB
	 * of dedicated VRAM costs system RAM nothing. A phone has one pool for both, so
	 * device_local_total_bytes reports system RAM, and sizing caches against it budgets
	 * memory the OS also needs.
	 *
	 * Measured: the texture cache quota resolved to 2978MB on a 7.4GB device, the process
	 * climbed to 4.3GB, drove available memory to 54MB and 3GB of swap, and was killed
	 * mid-session.
	 */
	u64 get_budgetable_device_memory(u64 device_local_total);

	class render_device
	{
		physical_device* pgpu = nullptr;
		memory_type_mapping memory_map{};
		gpu_formats_support m_formats_support{};
		std::unique_ptr<mem_allocator_base> m_allocator;
		VkDevice dev = VK_NULL_HANDLE;

		// Driver-side pipeline cache, seeded from disk at device creation and written
		// back at teardown. Every vkCreate*Pipelines call is handed this, which lets the
		// driver skip compilation work it has already done -- including work done in a
		// PREVIOUS run, which is the whole point on mobile where a cold pipeline compile
		// is a visible stall. Orthogonal to RSX's own shader cache: that one remembers
		// WHICH pipelines a title needs, this one makes each one cheap to create.
		VkPipelineCache m_pipeline_cache = VK_NULL_HANDLE;
		mutable usz m_pipeline_cache_saved_size = 0;
#ifdef __APPLE__
		mutable std::mutex m_pipeline_cache_save_lock;
		mutable std::chrono::steady_clock::time_point m_pipeline_cache_save_time{};
#else
		// Writes the cache for flush_pipeline_cache. Joined before the next write and before the cache goes.
		mutable std::thread m_pipeline_cache_writer;
		mutable atomic_t<bool> m_pipeline_cache_writing = false;
#endif

		std::string get_pipeline_cache_path() const;
		void load_pipeline_cache();
#ifndef __APPLE__
		void save_pipeline_cache() const;
#endif
		void save_and_destroy_pipeline_cache();

		VkQueue m_graphics_queue = VK_NULL_HANDLE;
		VkQueue m_present_queue = VK_NULL_HANDLE;
		VkQueue m_transfer_queue = VK_NULL_HANDLE;

		u32 m_graphics_queue_family = 0;
		u32 m_present_queue_family = 0;
		u32 m_transfer_queue_family = 0;
		u32 m_transfer_queue_index = 0;

		// GPU reset and recovery
		mutable atomic_t<bool> m_is_lost = false;
		std::function<void()> m_error_handler{};

		void dump_debug_info(
			const std::vector<const char*>& requested_extensions,
			const VkPhysicalDeviceFeatures& requested_features) const;

	public:
		render_device() = default;
		~render_device() = default;

		void create(vk::physical_device& pdev, u32 graphics_queue_idx, u32 present_queue_idx, u32 transfer_queue_idx);
		void destroy();

		const VkFormatProperties get_format_properties(VkFormat format) const;

		bool get_compatible_memory_type(u32 typeBits, u32 desired_mask, u32* type_index) const;
		void rebalance_memory_type_usage();

		const physical_device& gpu() const { return *pgpu; }
		const memory_type_mapping& get_memory_mapping() const { return memory_map; }
		const gpu_formats_support& get_formats_support() const { return m_formats_support; }

		// May be VK_NULL_HANDLE, which is a legal argument to vkCreate*Pipelines and simply
		// means "no cache". Safe to pass from several pipeline compiler threads at once:
		// the spec only requires external synchronisation on a cache created with
		// VK_PIPELINE_CACHE_CREATE_EXTERNALLY_SYNCHRONIZED_BIT_EXT, which this is not.
		VkPipelineCache get_pipeline_cache() const { return m_pipeline_cache; }
#ifdef __APPLE__
		// The RSX thread saves during play, at most once per min_interval; teardown saves with none.
		void save_pipeline_cache(std::chrono::steady_clock::duration min_interval = {}) const;
#endif

		// Writes the driver pipeline cache to disk now if it grew since the last write. The
		// cache is otherwise only written when the device is destroyed, which an Android
		// process killed from the background never reaches. RSX thread only.
#ifdef __APPLE__
		void flush_pipeline_cache() const { save_pipeline_cache(); }
#else
		// Returns at once: the file can be over 60 MB, which on an SD card held the game for seconds.
		void flush_pipeline_cache() const;
#endif

		const gpu_shader_types_support& get_shader_types_support() const { return pgpu->shader_types_support; }
		const custom_border_color_features& get_custom_border_color_support() const { return pgpu->custom_border_color_support; }
		bool get_unsized_array_support() const { return pgpu->unsized_array_support; }

		/**
		 * Array bound to emit for a runtime-sized uniform-block array when the
		 * device cannot do unsized ones. The heaps bind a window of
		 * maxUniformBufferRange and the shader indexes it as
		 * (dynamic_offset / element_size), so this is exactly the highest index
		 * reachable -- not an estimate.
		 */
		// The window the heaps bind a uniform buffer through. Must agree with ubo_array_bound:
		// the shader indexes from the start of this window, so a window wider than the declared
		// array lets an index run past it.
		u32 ubo_window_size(u32 driver_limit) const { return pgpu->ubo_window_clamped ? pgpu->max_ubo_range : driver_limit; }

		u32 ubo_array_bound(u32 element_size) const
		{
			return std::max<u32>(1u, pgpu->max_ubo_range / element_size);
		}
		// Multi-draw needs BOTH the feature and the entry points, which are not the same question.
		//
		// pgpu->multidraw_support.supported is set from the PHYSICAL device's multiDraw feature
		// during enumeration (device.cpp), before a logical device exists -- so it cannot know
		// whether vkGetDeviceProcAddr later returned the functions. The extension entry points are
		// resolved separately in VulkanAPI.cpp and stay NULL when VK_EXT_multi_draw was not
		// actually enabled, or when a driver advertises the feature but does not hand the pointers
		// back. Guarding the call on the feature alone then calls through a null pointer.
		//
		// Observed: SIGSEGV with pc=0 (blr through a null x8) inside VKGSRender::emit_geometry on
		// Adreno, on the multi-draw branch. This is the same class as the null vkWaitForFences seen
		// with a custom Turnip ICD -- an entry point nothing verified before use.
		//
		// VKProcTable.h already documents this contract for EXT_extended_dynamic_state ("these stay
		// null when the extension was not enabled -- only call them behind ...support()"). Multi-draw
		// had the guard but never tied it to the pointers. Checking here rather than at the feature
		// query is deliberate: this is read at draw time, long after the proc table is populated.
		const multidraw_features get_multidraw_support() const
		{
			multidraw_features result = pgpu->multidraw_support;
			result.supported = result.supported && _vkCmdDrawMultiEXT && _vkCmdDrawMultiIndexedEXT;
			return result;
		}

		bool get_shader_stencil_export_support() const { return pgpu->optional_features_support.shader_stencil_export; }
		bool get_depth_bounds_support() const { return pgpu->features.depthBounds != VK_FALSE; }
		bool get_depth_clamp_support() const { return pgpu->features.depthClamp != VK_FALSE; }
		bool get_alpha_to_one_support() const { return pgpu->features.alphaToOne != VK_FALSE; }
		// Multisampled storage images: what the compute MSAA colour conversions need. Turnip has none;
		// without them the conversions run as draws (VKResolveHelper.cpp) and MSAA still works.
		bool get_msaa_storage_support() const { return pgpu->features.shaderStorageImageMultisample != VK_FALSE && pgpu->features.shaderStorageImageWriteWithoutFormat != VK_FALSE; }
		bool get_anisotropic_filtering_support() const { return pgpu->features.samplerAnisotropy != VK_FALSE; }
		bool get_wide_lines_support() const { return pgpu->features.wideLines != VK_FALSE; }
		bool get_conditional_render_support() const { return pgpu->optional_features_support.conditional_rendering; }

		// Topology, cull mode, front face and the depth test are set per draw instead of being
		// baked into a pipeline object. That is what keeps the permutation count down on mobile,
		// where every extra pipeline is a compile stall the first time it is seen and another
		// entry in a cache that already takes minutes to warm. Everything keyed on this must have
		// a static fallback: the extension is core in 1.3 but plenty of shipped Android 11/13
		// drivers predate it.
		bool get_extended_dynamic_state_support() const { return pgpu->optional_features_support.extended_dynamic_state; }

		bool get_unrestricted_depth_range_support() const { return pgpu->optional_features_support.unrestricted_depth_range; }
		bool get_vulkan_memory_model_support() const { return pgpu->optional_features_support.vulkan_memory_model; }
		bool get_null_descriptor_support() const { return pgpu->optional_features_support.null_descriptor; }
		bool get_external_memory_host_support() const { return pgpu->optional_features_support.external_memory_host; }
		bool get_external_memory_ahb_support() const { return pgpu->optional_features_support.external_memory_ahb; }
		bool get_memory_budget_support() const { return pgpu->optional_features_support.memory_budget; }
		bool get_surface_capabilities_2_support() const { return pgpu->optional_features_support.surface_capabilities_2; }
		bool get_debug_utils_support() const;
		bool get_framebuffer_loops_support() const { return pgpu->optional_features_support.framebuffer_loops; }
		bool get_malisx2() const { return pgpu->optional_features_support.malisx2; }
		bool get_rasterization_order_color_support() const { return pgpu->optional_features_support.rasterization_order_color; }
		bool get_store_op_none_support() const { return pgpu->optional_features_support.store_op_none; }
		bool get_barycoords_support() const { return pgpu->optional_features_support.barycentric_coords; }
		bool get_synchronization2_support() const { return pgpu->optional_features_support.synchronization_2; }
		bool get_extended_device_fault_support() const { return pgpu->optional_features_support.extended_device_fault; }
		bool get_texture_compression_bc_support() const { return pgpu->optional_features_support.texture_compression_bc; }
		bool get_provoking_vertex_last_support() const { return pgpu->optional_features_support.provoking_vertex_last; }
		bool get_provoking_vertex_per_pipeline_support() const { return pgpu->optional_features_support.provoking_vertex_per_pipeline; }
		bool get_shader_draw_parameters_support() const { return pgpu->optional_features_support.shader_draw_parameters; }
		bool get_shader_denorm_preserve_f32_support() const { return pgpu->optional_features_support.shader_denorm_preserve_f32; }

		u64 get_descriptor_update_after_bind_support() const { return pgpu->descriptor_indexing_support.update_after_bind_mask; }
		u32 get_descriptor_max_draw_calls() const { return pgpu->descriptor_max_draw_calls; }

		VkQueue get_present_queue() const { return m_present_queue; }
		VkQueue get_graphics_queue() const { return m_graphics_queue; }
		VkQueue get_transfer_queue() const { return m_transfer_queue; }
		u32 get_graphics_queue_family() const { return m_graphics_queue_family; }
		u32 get_present_queue_family() const { return m_graphics_queue_family; }
		u32 get_transfer_queue_family() const { return m_transfer_queue_family; }
		u32 get_transfer_queue_index() const { return m_transfer_queue_index; }

		// The transfer queue is a second queue of the graphics family (no separate transfer+compute
		// family, but the graphics family has more than one queue). Both queues then share layouts,
		// ownership and per-family resources, so callers must not treat them as two families.
		bool transfer_queue_is_spare_graphics_queue() const
		{
			return m_transfer_queue_family == m_graphics_queue_family && m_transfer_queue != m_graphics_queue;
		}

		mem_allocator_base* get_allocator() const { return m_allocator.get(); }

		bool device_lost() const;  // Returns true if the device was valid before the call.
		bool is_lost() const { return m_is_lost; }
		void set_error_handler(std::function<void()> callback) { m_error_handler = callback; }

		operator VkDevice() const { return dev; }
	};

	memory_type_mapping get_memory_mapping(const physical_device& dev);
	gpu_formats_support get_optimal_tiling_supported_formats(const physical_device& dev);

	extern const render_device* g_render_device;
}
