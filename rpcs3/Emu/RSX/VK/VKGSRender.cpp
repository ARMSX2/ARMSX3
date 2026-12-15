#include "Emu/RSX/VK/vkutils/descriptors.h"
#include "stdafx.h"
#include "../Overlays/overlay_compile_notification.h"
#include "../Overlays/Shaders/shader_loading_dialog_native.h"

#include "VKAsyncScheduler.h"
#include "VKCommandStream.h"
#include "VKCommonPipelineLayout.h"
#include "VKCompute.h"
#include "VKGSRender.h"
#include "VKFrameGen.h"
#include "ZeroFG/VKZeroFG.h"
#include "Emu/RSX/rsx_profiler.h"
#include "vk_vspec.h"
#include "vkutils/gpu_timer.h"
#include "VKHelpers.h"
#include "VKRenderPass.h"
#include "VKResourceManager.h"

#include "vkutils/buffer_object.h"
#include "vkutils/scratch.h"

#include "Emu/RSX/rsx_methods.h"
#include "Emu/RSX/Core/RSXRendererFactory.h"
#include "Emu/RSX/Host/MM.h"
#include "Emu/RSX/Host/RSXDMAWriter.h"
#include "Emu/RSX/NV47/HW/context_accessors.define.h"
#include "Emu/Memory/vm_locking.h"

#include "../Program/SPIRVCommon.h"

#include "util/asm.hpp"
#include <vulkan/vulkan_core.h>
#ifdef __APPLE__
#include <TargetConditionals.h>
#include "ios_jit_dual_map.h"
#endif

#if TARGET_OS_IPHONE
namespace
{
	// glslang builds its built-in symbol tables on the first parse of a GLSL version, which costs tens of
	// milliseconds on the RSX thread. The empty shader pays that at boot instead. It uses "#version 450" like the RSX
	// programs, because glslang keeps one set of tables per version.
	std::unique_ptr<named_thread<std::function<void()>>> s_glslang_prewarm;

	void start_glslang_prewarm()
	{
		s_glslang_prewarm = std::make_unique<named_thread<std::function<void()>>>("RSX glslang prewarm"sv, []()
		{
			std::string source = "#version 450\nlayout(location=0) out vec4 ocol;\nvoid main()\n{\n\tocol = vec4(0.);\n}\n";
			std::vector<u32> spv;
			spirv::compile_glsl_to_spv(spv, source, ::glsl::glsl_fragment_program, ::glsl::glsl_rules_vulkan);
		});
	}
}
#endif

namespace vk
{
	VkCompareOp get_compare_func(rsx::comparison_function op, bool reverse_direction = false);

	void on_device_lost()
	{
		// Raise backend intr to replace the renderer
		if (const auto rsxthr = rsx::get_current_renderer())
		{
			rsxthr->raise_backend_interrupt();
		}
	}

	std::pair<VkFormat, VkComponentMapping> get_compatible_surface_format(rsx::surface_color_format color_format)
	{
		const VkComponentMapping o_rgb = { VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_G, VK_COMPONENT_SWIZZLE_B, VK_COMPONENT_SWIZZLE_ONE };
		const VkComponentMapping z_rgb = { VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_G, VK_COMPONENT_SWIZZLE_B, VK_COMPONENT_SWIZZLE_ZERO };

		switch (color_format)
		{
#if !defined(__APPLE__) || !defined(ARCH_X64)
		case rsx::surface_color_format::r5g6b5:
			return std::make_pair(VK_FORMAT_R5G6B5_UNORM_PACK16, vk::default_component_map);

		case rsx::surface_color_format::x1r5g5b5_o1r5g5b5:
			return std::make_pair(VK_FORMAT_A1R5G5B5_UNORM_PACK16, o_rgb);

		case rsx::surface_color_format::x1r5g5b5_z1r5g5b5:
			return std::make_pair(VK_FORMAT_A1R5G5B5_UNORM_PACK16, z_rgb);
#else
		// assign B8G8R8A8_UNORM to formats that are not supported by Metal on non-Apple GPUs
		case rsx::surface_color_format::r5g6b5:
			return std::make_pair(VK_FORMAT_B8G8R8A8_UNORM, vk::default_component_map);

		case rsx::surface_color_format::x1r5g5b5_o1r5g5b5:
			return std::make_pair(VK_FORMAT_B8G8R8A8_UNORM, o_rgb);

		case rsx::surface_color_format::x1r5g5b5_z1r5g5b5:
			return std::make_pair(VK_FORMAT_B8G8R8A8_UNORM, z_rgb);
#endif
		case rsx::surface_color_format::a8r8g8b8:
			return std::make_pair(VK_FORMAT_B8G8R8A8_UNORM, vk::default_component_map);

		case rsx::surface_color_format::a8b8g8r8:
			return std::make_pair(VK_FORMAT_R8G8B8A8_UNORM, vk::default_component_map);

		case rsx::surface_color_format::x8b8g8r8_o8b8g8r8:
			return std::make_pair(VK_FORMAT_R8G8B8A8_UNORM, o_rgb);

		case rsx::surface_color_format::x8b8g8r8_z8b8g8r8:
			return std::make_pair(VK_FORMAT_R8G8B8A8_UNORM, z_rgb);

		case rsx::surface_color_format::x8r8g8b8_z8r8g8b8:
			return std::make_pair(VK_FORMAT_B8G8R8A8_UNORM, z_rgb);

		case rsx::surface_color_format::x8r8g8b8_o8r8g8b8:
			return std::make_pair(VK_FORMAT_B8G8R8A8_UNORM, o_rgb);

		case rsx::surface_color_format::w16z16y16x16:
			return std::make_pair(VK_FORMAT_R16G16B16A16_SFLOAT, vk::default_component_map);

		case rsx::surface_color_format::w32z32y32x32:
			return std::make_pair(VK_FORMAT_R32G32B32A32_SFLOAT, vk::default_component_map);

		case rsx::surface_color_format::b8:
		{
			const VkComponentMapping no_alpha = { VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_ONE };
			return std::make_pair(VK_FORMAT_R8_UNORM, no_alpha);
		}

		case rsx::surface_color_format::g8b8:
		{
			const VkComponentMapping gb_rg = { VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_G, VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_G };
			return std::make_pair(VK_FORMAT_R8G8_UNORM, gb_rg);
		}

		case rsx::surface_color_format::x32:
		{
			const VkComponentMapping rrrr = { VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_R };
			return std::make_pair(VK_FORMAT_R32_SFLOAT, rrrr);
		}

		default:
			rsx_log.error("Surface color buffer: Unsupported surface color format (0x%x)", static_cast<u32>(color_format));
			return std::make_pair(VK_FORMAT_B8G8R8A8_UNORM, vk::default_component_map);
		}
	}

	VkLogicOp get_logic_op(rsx::logic_op op)
	{
		switch (op)
		{
		case rsx::logic_op::logic_clear: return VK_LOGIC_OP_CLEAR;
		case rsx::logic_op::logic_and: return VK_LOGIC_OP_AND;
		case rsx::logic_op::logic_and_reverse: return VK_LOGIC_OP_AND_REVERSE;
		case rsx::logic_op::logic_copy: return VK_LOGIC_OP_COPY;
		case rsx::logic_op::logic_and_inverted: return VK_LOGIC_OP_AND_INVERTED;
		case rsx::logic_op::logic_noop: return VK_LOGIC_OP_NO_OP;
		case rsx::logic_op::logic_xor: return VK_LOGIC_OP_XOR;
		case rsx::logic_op::logic_or : return VK_LOGIC_OP_OR;
		case rsx::logic_op::logic_nor: return VK_LOGIC_OP_NOR;
		case rsx::logic_op::logic_equiv: return VK_LOGIC_OP_EQUIVALENT;
		case rsx::logic_op::logic_invert: return VK_LOGIC_OP_INVERT;
		case rsx::logic_op::logic_or_reverse: return VK_LOGIC_OP_OR_REVERSE;
		case rsx::logic_op::logic_copy_inverted: return VK_LOGIC_OP_COPY_INVERTED;
		case rsx::logic_op::logic_or_inverted: return VK_LOGIC_OP_OR_INVERTED;
		case rsx::logic_op::logic_nand: return VK_LOGIC_OP_NAND;
		case rsx::logic_op::logic_set: return VK_LOGIC_OP_SET;
		default:
			fmt::throw_exception("Unknown logic op 0x%x", static_cast<u32>(op));
		}
	}

	VkBlendFactor get_blend_factor(rsx::blend_factor factor)
	{
		switch (factor)
		{
		case rsx::blend_factor::one: return VK_BLEND_FACTOR_ONE;
		case rsx::blend_factor::zero: return VK_BLEND_FACTOR_ZERO;
		case rsx::blend_factor::src_alpha: return VK_BLEND_FACTOR_SRC_ALPHA;
		case rsx::blend_factor::dst_alpha: return VK_BLEND_FACTOR_DST_ALPHA;
		case rsx::blend_factor::src_color: return VK_BLEND_FACTOR_SRC_COLOR;
		case rsx::blend_factor::dst_color: return VK_BLEND_FACTOR_DST_COLOR;
		case rsx::blend_factor::constant_color: return VK_BLEND_FACTOR_CONSTANT_COLOR;
		case rsx::blend_factor::constant_alpha: return VK_BLEND_FACTOR_CONSTANT_ALPHA;
		case rsx::blend_factor::one_minus_src_color: return VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
		case rsx::blend_factor::one_minus_dst_color: return VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
		case rsx::blend_factor::one_minus_src_alpha: return VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
		case rsx::blend_factor::one_minus_dst_alpha: return VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
		case rsx::blend_factor::one_minus_constant_alpha: return VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_ALPHA;
		case rsx::blend_factor::one_minus_constant_color: return VK_BLEND_FACTOR_ONE_MINUS_CONSTANT_COLOR;
		case rsx::blend_factor::src_alpha_saturate: return VK_BLEND_FACTOR_SRC_ALPHA_SATURATE;
		default:
			fmt::throw_exception("Unknown blend factor 0x%x", static_cast<u32>(factor));
		}
	}

	VkBlendOp get_blend_op(rsx::blend_equation op)
	{
		switch (op)
		{
		case rsx::blend_equation::add_signed:
			rsx_log.error("blend equation add_signed used. Emulating using FUNC_ADD");
			[[fallthrough]];
		case rsx::blend_equation::add: return VK_BLEND_OP_ADD;
		case rsx::blend_equation::reverse_add_signed:
			rsx_log.error("blend equation reverse_add_signed used. Emulating using FUNC_ADD");
			return VK_BLEND_OP_ADD;
		case rsx::blend_equation::subtract: return VK_BLEND_OP_SUBTRACT;
		case rsx::blend_equation::reverse_subtract_signed:
			rsx_log.error("blend equation reverse_subtract_signed used. Emulating using FUNC_REVERSE_SUBTRACT");
			[[fallthrough]];
		case rsx::blend_equation::reverse_subtract: return VK_BLEND_OP_REVERSE_SUBTRACT;
		case rsx::blend_equation::min: return VK_BLEND_OP_MIN;
		case rsx::blend_equation::max: return VK_BLEND_OP_MAX;
		default:
			fmt::throw_exception("Unknown blend op: 0x%x", static_cast<u32>(op));
		}
	}

	VkStencilOp get_stencil_op(rsx::stencil_op op)
	{
		switch (op)
		{
		case rsx::stencil_op::keep: return VK_STENCIL_OP_KEEP;
		case rsx::stencil_op::zero: return VK_STENCIL_OP_ZERO;
		case rsx::stencil_op::replace: return VK_STENCIL_OP_REPLACE;
		case rsx::stencil_op::incr: return VK_STENCIL_OP_INCREMENT_AND_CLAMP;
		case rsx::stencil_op::decr: return VK_STENCIL_OP_DECREMENT_AND_CLAMP;
		case rsx::stencil_op::invert: return VK_STENCIL_OP_INVERT;
		case rsx::stencil_op::incr_wrap: return VK_STENCIL_OP_INCREMENT_AND_WRAP;
		case rsx::stencil_op::decr_wrap: return VK_STENCIL_OP_DECREMENT_AND_WRAP;
		default:
			fmt::throw_exception("Unknown stencil op: 0x%x", static_cast<u32>(op));
		}
	}

	VkFrontFace get_front_face(rsx::front_face ffv)
	{
		switch (ffv)
		{
		case rsx::front_face::cw: return VK_FRONT_FACE_CLOCKWISE;
		case rsx::front_face::ccw: return VK_FRONT_FACE_COUNTER_CLOCKWISE;
		default:
			fmt::throw_exception("Unknown front face value: 0x%x", static_cast<u32>(ffv));
		}
	}

	VkCullModeFlags get_cull_face(rsx::cull_face cfv)
	{
		switch (cfv)
		{
		case rsx::cull_face::back: return VK_CULL_MODE_BACK_BIT;
		case rsx::cull_face::front: return VK_CULL_MODE_FRONT_BIT;
		case rsx::cull_face::front_and_back: return VK_CULL_MODE_FRONT_AND_BACK;
		default:
			fmt::throw_exception("Unknown cull face value: 0x%x", static_cast<u32>(cfv));
		}
	}

	struct vertex_input_assembly_state
	{
		VkPrimitiveTopology primitive;
		VkBool32 restart_index_enabled;
	};

	vertex_input_assembly_state decode_vertex_input_assembly_state(rsx::context* ctx)
	{
		vertex_input_assembly_state state{};
		const auto& current_draw = REGS(ctx)->current_draw_clause;
		const auto [primitive, emulated_primitive] = vk::get_appropriate_topology(current_draw.primitive);

		if (ctx->draw_state.input_assembly.restart_index_enabled &&
			!current_draw.is_disjoint_primitive &&
			current_draw.command == rsx::draw_command::indexed &&
			!emulated_primitive &&
			!vk::emulate_primitive_restart(current_draw.primitive))
		{
			state.restart_index_enabled = VK_TRUE;
		}

		state.primitive = primitive;
		return state;
	}

	// TODO: This should be deprecated soon (kd)
	vk::pipeline_props decode_rsx_state(
		const rsx::context* ctx,
		const vertex_input_assembly_state& vertex_input,
		vk::render_target* ds,
		const rsx::backend_configuration& m_config,
		u8 num_draw_buffers,
		u8 num_rasterization_samples,
		bool depth_bounds_support,
		bool force_disable_blending,
		bool force_depth_clamp)
	{
		vk::pipeline_props properties{};

		const auto& raster = ctx->draw_state.raster;
		const auto& depth_stencil = ctx->draw_state.depth_stencil;
		const auto& blend = ctx->draw_state.blend;
		const auto& multisample = ctx->draw_state.multisample;

		// Input assembly
		properties.state.set_primitive_type(vertex_input.primitive);
		properties.state.enable_primitive_restart(vertex_input.restart_index_enabled);

		// Rasterizer state
		properties.state.set_attachment_count(num_draw_buffers);
		properties.state.set_front_face(vk::get_front_face(raster.front_face_mode));
		if (!force_depth_clamp) [[ likely ]]
		{
			properties.state.enable_depth_clamp(depth_stencil.depth_clamp_enabled || !depth_stencil.depth_clip_enabled);
		}
		else
		{
			// Depth clip and clamp are emulated in the fragment shader
			properties.state.enable_depth_clamp(true);
		}
		properties.state.enable_depth_bias(true);
		properties.state.enable_depth_bounds_test(depth_bounds_support);

		if (depth_stencil.depth_test_enabled)
		{
			//NOTE: Like stencil, depth write is meaningless without depth test
			properties.state.set_depth_mask(depth_stencil.depth_write_enabled);
			properties.state.enable_depth_test(vk::get_compare_func(depth_stencil.depth_func));
		}

		if (raster.cull_face_enabled)
		{
			properties.state.enable_cull_face(vk::get_cull_face(raster.cull_face_mode));
		}

		for (uint index = 0; index < num_draw_buffers; ++index)
		{
			const auto& color_mask = blend.color_mask[index];
			properties.state.set_color_mask(index, color_mask.r, color_mask.g, color_mask.b, color_mask.a);
		}

		// LogicOp and Blend are mutually exclusive. If both are enabled, LogicOp takes precedence.
		if (blend.logic_op_enabled)
		{
			properties.state.enable_logic_op(vk::get_logic_op(blend.logic_operation));
		}
		else if (!force_disable_blending)
		{
			VkBlendFactor sfactor_rgb, sfactor_a, dfactor_rgb, dfactor_a;
			VkBlendOp equation_rgb, equation_a;

			if (const auto blend_enabled = blend.enable_mask)
			{
				sfactor_rgb = vk::get_blend_factor(blend.sfactor_rgb);
				sfactor_a = vk::get_blend_factor(blend.sfactor_a);
				dfactor_rgb = vk::get_blend_factor(blend.dfactor_rgb);
				dfactor_a = vk::get_blend_factor(blend.dfactor_a);
				equation_rgb = vk::get_blend_op(blend.equation_rgb);
				equation_a = vk::get_blend_op(blend.equation_a);

				for (u8 idx = 0; idx < num_draw_buffers; ++idx)
				{
					if (blend_enabled & (1u << idx))
					{
						properties.state.enable_blend(idx, sfactor_rgb, sfactor_a, dfactor_rgb, dfactor_a, equation_rgb, equation_a);
					}
				}
			}
		}

		if (depth_stencil.stencil_test_enabled)
		{
			if (!depth_stencil.two_sided_stencil_test_enabled)
			{
				properties.state.enable_stencil_test(
					vk::get_stencil_op(depth_stencil.front.op_fail),
					vk::get_stencil_op(depth_stencil.front.op_zfail),
					vk::get_stencil_op(depth_stencil.front.op_zpass),
					vk::get_compare_func(depth_stencil.front.func),
					0xFF, 0xFF); //write mask, func_mask, ref are dynamic
			}
			else
			{
				properties.state.enable_stencil_test_separate(0,
					vk::get_stencil_op(depth_stencil.front.op_fail),
					vk::get_stencil_op(depth_stencil.front.op_zfail),
					vk::get_stencil_op(depth_stencil.front.op_zpass),
					vk::get_compare_func(depth_stencil.front.func),
					0xFF, 0xFF); //write mask, func_mask, ref are dynamic

				properties.state.enable_stencil_test_separate(1,
					vk::get_stencil_op(depth_stencil.back.op_fail),
					vk::get_stencil_op(depth_stencil.back.op_zfail),
					vk::get_stencil_op(depth_stencil.back.op_zpass),
					vk::get_compare_func(depth_stencil.back.func),
					0xFF, 0xFF); //write mask, func_mask, ref are dynamic
			}

			if (ds && ds->samples() > 1 && !(ds->stencil_init_flags & 0xFF00))
			{
				if (properties.state.ds.front.failOp != VK_STENCIL_OP_KEEP ||
					properties.state.ds.front.depthFailOp != VK_STENCIL_OP_KEEP ||
					properties.state.ds.front.passOp != VK_STENCIL_OP_KEEP ||
					properties.state.ds.back.failOp != VK_STENCIL_OP_KEEP ||
					properties.state.ds.back.depthFailOp != VK_STENCIL_OP_KEEP ||
					properties.state.ds.back.passOp != VK_STENCIL_OP_KEEP)
				{
					// Toggle bit 9 to signal require full bit-wise transfer
					ds->stencil_init_flags |= (1 << 8);
				}
			}
		}

		if (m_config.supports_hw_a2c || num_rasterization_samples > 1)
		{
			const bool alpha_to_one_enable = multisample.alpha_to_one_enabled && m_config.supports_hw_a2one;

			properties.state.set_multisample_state(
				num_rasterization_samples,
				multisample.sample_mask,
				multisample.msaa_enabled,
				multisample.alpha_to_coverage_enabled,
				alpha_to_one_enable);

			// A problem observed on multiple GPUs is that interior geometry edges can resolve 0 samples unless we force shading rate of 1.
			// For whatever reason, the way MSAA images are 'resolved' on PS3 bypasses this issue.
			// NOTE: We do not do image resolve at all, the output is merely 'exploded' and the guest application is responsible for doing the resolve in software as it is on real hardware.
			properties.state.set_multisample_shading_rate(1.f);
		}

		// Last, after the stencil block above has finished reading state.ds -- this erases the
		// fields the draw path sets per draw and nothing may look at them afterwards.
		vk::normalize_dynamic_pipeline_state(properties);

		return properties;
	}
}

VKGSRender::VKGSRender(rsx::context* ctx, rsx::display_output* output) noexcept : render_backend(ctx, output)
{
	on_bind_context(m_ctx);

	// Initialize dependencies
	g_fxo->need<rsx::dma_manager>();
	g_fxo->need<vk::driver_manager_thread>();

	// ZeroFG is chosen in the same selector as LSFG: read before the instance, which is created at 1.3
	// when it is on (device B shares it). A no-op unless built in (Android arm64).
	VKZeroFG::SetUserSettings(zerofg_wanted(), zerofg_multiplier());

	if (!m_instance.create("RPCS3"))
	{
		rsx_log.fatal("Could not find a Vulkan compatible GPU driver. Your GPU(s) may not support Vulkan, or you need to install the Vulkan runtime and drivers");
		m_device = VK_NULL_HANDLE;
		return;
	}

	m_instance.bind();

	std::vector<vk::physical_device>& gpus = m_instance.enumerate_devices();

	// Actually confirm  that the loader found at least one compatible device
	// This should not happen unless something is wrong with the driver setup on the target system
	if (gpus.empty())
	{
		//We can't throw in Emulator::Load, so we show error and return
		rsx_log.fatal("No compatible GPU devices found");
		m_device = VK_NULL_HANDLE;
		return;
	}

	bool gpu_found = false;
	std::string adapter_name = g_cfg.video.vk.adapter;

	display_handle_t display = m_frame->handle();

#ifdef HAVE_X11
	std::visit([this](auto&& p) {
		using T = std::decay_t<decltype(p)>;
		if constexpr (std::is_same_v<T, std::pair<Display*, Window>>)
		{
			m_display_handle = p.first; XFlush(m_display_handle);
		}
	}, display);
#endif

	for (auto &gpu : gpus)
	{
		if (gpu.get_name() == adapter_name)
		{
			m_swapchain.reset(m_instance.create_swapchain(display, gpu));
			gpu_found = true;
			break;
		}
	}

	if (!gpu_found || adapter_name.empty())
	{
		m_swapchain.reset(m_instance.create_swapchain(display, gpus[0]));
	}

	if (!m_swapchain)
	{
		m_device = VK_NULL_HANDLE;
		rsx_log.fatal("Could not successfully initialize a swapchain");
		return;
	}

	m_device = const_cast<vk::render_device*>(&m_swapchain->get_device());
	m_device->set_error_handler(vk::on_device_lost);

	vk::set_current_renderer(m_swapchain->get_device());
	vk::init();

	m_swapchain_dims.width = m_frame->client_width();
	m_swapchain_dims.height = m_frame->client_height();

	// Read with the same setting init() reads to pick the present mode. See m_swapchain_framegen.
	m_swapchain_framegen = lsfg_wanted();
	m_swapchain_zerofg = zerofg_wanted();
	m_swapchain_prerotation = !g_cfg.video.disable_swapchain_prerotation;

	if (!m_swapchain->init(m_swapchain_dims.width, m_swapchain_dims.height))
	{
		swapchain_unavailable = true;
	}
	else
	{
		// Same as in reinitialize_swapchain: the surface can hand back a different extent
		// than the one requested, and m_swapchain_dims sizes the present framebuffer.
		m_swapchain_dims.width = m_swapchain->get_width();
		m_swapchain_dims.height = m_swapchain->get_height();
	}

	// ZeroFG's own device on this GPU, now that this one is up, when ZeroFG is on. Never fails this one:
	// any problem leaves ZeroFG off and logged. The window is offered to it on the first present (flip).
	// ZeroFG keeps this device's details either way: switched on later in the game, its device comes up
	// then, and it goes again when switched off (zerofg_update_authority).
	{
		const vk::physical_device& gpu = m_device->gpu();
		VkPhysicalDeviceProperties gpu_props{};
		vkGetPhysicalDeviceProperties(gpu, &gpu_props);

		VKZeroFG::SourceDevice source;
		source.instance = gpu;
		source.instance_api_version = VKZeroFG::InstanceApiVersion(VK_API_VERSION_1_2);
		source.physical_device = gpu;
		source.device = *m_device;
		source.queue = m_device->get_graphics_queue();
		source.queue_family = m_device->get_graphics_queue_family();
		source.api_version = gpu_props.apiVersion;
#ifdef __APPLE__
		source.transfer_queue_family = m_device->get_transfer_queue_family();
#endif
		VKZeroFG::OnDeviceCreated(source);
	}

	// create command buffer...
	m_command_buffer_pool.create((*m_device), m_device->get_graphics_queue_family());
	m_primary_cb_list.create(m_command_buffer_pool, vk::command_buffer::access_type_hint::flush_only);
	m_current_command_buffer = m_primary_cb_list.get();
	m_current_command_buffer->begin();
	vk::get_gpu_timer().begin(*m_current_command_buffer, vk::gpu_timer::region::frame);

	// Early submit: read once per renderer, so each boot uses its own game's value.
	// A threshold below 256 would break the render pass every few draws.
	if (const u32 threshold = g_cfg.video.vk.early_submit_draw_threshold.get())
	{
		m_early_submit_threshold = std::max(threshold, 256u);
		rsx_log.notice("VK: early submit after %u draws", m_early_submit_threshold);
	}

	m_early_submit_check_at = m_early_submit_threshold ? m_early_submit_threshold : umax;

	// Create secondary command_buffer for parallel operations
	m_secondary_command_buffer_pool.create((*m_device), m_device->get_graphics_queue_family());
	m_secondary_cb_list.create(m_secondary_command_buffer_pool, vk::command_buffer::access_type_hint::all);

	//Occlusion
	m_occlusion_query_manager = std::make_unique<vk::query_pool_manager>(*m_device, VK_QUERY_TYPE_OCCLUSION, OCCLUSION_MAX_POOL_SIZE);
	m_occlusion_map.resize(rsx::reports::occlusion_query_count);

	if (g_cfg.video.precise_zpass_count)
	{
		m_occlusion_query_manager->set_control_flags(VK_QUERY_CONTROL_PRECISE_BIT, 0);
	}

#ifdef __APPLE__
	// A low-memory device starts these 64 MiB rings at 16 MiB; each still grows in 64 MiB steps
	u32 big_ring_m = 64;
#ifdef ARCH_ARM64
	if (utils::low_memory_device())
	{
		big_ring_m = 16;
		rsx_log.notice("Low-memory device: the attrib and shader interpreter rings start at %u MiB", big_ring_m);
	}
#endif

#endif
	// ARMSX3: vertex fetch specialization, decided once per boot from this boot's configuration,
	// before any vertex program exists (vk_vspec.h). It fetches attributes straight from the
	// attribute ring through vertex input bindings, so only then does the ring need that usage.
	const bool vspec_on = vk::vspec::activate(g_cfg.video.vk.vertex_fetch_specialization.get(), *m_device,
		vk::get_heap_compatible_buffer_types());
	const VkBufferUsageFlags attrib_ring_usage = vspec_on
		? (VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT)
		: VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT;

	// VRAM allocation
	// This first set is bound persistently, so grow notifications are enabled.
#ifdef __APPLE__
	m_attrib_ring_info.create(attrib_ring_usage, big_ring_m * 0x100000, vk::heap_pool_default, "attrib buffer", 0x400000, VK_TRUE);
#else
	m_attrib_ring_info.create(attrib_ring_usage, VK_ATTRIB_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_default, "attrib buffer", 0x400000, VK_TRUE);
#endif
	m_fragment_env_ring_info.create(VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, VK_UBO_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_low_latency, "fragment env buffer", 0x10000, VK_TRUE);
	m_vertex_env_ring_info.create(VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, VK_UBO_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_default, "vertex env buffer", 0x10000, VK_TRUE);
	m_fragment_texture_params_ring_info.create(VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, VK_UBO_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_low_latency, "fragment texture params buffer", 0x10000, VK_TRUE);
	m_vertex_layout_ring_info.create(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, VK_UBO_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_default, "vertex layout buffer", 0x10000, VK_TRUE);
	m_fragment_constants_ring_info.create(VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, VK_UBO_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_low_latency, "fragment constants buffer", 0x10000, VK_TRUE);
	m_transform_constants_ring_info.create(VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, VK_TRANSFORM_CONSTANTS_BUFFER_SIZE_M * 0x100000, vk::heap_pool_default, "transform constants buffer", 0x10000, VK_TRUE);
	m_raster_env_ring_info.create(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, VK_UBO_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_low_latency, "raster env buffer", 0x10000, VK_TRUE);
	// Below here, we do not bind these persistently. Each draw call specifies the range manually so we do not need heap_grow notifications.
	m_instancing_buffer_ring_info.create(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, VK_TRANSFORM_CONSTANTS_BUFFER_SIZE_M * 0x100000, vk::heap_pool_default, "instancing data buffer");
	m_index_buffer_ring_info.create(VK_BUFFER_USAGE_INDEX_BUFFER_BIT, VK_INDEX_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_default, "index buffer");
	m_texture_upload_buffer_ring_info.create(VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_TEXTURE_UPLOAD_RING_BUFFER_SIZE_M * 0x100000, vk::heap_pool_default, "texture upload buffer", 32 * 0x100000);

	vk::data_heap_manager::register_ring_buffers
	({
		std::ref(m_attrib_ring_info),
		std::ref(m_fragment_env_ring_info),
		std::ref(m_vertex_env_ring_info),
		std::ref(m_fragment_texture_params_ring_info),
		std::ref(m_vertex_layout_ring_info),
		std::ref(m_fragment_constants_ring_info),
		std::ref(m_transform_constants_ring_info),
		std::ref(m_index_buffer_ring_info),
		std::ref(m_texture_upload_buffer_ring_info),
		std::ref(m_raster_env_ring_info),
		std::ref(m_instancing_buffer_ring_info)
	});

	m_flushable_data_heaps = vk::data_heap_manager::to_list().filter(FN(x->has_shadow()));

	const auto shadermode = g_cfg.video.shadermode.get();

	if (shadermode == shader_mode::async_with_interpreter || shadermode == shader_mode::interpreter_only)
	{
#ifdef __APPLE__
		m_vertex_instructions_buffer.create(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, big_ring_m * 0x100000, vk::heap_pool_low_latency, "vertex instructions buffer", 512 * 16);
		m_fragment_instructions_buffer.create(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, big_ring_m * 0x100000, vk::heap_pool_low_latency, "fragment instructions buffer", 2048);
#else
		m_vertex_instructions_buffer.create(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, 64 * 0x100000, vk::heap_pool_low_latency, "vertex instructions buffer", 512 * 16);
		m_fragment_instructions_buffer.create(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, 64 * 0x100000, vk::heap_pool_low_latency, "fragment instructions buffer", 2048);
#endif

		vk::data_heap_manager::register_ring_buffers
		({
			std::ref(m_vertex_instructions_buffer),
			std::ref(m_fragment_instructions_buffer)
		});
	}

	// Initialize optional allocation information with placeholders
	m_vertex_env_buffer_info = { *m_vertex_env_ring_info.heap, 0, VK_WHOLE_SIZE };
	m_vertex_constants_buffer_info = { *m_transform_constants_ring_info.heap, 0, VK_WHOLE_SIZE };
	m_fragment_env_buffer_info = { *m_fragment_env_ring_info.heap, 0, VK_WHOLE_SIZE };
	m_fragment_texture_params_buffer_info = { *m_fragment_texture_params_ring_info.heap, 0, VK_WHOLE_SIZE };
	m_raster_env_buffer_info = { *m_raster_env_ring_info.heap, 0, VK_WHOLE_SIZE };
	m_vertex_layout_stream_info = { *m_vertex_layout_ring_info.heap, 0, VK_WHOLE_SIZE };
	m_fragment_constants_buffer_info = { *m_fragment_constants_ring_info.heap, 0, VK_WHOLE_SIZE };

	const auto& limits = m_device->gpu().get_limits();
	m_texbuffer_view_size = std::min(limits.maxTexelBufferElements, VK_ATTRIB_RING_BUFFER_SIZE_M * 0x100000u);

	// Initialize bulk allocators
	// Vertex env entries are 96 bytes, but the shader indexes them from the start of a UBO window
	// ((offset - window start) / 96). Keep every block and every window start on a multiple of
	// 768 (the LCM of 256 and 96) so the index is exact at any maxUniformBufferRange. With a 1 MiB
	// limit, 256-aligned windows started 32 or 64 bytes off and two of every three windows read
	// the wrong entry.
	m_vertex_env_allocator = std::make_unique<rsx::data_heap::bulk_allocator<256, 96>>(
		m_vertex_env_ring_info,
		std::min<u32>(limits.maxUniformBufferRange / 96u, 1024u) & ~7u);

	m_transform_constants_allocator = std::make_unique<rsx::data_heap::bulk_allocator<256, 16>>(
		m_transform_constants_ring_info,
		std::min<u32>(limits.maxUniformBufferRange / 16u, 8192u)
	);

	m_fragment_constants_allocator = std::make_unique<rsx::data_heap::bulk_allocator<256, 16>>(
		m_fragment_constants_ring_info,
		std::min<u32>(limits.maxUniformBufferRange / 16u, 8192u)
	);

	if (m_texbuffer_view_size < 0x800000)
	{
		// Old Mali drivers report 64K elements here. A draw past the limit stops the game with "GPU driver
		// limit" (throw_vertex_view_limit in VKVertexBuffers.cpp), so say up front that it can.
		rsx_log.warning("This GPU driver allows only %u KB of vertex data per draw. A game that draws more at once stops with \"GPU driver limit\".", m_texbuffer_view_size / 1024);
	}

	m_max_async_frames = m_swapchain->get_swap_image_count();
	m_frame_context_storage.resize(m_max_async_frames);
	m_current_frame = &m_frame_context_storage[0];

	for (auto& ctx : m_frame_context_storage)
	{
		ctx.init(*m_device);
	}

	const auto& memory_map = m_device->get_memory_mapping();
	null_buffer = std::make_unique<vk::buffer>(*m_device, 32, memory_map.device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT, 0, VMM_ALLOCATION_POOL_UNDEFINED);
	null_buffer_view = std::make_unique<vk::buffer_view>(*m_device, null_buffer->value, VK_FORMAT_R8_UINT, 0, 32);

	// Fence poll completion markers, see arm_completion_marker. Read once per renderer, so each boot
	// uses its own game's setting. Allocated here and not on first use, which is inside a submit,
	// where an allocation must not ask for a flush.
	if (g_cfg.video.vk.fence_poll_completion_markers)
	{
		// One word per primary command buffer, cleared once and kept mapped, so checking a command
		// buffer costs a memory read. Host coherent: the GPU's write reaches that read without an
		// invalidate.
		const u64 size = VK_MAX_ASYNC_CB_COUNT * sizeof(u32);
		m_cb_done_markers = std::make_unique<vk::buffer>(*m_device, size, memory_map.host_visible_coherent,
			VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VMM_ALLOCATION_POOL_SYSTEM);
		m_cb_done_marker_map = static_cast<u32*>(m_cb_done_markers->map(0, size));
		std::memset(m_cb_done_marker_map, 0, size);

		// A previous renderer may have given up on them; this one starts trusting them again
		vk::g_completion_marker_failed = false;
		rsx_log.notice("VK: fence poll completion markers on");
	}

	// Initialize the shader compiler stack
#ifdef ANDROID
	// Not every thread on Android. The workers are pinned to thread_class::general, which is the
	// little cluster on big.LITTLE (see decay_num_worker_threads), so a worker per SoC thread stacks
	// several on each little core: no faster, and each extra concurrent pipeline compile is more
	// driver memory on phones that already run close to the low-memory killer.
	const int preferred_compiler_threads = g_cfg.video.shader_compiler_threads_count;
#elif defined(__APPLE__) && defined(ARCH_ARM64)
	// 0 picks the efficiency-core count, and iOS kills its shader compiler service under memory pressure
	const int preferred_compiler_threads = g_cfg.video.shader_compiler_threads_count;
#else
	const int preferred_compiler_threads = g_cfg.video.shader_compiler_threads_count == 0
		? utils::get_thread_count()                   // We spawn the initial pipe compiler with all threads during the boot sequence by default.
		: g_cfg.video.shader_compiler_threads_count;  // Respect user override if set
#endif

	spirv::initialize_compiler_context();
#if TARGET_OS_IPHONE
	start_glslang_prewarm();
#endif
	vk::initialize_pipe_compiler(preferred_compiler_threads);

	m_prog_buffer = std::make_unique<vk::program_cache>
	(
		[this](const vk::pipeline_props& props, const RSXVertexProgram& vp, const RSXFragmentProgram& fp)
		{
			// Program was linked or queued for linking
			m_shaders_cache->store(props, vp, fp);
		}
	);

	// The on-disk cache stores pipeline_props as a raw struct, so the meaning of the bytes is
	// what the version directory has to protect -- not just their layout. Two things move here:
	// v1.95 -> v1.96 because the fields normalize_dynamic_pipeline_state() erases changed what a
	// given props means, and the "-eds" suffix because whether they were erased depends on the
	// DEVICE, not on the build. A user swapping in a driver through adrenotools can lose the
	// extension between two runs of the same game, and reading a normalized entry back without
	// it would build pipelines with culling off and the depth test disabled -- silently, since
	// nothing in the entry says which convention wrote it.
	//
	// "-nofbl" is a WEAKER argument than "-eds", and deliberately narrower. pipeline_props
	// carries renderpass_key, which encodes each attachment's VkImageLayout -- including
	// VK_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL_EXT, which is not a legal VkImageLayout
	// at all unless VK_EXT_attachment_feedback_loop_layout was enabled on THIS device. The bytes
	// mean the same thing everywhere; the entry is simply UNUSABLE, because renderpass_key is
	// part of pipeline_key, so a key this device can never produce can never match at draw time
	// and the pipeline gets recompiled live mid-frame instead. Observed on an Adreno 830: Turnip
	// exposes the extension, the stock Qualcomm blob (512.800.72) does not, and a cache written
	// under one and replayed under the other fed vkCreateRenderPass a layout the device never
	// agreed to (~40 validation errors, all accepted by the driver).
	//
	// Android-only, and suffixed on the ABSENCE of the extension, because only Android lets the
	// driver change under a running install (adrenotools). A desktop driver update only ever
	// GAINS this extension, which produces dead entries, never invalid ones, and get_renderpass
	// already clamps the layout on any device that lacks it -- so MoltenVK, pre-2023
	// NVIDIA/AMD/Intel and older Mesa keep the directory they are using instead of eating a
	// live mid-gameplay rebuild of the whole pipeline cache.
#ifdef __APPLE__
	// The leading-literal skip changes fragment program hashes, so pipelines cached before it must not be replayed
	std::string shader_cache_version = m_device->get_extended_dynamic_state_support() ? "v1.96.1-eds" : "v1.96.1";
#else
	std::string shader_cache_version = m_device->get_extended_dynamic_state_support() ? "v1.96-eds" : "v1.96";
#endif
#ifdef __ANDROID__
	if (!m_device->get_framebuffer_loops_support())
	{
		shader_cache_version += "-nofbl";
	}
#endif

	m_shaders_cache = std::make_unique<vk::shader_cache>(*m_prog_buffer, "vulkan", shader_cache_version);

	// Pre-initialising swapchain images is only legal for a swapchain WE own.
	//
	// On a WSI swapchain these images belong to the presentation engine until
	// vkAcquireNextImageKHR hands one over, and that includes their layout. Barriering and
	// clearing all of them here is "vkQueueSubmit(): pSubmits[0] performs a layout transition
	// on presentable VkImage ..., but the image has not been acquired from VkSwapchainKHR",
	// which the validation layers report once per image on every swapchain build. The command
	// buffer this is recorded into is also submitted with no wait semaphore, so there is not
	// even an implicit dependency on the presentation engine being finished with them.
	//
	// The loop existed only to bootstrap flip()'s assumption that an acquired image is already
	// in PRESENT_SRC_KHR. flip() no longer assumes that: it starts each acquired image at
	// VK_IMAGE_LAYOUT_UNDEFINED and explicitly tests that the blit covers the whole surface,
	// clearing it when it does not. See VKPresent.cpp.
	//
	// The native/headless swapchain owns its images outright and is never acquired from a
	// presentation engine, so it keeps the old behaviour verbatim.
	if (m_swapchain->is_headless())
	{
		for (u32 i = 0; i < m_swapchain->get_swap_image_count(); ++i)
		{
			const auto target_layout = m_swapchain->get_optimal_present_layout();
			const auto target_image = m_swapchain->get_image(i);
			VkClearColorValue clear_color{};
			VkImageSubresourceRange range = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };

			vk::change_image_layout(*m_current_command_buffer, target_image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, range);
			vkCmdClearColorImage(*m_current_command_buffer, target_image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &clear_color, 1, &range);
			vk::change_image_layout(*m_current_command_buffer, target_image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, target_layout, range);
		}
	}

	vk::get_overlay_pass<vk::ui_overlay_renderer>()->init(*m_current_command_buffer, m_texture_upload_buffer_ring_info);

	if (shadermode == shader_mode::async_with_interpreter || shadermode == shader_mode::interpreter_only)
	{
		m_shader_interpreter.init(m_ctx, *m_device);
	}

	m_config.supports_multidraw = true;
	m_config.supports_hw_instanced_rendering = true;
	m_config.supports_programmable_blending = true;

	m_config.supports_extended_depth_range = m_device->get_unrestricted_depth_range_support();
	m_config.supports_last_provoking_vertex = m_device->get_provoking_vertex_last_support();
	if (!m_config.supports_last_provoking_vertex)
	{
		rsx_log.warning("VK_EXT_provoking_vertex with provokingVertexLast is unavailable; RSX flat shading will fall back to smooth interpolation.");
	}

	// NVIDIA has broken attribute interpolation
	m_config.supports_normalized_barycentrics = (
		!vk::is_NVIDIA(vk::get_driver_vendor()) ||
		!m_device->get_barycoords_support() ||
		g_cfg.video.shader_precision == gpu_preset_level::low);

	// NOTE: We do not actually need multiple sample support for A2C to work
	// This is here for visual consistency - will be removed when AA problems due to mipmaps are fixed
	if (g_cfg.video.antialiasing_level != msaa_level::none)
	{
		m_config.supports_hw_msaa = true;
		m_config.supports_hw_a2c = true;
		m_config.supports_hw_a2c_1spp = true;
		m_config.supports_hw_a2one = m_device->get_alpha_to_one_support();
	}

	// Framebufferless rendering. Zero-attachment subpasses can only rasterize at the sample counts reported for them.
	const VkSampleCountFlags required_sample_counts = (g_cfg.video.antialiasing_level == msaa_level::_auto)
		? VK_SAMPLE_COUNT_1_BIT | VK_SAMPLE_COUNT_2_BIT | VK_SAMPLE_COUNT_4_BIT
		: VK_SAMPLE_COUNT_1_BIT;

	if (const auto supported_sample_counts = m_device->gpu().get_limits().framebufferNoAttachmentsSampleCounts & required_sample_counts;
		supported_sample_counts == required_sample_counts)
	{
		m_config.supports_framebufferless_rendering = true;
	}
	else
	{
		rsx_log.warning("Framebufferless rendering is not supported with the current MSAA configuration. Some occlusion queries may return incorrect results.");
	}

	// NOTE: On NVIDIA cards going back decades (including the PS3) there is a slight normalization inaccuracy in compressed formats.
	// Confirmed in BLES01916 (The Evil Within) which uses RGB565 for some virtual texturing data.
	m_config.supports_hw_renormalization = vk::is_NVIDIA(vk::get_driver_vendor());

	// Conditional rendering support
	// Do not use on MVK due to a speedhack we rely on (streaming results without stopping the current renderpass)
	// If we break the renderpasses, MVK loses around 75% of its performance in troublesome spots compared to just doing a CPU sync
	m_config.supports_hw_conditional_render = (vk::get_driver_vendor() != vk::driver_vendor::MVK);

#ifdef __APPLE__
	// Tile-based GPUs read a bound target's neighbouring pixels stale in place, so sample a copy
	m_config.requires_copy_for_feedback_reads = (vk::get_driver_vendor() == vk::driver_vendor::MVK);

#endif
	// Passthrough DMA
	m_config.supports_passthrough_dma = m_device->get_external_memory_host_support();

	// Host sync
	m_config.supports_host_gpu_labels = !!g_cfg.video.host_label_synchronization;

	// ARMSX3: Turnip with VK_EXT_external_memory_host (ARMSX2 Turnip builds) maps guest memory for the
	// GPU directly, so the GPU writes semaphore labels into guest memory itself and the RSX thread does
	// not flush and wait for each one. Checked for this layout: guest memory is a memfd mapped more than
	// once, and GPU writes through one mapping are visible through the other before the fence signals.
	// ARMSX3_HOST_LABELS=0 turns this off (test builds).
	const bool turnip_host_import = vk::get_driver_vendor() == vk::driver_vendor::TURNIP && m_config.supports_passthrough_dma;
	if (turnip_host_import && !m_config.supports_host_gpu_labels)
	{
		const char* env = ::getenv("ARMSX3_HOST_LABELS");
		if (!env || env[0] != '0')
		{
			m_config.supports_host_gpu_labels = true;
			rsx_log.notice("Turnip imports host memory: host GPU labels on.");
		}
	}

	// ARMSX3: Turnip with a second queue in the graphics family (ARMSX2 Turnip builds give each queue
	// its own KGSL context). Texture uploads recorded on that queue no longer end the render pass that
	// is open on the graphics queue: the inline path ends it for every upload (prepare_for_transfer in
	// VKTexture.cpp), and in Arkham City that split ~339 draws into 83-90 passes per frame. The two
	// contexts share one ringbuffer and run one after the other, so the gain is fewer passes, not
	// overlap. Turned on by itself for this case (no setting): with any other Turnip pack the
	// graphics family has one queue and nothing below changes.
	const bool turnip_spare_gfx_queue = vk::get_driver_vendor() == vk::driver_vendor::TURNIP &&
		m_device->transfer_queue_is_spare_graphics_queue();

	// Async compute and related operations
	if (g_cfg.video.vk.asynchronous_texture_streaming || turnip_spare_gfx_queue)
	{
		// Optimistic, enable async compute
		m_config.supports_asynchronous_compute = true;

		if (m_device->get_graphics_queue() == m_device->get_transfer_queue())
		{
			rsx_log.error("Cannot run graphics and async transfer in the same queue. Async uploads are disabled. This is a limitation of your GPU");
			m_config.supports_asynchronous_compute = false;
		}
	}

	// Sanity checks
	switch (vk::get_driver_vendor())
	{
	case vk::driver_vendor::NVIDIA:
		if (m_config.supports_asynchronous_compute)
		{
			if (auto chip_family = vk::get_chip_family();
				chip_family == vk::chip_class::NV_kepler || chip_family == vk::chip_class::NV_maxwell)
			{
				rsx_log.warning("Older NVIDIA cards do not meet requirements for true asynchronous compute due to some driver fakery.");
			}

			rsx_log.notice("Forcing safe async compute for NVIDIA device to avoid crashing.");
			g_cfg.video.vk.asynchronous_scheduler.set(vk_gpu_scheduler_mode::safe);
		}
		break;
	case vk::driver_vendor::NVK:
		// TODO: Verify if this driver crashes or not
		rsx_log.warning("NVK behavior with passthrough DMA is unknown. Proceed with caution.");
		break;
#if !defined(_WIN32)
		// Anything running on AMDGPU kernel driver will not work due to the check for fd-backed memory allocations
	case vk::driver_vendor::RADV:
	case vk::driver_vendor::AMD:
#if !defined(__linux__)
		// Intel chipsets would fail on BSD in most cases and DRM_IOCTL_i915_GEM_USERPTR unimplemented
	case vk::driver_vendor::ANV:
#endif
		if (m_config.supports_passthrough_dma)
		{
			rsx_log.error("AMDGPU kernel driver on Linux and INTEL driver on some platforms cannot support passthrough DMA buffers.");
			m_config.supports_passthrough_dma = false;
		}
		break;
#endif
#ifdef __APPLE__
	case vk::driver_vendor::MVK:
		// MoltenVK 1.4.0 advertises host memory import but cannot create a buffer over host memory
		if (m_config.supports_passthrough_dma)
		{
			rsx_log.warning("MoltenVK cannot create buffers over imported host memory. Passthrough DMA is disabled.");
			m_config.supports_passthrough_dma = false;
		}
		break;
#endif
	case vk::driver_vendor::INTEL:
		// As expected host allocations won't work on INTEL despite the extension being present
		if (m_config.supports_passthrough_dma)
		{
			rsx_log.error("INTEL driver does not support passthrough DMA buffers");
			m_config.supports_passthrough_dma = false;
		}
		break;
	case vk::driver_vendor::ADRENO:
	case vk::driver_vendor::TURNIP:
	case vk::driver_vendor::ARM_MALI:
	case vk::driver_vendor::PANVK:
	case vk::driver_vendor::POWERVR:
	case vk::driver_vendor::XCLIPSE:
	case vk::driver_vendor::BROADCOM:
	case vk::driver_vendor::VERISILICON:
		// Mobile tilers, treated like MVK above.
		//
		// Async compute assumes a discrete queue that can run alongside graphics.
		// Tilers generally expose a "compute" family that is the same hardware
		// time-slicing the graphics queue, so async decode competes with rendering
		// instead of overlapping it -- and several mobile drivers fault outright
		// when a compute queue writes an image the graphics queue is sampling.
		//
		// Passthrough DMA relies on importing host memory, which no mobile driver
		// here supports.
		if (m_config.supports_asynchronous_compute && turnip_spare_gfx_queue)
		{
			// Kept on for the reason above (fewer render passes), not for overlap.
			// Safe mode only: Fast mode makes the graphics queue wait on a vk::event that the other
			// queue sets (CP_WAIT_REG_MEM on Turnip). Both KGSL contexts are in the same ringbuffer, so
			// a graphics submission spinning on that event blocks the submission that would set it:
			// a GPU hang. Safe mode orders the queues with semaphores, which KGSL resolves before it
			// starts a submission. Local only: the user's config is not rewritten.
			rsx_log.notice("Turnip has a second graphics queue: asynchronous texture uploads on, 'Safe' scheduler.");
		}
		else if (m_config.supports_asynchronous_compute)
		{
			rsx_log.notice("Disabling asynchronous compute on a mobile GPU: the compute queue is not independent hardware.");
			m_config.supports_asynchronous_compute = false;
		}
		if (m_config.supports_passthrough_dma && !turnip_host_import)
		{
			rsx_log.notice("Disabling passthrough DMA on a mobile GPU: host memory import is not supported.");
			m_config.supports_passthrough_dma = false;
		}
		break;
	default: break;
	}

	if (m_config.supports_asynchronous_compute)
	{
		// Read after the vendor checks above: the NVIDIA case rewrites the config value.
		const vk_gpu_scheduler_mode async_scheduler_mode = turnip_spare_gfx_queue
			? vk_gpu_scheduler_mode::safe
			: g_cfg.video.vk.asynchronous_scheduler.get();

		m_async_compute_memory_barrier =
		{
			.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2_KHR,
			.pNext = nullptr,
			.srcStageMask = VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR | VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
			.srcAccessMask = VK_ACCESS_2_MEMORY_WRITE_BIT_KHR,
			.dstStageMask = VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT_KHR,
			.dstAccessMask = VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR
		};

		m_async_compute_dependency_info =
		{
			.sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO_KHR,
			.memoryBarrierCount = 1,
			.pMemoryBarriers = &m_async_compute_memory_barrier
		};

		// Run only if async compute can be used.
		if (auto scheduler = g_fxo->try_get<vk::AsyncTaskScheduler>())
		{
			// FIXME: This is really, really dumb.
			// FXO does not support reinit. Maybe don't use it to hold sensitive things.
			scheduler->reset(async_scheduler_mode, m_async_compute_dependency_info, true);
		}
		else
		{
			g_fxo->init<vk::AsyncTaskScheduler>(async_scheduler_mode, m_async_compute_dependency_info, true);
		}
	}

	if (m_config.supports_host_gpu_labels)
	{
		if (m_config.supports_passthrough_dma)
		{
			m_host_object_data = std::make_unique<vk::buffer>(*m_device,
				0x10000,
				memory_map.host_visible_coherent, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT,
				VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0,
				VMM_ALLOCATION_POOL_SYSTEM);

			m_host_dma_ctrl = std::make_unique<rsx::RSXDMAWriter>(m_host_object_data->map(0, 0x10000));
		}
		else
		{
			rsx_log.error("Your GPU/driver does not support extensions required to enable passthrough DMA emulation. Host GPU labels will be disabled.");
			m_config.supports_host_gpu_labels = false;
		}
	}

	if (!m_config.supports_host_gpu_labels &&
		!m_config.supports_asynchronous_compute)
	{
		// Disable passthrough DMA unless we enable a feature that requires it.
		// I'm avoiding an explicit checkbox for this until I figure out why host labels don't fix all problems with passthrough.
		m_config.supports_passthrough_dma = false;
	}
}

VKGSRender::~VKGSRender()
{
	if (m_device == VK_NULL_HANDLE)
	{
		//Initialization failed
		return;
	}

	//Wait for device to finish up with resources
	vkDeviceWaitIdle(*m_device);

	// ZeroFG leaves the window and releases its device first: its presenter is on this renderer's
	// surface and its handoff holds images of this device.
	VKZeroFG::DisconnectSurface();
	VKZeroFG::Shutdown();

	// Frame generation owns fences, a command pool, an allocator and images, all children of this
	// device. Released here, while it is still alive: without this they outlived it, and the next
	// boot in the same process reused the stale handles because the stack still looked valid.
	vk::frame_gen::release_device_resources();

	// The GPU timer's query pool too, for the same reason. on_exit() releases it, but only a renderer
	// whose thread ends normally gets there; this destructor runs either way. A pool left behind was
	// destroyed by the next renderer's gpu_timer::init() through this dead device, and the app
	// crashed booting a game after an RSX capture replay.
	vk::get_gpu_timer().destroy();

	// Globals. TODO: Refactor lifetime management
	if (auto async_scheduler = g_fxo->try_get<vk::AsyncTaskScheduler>())
	{
		async_scheduler->destroy();
	}

	// GC cleanup
	vk::get_resource_manager()->flush();

	// Host data
	if (m_host_object_data)
	{
		m_host_object_data->unmap();
		m_host_object_data.reset();
	}

	// Clear flush requests
	m_flush_requests.clear_pending_flag();

	// Shaders
	vk::destroy_pipe_compiler();        // Ensure no pending shaders being compiled
#if TARGET_OS_IPHONE
	s_glslang_prewarm.reset();
#endif
	spirv::finalize_compiler_context(); // Shut down the glslang compiler
	m_prog_buffer->clear();             // Delete shader objects
	vk::glsl::destroy_shared_descriptor_pools(); // ARMSX3: the draw programs' pools, after them
	vk::vspec::deactivate();            // The next boot decides again
	m_shader_interpreter.destroy();

	m_persistent_attribute_storage.reset();
	m_volatile_attribute_storage.reset();

	// Upscaler (references some global resources)
	m_upscaler.reset();

	// Heaps
	vk::data_heap_manager::reset();

	// Fallback bindables
	null_buffer.reset();
	null_buffer_view.reset();

	if (m_current_frame == &m_aux_frame_context)
	{
		// Return resources back to the owner
		m_current_frame = &m_frame_context_storage[m_current_queue_index];
		m_current_frame->grab_resources(m_aux_frame_context);
	}

	// CPU frame contexts
	for (auto &ctx : m_frame_context_storage)
	{
		ctx.destroy(*m_device);
	}
	m_current_frame = nullptr;
	m_frame_context_storage.clear();

	m_overlay_recording_img.reset();
	if (m_zerofg_overlay_layer)
	{
		vk::remove_framebuffers_with_image(m_zerofg_overlay_layer.get());
		m_zerofg_overlay_layer.reset();
	}
#ifdef __APPLE__
	recording_readback_release(true);
#endif
	if (m_prerotation_frame)
	{
		vk::remove_framebuffers_with_image(m_prerotation_frame->value);
		m_prerotation_frame.reset();
	}
	if (m_vertical_stretch_rows)
	{
		vk::remove_framebuffers_with_image(m_vertical_stretch_rows->value);
		m_vertical_stretch_rows.reset();
	}
	remote_capture_release(true);
	m_stencil_mirror_sampler.reset();

	// Queries
	m_occlusion_query_manager.reset();
	m_cond_render_buffer.reset();
#ifdef __APPLE__
	m_mrt_alias_dummies.clear();
#endif

	// Command buffer
	m_primary_cb_list.destroy();
	m_secondary_cb_list.destroy();

	// Fence poll completion markers, if the setting was on
	if (m_cb_done_markers)
	{
		m_cb_done_markers->unmap();
		m_cb_done_markers.reset();
		m_cb_done_marker_map = nullptr;
	}

	m_command_buffer_pool.destroy();
	m_secondary_command_buffer_pool.destroy();

	// Frame generation's present semaphores and acquire fence.
	//
	// Created lazily in present_generated_frame (VKPresent.cpp) and never destroyed, so every
	// emulator restart within one process leaked one fence plus one semaphore per swapchain image.
	// Destroyed here rather than there because they are sized to the swapchain and outlive
	// individual flips; the device is still alive at this point in the destructor.
	for (VkSemaphore sem : m_framegen_present_sems)
	{
		vkDestroySemaphore(*m_device, sem, nullptr);
	}
	m_framegen_present_sems.clear();

	if (m_framegen_acquire_fence != VK_NULL_HANDLE)
	{
		vkDestroyFence(*m_device, m_framegen_acquire_fence, nullptr);
		m_framegen_acquire_fence = VK_NULL_HANDLE;
	}

	// Descriptors
	vk::descriptors::flush();

	// ZeroFG's offscreen images, before the memory check below counts them as leaked.
	m_swapchain->release_offscreen();

	// Global resources
	vk::destroy_global_resources();

	// Device handles/contexts
	m_swapchain->destroy();
	m_instance.destroy();

#if defined(HAVE_X11) && defined(HAVE_VULKAN)
	if (m_display_handle)
		XCloseDisplay(m_display_handle);
#endif
}

std::string VKGSRender::logical_id() const
{
	std::string gpu_name = m_device
		? m_device->gpu().get_name()
		: "NULL";

	return "Vulkan | " + gpu_name;
}

std::string VKGSRender::configured_logical_id() const
{
	if (rsx::resolve_render_backend_type(g_cfg.video.renderer) != video_renderer::vulkan)
	{
		return "";
	}

	// An empty adapter selects the default GPU, which is the one in use
	const std::string adapter = g_cfg.video.vk.adapter.to_string();
	return adapter.empty()
		? logical_id()
		: "Vulkan | " + adapter;
}

bool VKGSRender::on_access_violation(rsx::context* ctx, u32 address, bool is_writing)
{
	RSX_PROF_SCOPE(texcache_lookup);

	// Timed separately from the bucket above, because this runs on whichever GUEST thread touched
	// protected memory -- and RSX_PROF_SCOPE only accumulates for the RSX thread, so on a guest
	// thread it records nothing at all. That blind spot matters here: the upstream blit refactor
	// now locks every blit target with protection::no "regardless of WCB/RCB settings", and this
	// device went from 0.1 mprotect and 0.0 faults per frame to 15.0 and 5.0. Whether that costs
	// frame time is exactly the question the RSX-side numbers cannot answer.
	const u64 av_start = rsx::prof::enabled() ? utils::get_tsc() : 0;

	if (rsx::prof::enabled()) [[unlikely]]
	{
		rsx::prof::g_access_violations++;
	}

	struct av_timer
	{
		const u64 start;

		~av_timer() noexcept
		{
			if (start)
			{
				rsx::prof::g_access_violation_tsc.fetch_add(utils::get_tsc() - start, std::memory_order_relaxed);
			}
		}
	} av_timer_v{av_start};

	const auto resources = res(ctx);
	if (!resources)
	{
		return false;
	}

	vk::texture_cache::thrashed_set result;
#ifdef __APPLE__
	// A fault on memory another guest thread is already reading back waits for that readback and
	// then retries, instead of queueing a second flush that invalidates the range all over again.
	const auto flush_cache = &resources->texture_cache;
	const bool may_register = !g_fxo->get<rsx::dma_manager>().is_current_thread();
	const bool may_wait = may_register && !RSX(m_ctx)->is_current_thread();
	utils::address_range32 flush_range{};
	bool wait_for_flush = false;
	bool registered = false;
	{
		std::lock_guard lock(m_flushes_in_flight_mutex);

		const rsx::invalidation_cause cause = is_writing ? rsx::invalidation_cause::deferred_write : rsx::invalidation_cause::deferred_read;
		result = resources->texture_cache.invalidate_address(*m_secondary_cb_list.get(), address, cause);

		if (result.violation_handled && result.num_flushable > 0 && may_register)
		{
			for (const auto* section : result.sections_to_flush)
			{
				const auto range = section->get_section_range();
				flush_range = flush_range.valid() ? flush_range.get_min_max(range) : range;
			}

			wait_for_flush = may_wait && std::any_of(m_flushes_in_flight.cbegin(), m_flushes_in_flight.cend(),
				[&](const flush_in_flight& f) { return f.cache == flush_cache && f.range.overlaps(flush_range); });

			if (!wait_for_flush)
			{
				m_flushes_in_flight.push_back({ flush_cache, flush_range });
				registered = true;
			}
		}
	}
#else
	{
		const rsx::invalidation_cause cause = is_writing ? rsx::invalidation_cause::deferred_write : rsx::invalidation_cause::deferred_read;
		result = resources->texture_cache.invalidate_address(*m_secondary_cb_list.get(), address, cause);
	}
#endif

	if (result.invalidate_samplers)
	{
		std::lock_guard lock(m_sampler_mutex);
		m_samplers_dirty.store(true);
	}

	if (!result.violation_handled)
	{
		return false;
	}

#ifdef __APPLE__
	if (wait_for_flush)
	{
		vm::temporary_unlock();

		while (true)
		{
			const u32 done = m_flushes_in_flight_done.load();
			{
				reader_lock lock(m_flushes_in_flight_mutex);
				if (std::none_of(m_flushes_in_flight.cbegin(), m_flushes_in_flight.cend(),
					[&](const flush_in_flight& f) { return f.cache == flush_cache && f.range.overlaps(flush_range); }))
				{
					break;
				}
			}

			m_flushes_in_flight_done.wait(done);
		}

		return true;
	}

#endif
	if (result.num_flushable > 0)
	{
		if (g_fxo->get<rsx::dma_manager>().is_current_thread())
		{
			// The offloader thread cannot handle flush requests
			ensure(!(m_queue_status & flush_queue_state::deadlock));

			m_offloader_fault_ctx = ctx;
			m_offloader_fault_range = g_fxo->get<rsx::dma_manager>().get_fault_range(is_writing);
			m_offloader_fault_cause = (is_writing) ? rsx::invalidation_cause::write : rsx::invalidation_cause::read;

			g_fxo->get<rsx::dma_manager>().set_mem_fault_flag();
			m_queue_status |= flush_queue_state::deadlock;
			RSX(m_ctx)->raise_backend_interrupt();

			// Wait for deadlock to clear
			while (m_queue_status & flush_queue_state::deadlock)
			{
				utils::pause();
			}

			g_fxo->get<rsx::dma_manager>().clear_mem_fault_flag();
			return true;
		}

		bool has_queue_ref = false;
		std::function<void()> data_transfer_completed_callback{};

		if (!RSX(m_ctx)->is_current_thread()) [[likely]]
		{
			// Always submit primary cb to ensure state consistency (flush pending changes such as image transitions)
			vm::temporary_unlock();

			std::lock_guard lock(m_flush_queue_mutex);

			m_flush_requests.post(false);
			RSX(m_ctx)->raise_backend_interrupt();
			has_queue_ref = true;
		}
		else
		{
			if (vk::is_uninterruptible())
			{
				rsx_log.error("Fault in uninterruptible code!");
			}

			// Flush primary cb queue to sync pending changes (e.g image transitions!)
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[0]++; flush_command_queue();
		}

		if (has_queue_ref)
		{
			// Wait for the RSX thread to process request if it hasn't already
			m_flush_requests.producer_wait();

			data_transfer_completed_callback = [&]()
			{
				m_flush_requests.remove_one();
				has_queue_ref = false;
			};
		}

		resources->texture_cache.flush_all(*m_secondary_cb_list.next(), result, data_transfer_completed_callback);

#ifdef __APPLE__
		if (registered)
		{
			{
				std::lock_guard lock(m_flushes_in_flight_mutex);
				const auto found = std::find_if(m_flushes_in_flight.begin(), m_flushes_in_flight.end(),
					[&](const flush_in_flight& f) { return f.cache == flush_cache && f.range == flush_range; });
				ensure(found != m_flushes_in_flight.end());
				m_flushes_in_flight.erase(found);
			}

			m_flushes_in_flight_done++;
			m_flushes_in_flight_done.notify_all();
		}

#endif
		if (has_queue_ref)
		{
			// Release RSX thread if it's still locked
			m_flush_requests.remove_one();
		}
	}

	return true;
}

void VKGSRender::on_invalidate_memory_range(rsx::context* ctx, const utils::address_range32 &range, rsx::invalidation_cause cause)
{
	const auto resources = res(ctx);
	if (!resources)
	{
		return;
	}

	std::lock_guard lock(m_secondary_cb_guard);

	auto data = resources->texture_cache.invalidate_range(*m_secondary_cb_list.next(), range, cause);
	AUDIT(data.empty());

	if (cause == rsx::invalidation_cause::unmap && data.violation_handled)
	{
		resources->texture_cache.purge_unreleased_sections();
		{
			std::lock_guard lock(m_sampler_mutex);
			m_samplers_dirty.store(true);
		}
	}
}

void VKGSRender::on_unmap_memory_range(const utils::address_range32& range)
{
	std::lock_guard lock(m_secondary_cb_guard);
	vk::unmap_dma(range.start, range.length());
}

void VKGSRender::on_semaphore_acquire_wait()
{
	// The RSX is waiting on the guest, so this is as good a moment as the idle loop to put a frame
	// held for frame generation on screen (VKPresent.cpp, present_after_generated).
	if (m_present_after_generated)
	{
		present_after_generated(false);
	}

	if (m_flush_requests.pending() ||
		RSX(m_ctx)->display_ctrl().has_flip_request(rsx::thread::flip_request::emu_requested) ||
		(m_queue_status & flush_queue_state::deadlock))
	{
		RSX(m_ctx)->do_local_task(rsx::FIFO::state::lock_wait);
	}
#if defined(__APPLE__) || defined(__ANDROID__)
	else if (RSX(m_ctx)->eng_interrupt_mask & rsx::pipe_flush_interrupt)
	{
		// A ZCULL report fault asks for a pipe flush; a guest spinning on a semaphore it guards waits for that flush.
		static atomic_t<bool> s_logged = false;
		if (!s_logged.exchange(true))
		{
			rsx_log.notice("RSX: pipe flush serviced during semaphore wait");
		}

		RSX(m_ctx)->do_local_task(rsx::FIFO::state::lock_wait);
	}
#endif
}

#if defined(__APPLE__) && TARGET_OS_IPHONE
// Set while the frame-end quota check asks on_vram_exhausted for an eviction
static bool s_texture_quota_eviction = false;
#endif

bool VKGSRender::on_vram_exhausted(rsx::problem_severity severity)
{
	ensure(rsx::get_current_renderer()->is_current_thread());

	// Decline rather than abort when the renderer cannot be interrupted.
	//
	// Eviction here would touch resources the driver may still be reading, so it genuinely cannot
	// run in this state -- but that is a reason to say no, not to kill the thread. Callers already
	// expect a refusal: the OOM path in VKDraw treats false as "use placeholder textures, can
	// cause graphics glitches but shouldn't crash otherwise".
	//
	// Asserting instead cost God of War 3 the RSX thread outright. Skipping the intro screens
	// pushes a burst of surface and texture allocation through a point where the renderer is
	// uninterruptible, and the assertion fired there: audio kept playing, no frame ever arrived,
	// and it presented as a hang rather than a crash.
	// The allocator's final attempt is exempt: the alternative to syncing here is not a glitch,
	// it is the RSX thread ending, which is the freeze-with-audio users report.
	if (vk::is_uninterruptible() && !vk::is_last_ditch_eviction())
	{
		// Do the half of the work that does not need a hard sync, instead of refusing outright.
		//
		// Only the fatal branch below needs the queue idle -- that is what the flush there is for,
		// and it is why this used to assert here. Everything else is reachable: the texture cache
		// purges its unreleased pool, and at severe it also drops unlocked sections. RPCS3 already
		// runs exactly that with no flush whenever pressure is non-fatal, so doing it here is the
		// existing contract rather than a new risk.
		//
		// Refusing outright is not free. The allocator's own recovery path is
		// "if OUT_OF_DEVICE_MEMORY and vmm_handle_memory_pressure(...) then retry the allocation",
		// so returning false skips the retry and the allocation dies. God of War 3 reached that
		// with 0 reclaim attempts and 0 recoveries logged: it never got the chance to free
		// anything. Clamped below fatal so the flush-dependent path stays unreachable.
		const auto safe_severity = std::min(severity, rsx::problem_severity::severe);
		const auto resources = res();
		const bool relieved = resources && resources->texture_cache.handle_memory_pressure(safe_severity);

		rsx_log.warning("Video memory pressure while uninterruptible: %s without a hard sync.",
			relieved ? "released some resources" : "found nothing to release");

		return relieved;
	}

	const auto resources = res();
	bool texture_cache_relieved = false;
#ifdef __APPLE__
#if TARGET_OS_IPHONE
	// iOS is often killed before fatal, so evict at severe too, at most every 5 s as it needs the hard sync
	static std::chrono::steady_clock::time_point s_last_severe_eviction{};
	bool severe_eviction = s_texture_quota_eviction;

	if (const auto now = std::chrono::steady_clock::now();
		severity == rsx::problem_severity::severe && resources && now - s_last_severe_eviction >= std::chrono::seconds(5))
	{
		s_last_severe_eviction = now;
		severe_eviction = resources->texture_cache.is_overallocated();
	}
#else
	constexpr bool severe_eviction = false;
#endif

	if (severity >= rsx::problem_severity::fatal || severe_eviction)
#else
	if (severity >= rsx::problem_severity::fatal)
#endif
	{
		// Hard sync before trying to evict anything. This guarantees no UAF crashes in the driver.
		// As a bonus, we also get a free gc pass
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[1]++; flush_command_queue(true, true);
		g_fxo->get<vk::driver_manager_thread>().drain();

#ifdef __APPLE__
		if (resources && (severe_eviction || resources->texture_cache.is_overallocated()))
#else
		if (resources && resources->texture_cache.is_overallocated())
#endif
		{
			// Evict some unused textures. Do not evict any active references
			std::set<u32> exclusion_list;
			auto scan_array = [&](const auto& texture_array)
			{
				for (auto i = 0ull; i < texture_array.size(); ++i)
				{
					const auto& tex = texture_array[i];
#if defined(__APPLE__) || defined(__ANDROID__)
					// A disabled slot keeps a stale offset, and the throwing get_address would end the RSX thread
					if (!tex.enabled())
					{
						continue;
					}

					if (const auto addr = rsx::get_address(m_ctx, tex.offset(), tex.location(), 1))
					{
						exclusion_list.insert(addr);
					}
#else
					const auto addr = rsx::get_address(m_ctx, tex.offset(), tex.location());
					exclusion_list.insert(addr);
#endif
				}
			};

			scan_array(REGS(m_ctx)->fragment_textures);
			scan_array(REGS(m_ctx)->vertex_textures);

			// Hold the secondary lock guard to prevent threads from trying to touch access violation handler stuff
			std::lock_guard lock(m_secondary_cb_guard);

			rsx_log.warning("Texture cache is overallocated. Will evict unnecessary textures.");
			texture_cache_relieved = resources->texture_cache.evict_unused(exclusion_list);
		}
	}

	if (resources)
	{
		texture_cache_relieved |= resources->texture_cache.handle_memory_pressure(severity);
	}
	if (severity == rsx::problem_severity::low)
	{
		// Low severity only handles invalidating unused textures
		return texture_cache_relieved;
	}

	bool surface_cache_relieved = false;
	const auto mem_info = m_device->get_memory_mapping();

	// Check if we need to spill
	if (severity >= rsx::problem_severity::fatal &&                // Only spill for fatal errors
		mem_info.device_local != mem_info.host_visible_coherent && // Do not spill if it is an IGP, there is nowhere to spill to
		resources && resources->surface_cache.is_overallocated())  // Surface cache must be over-allocated by the design quota
	{
		// Queue a VRAM spill operation.
		resources->surface_cache.spill_unused_memory();
	}

	// Moderate severity and higher also starts removing stale render target objects
	if (resources && resources->surface_cache.handle_memory_pressure(*m_current_command_buffer, severity))
	{
		surface_cache_relieved = true;
		resources->surface_cache.trim(*m_current_command_buffer, severity);
	}

#if defined(__APPLE__) || defined(__ANDROID__)
	// A surface-cache relief can destroy views bound descriptors use, so mark every such slot dirty at any severity
	if (surface_cache_relieved)
	{
		bool invalidate_samplers = false;
		auto mark_framebuffer_slots = [&](const auto& sampler_states, rsx::flags32_t& dirty_bits)
		{
			for (usz i = 0; i < sampler_states.size(); ++i)
			{
				if (sampler_states[i] &&
					sampler_states[i]->upload_context == rsx::texture_upload_context::framebuffer_storage)
				{
					dirty_bits |= (1u << i);
					invalidate_samplers = true;
				}
			}
		};

		mark_framebuffer_slots(m_fs_sampler_descriptors, m_ctx->textures.fragment_textures_dirty);
		mark_framebuffer_slots(m_vs_sampler_descriptors, m_ctx->textures.vertex_textures_dirty);

		if (invalidate_samplers)
		{
			m_samplers_dirty.store(true);
		}
	}

	const bool any_cache_relieved = (texture_cache_relieved || surface_cache_relieved);
	if (severity < rsx::problem_severity::fatal)
	{
		return any_cache_relieved;
	}
#else
	const bool any_cache_relieved = (texture_cache_relieved || surface_cache_relieved);
	if (severity < rsx::problem_severity::fatal)
	{
		return any_cache_relieved;
	}

	if (surface_cache_relieved && !m_samplers_dirty)
	{
		// If surface cache was modified destructively, then we must reload samplers touching the surface cache.
		bool invalidate_samplers = false;
		auto scan_array = [&](const auto& texture_array, const auto& sampler_states)
		{
			if (invalidate_samplers)
			{
				return;
			}

			for (auto i = 0ull; i < texture_array.size(); ++i)
			{
				if (texture_array[i].enabled() &&
					sampler_states[i] &&
					sampler_states[i]->upload_context == rsx::texture_upload_context::framebuffer_storage)
				{
					invalidate_samplers = true;
					break;
				}
			}
		};

		scan_array(REGS(m_ctx)->fragment_textures, m_fs_sampler_descriptors);
		scan_array(REGS(m_ctx)->vertex_textures, m_vs_sampler_descriptors);

		if (invalidate_samplers)
		{
			m_samplers_dirty.store(true);
		}
	}
#endif

	// Imminent crash, full GPU sync is the least of our problems
	if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[2]++; flush_command_queue(true, true);

	return any_cache_relieved;
}

#ifdef __APPLE__
void VKGSRender::enforce_texture_cache_quota()
{
#if TARGET_OS_IPHONE
	// Once a second, as is_overallocated logs each time it trips
	static std::chrono::steady_clock::time_point s_last_check{};
	static bool s_released_without_sync = false;

	const auto resources = res();
	const auto now = std::chrono::steady_clock::now();
	if (!resources || now - s_last_check < std::chrono::seconds(1))
	{
		return;
	}

	s_last_check = now;
	if (!resources->texture_cache.is_overallocated())
	{
		s_released_without_sync = false;
		return;
	}

	if (!s_released_without_sync)
	{
		// Released sections and temporary copies go first, as dropping them needs no hard sync
		s_released_without_sync = true;
		resources->texture_cache.handle_memory_pressure(rsx::problem_severity::moderate);
		return;
	}

	// Still over a second later, so evict unused textures; low severity leaves the surface cache alone
	s_released_without_sync = false;
	s_texture_quota_eviction = true;
	on_vram_exhausted(rsx::problem_severity::low);
	s_texture_quota_eviction = false;
#endif
}
#endif

void VKGSRender::on_descriptor_pool_fragmentation(bool is_fatal)
{
	if (!is_fatal)
	{
		// It is very likely that the release is simply in progress (enqueued)
		m_primary_cb_list.wait_all();
		return;
	}

	// Just flush everything. Unless the hardware is very deficient, this should happen very rarely.
	if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[3]++; flush_command_queue(true, true);
}

void VKGSRender::notify_tile_unbound(u32 tile)
{
	//TODO: Handle texture writeback
	if (false)
	{
		u32 addr = rsx::get_address(m_ctx, RSX(m_ctx)->tiles[tile].offset, RSX(m_ctx)->tiles[tile].location);
		RSX(m_ctx)->on_notify_pre_memory_unmapped(addr, RSX(m_ctx)->tiles[tile].size, *std::make_unique<std::vector<std::pair<u64, u64>>>());
		res()->surface_cache.invalidate_surface_address(addr, false);
	}

	{
		std::lock_guard lock(m_sampler_mutex);
		m_samplers_dirty.store(true);
	}
}

void VKGSRender::check_present_status()
{
	while (!m_queued_frames.empty())
	{
		auto ctx = m_queued_frames.front();
		if (!ctx->swap_command_buffer->poke())
		{
			return;
		}

		frame_context_cleanup(ctx);
	}
}

void VKGSRender::set_viewport()
{
	const auto& viewport = m_ctx->draw_state.viewport;
	const auto [clip_width, clip_height] = rsx::apply_resolution_scale<true>(
		RSX(m_ctx)->resolution_scaling_config,
		viewport.clip_width, viewport.clip_height);

	const auto zclip_near = viewport.z_clip_min;
	const auto zclip_far = viewport.z_clip_max;

	//NOTE: The scale_offset matrix already has viewport matrix factored in
	m_viewport.x = 0;
	m_viewport.y = 0;
	m_viewport.width = clip_width;
	m_viewport.height = clip_height;

	if (m_device->get_unrestricted_depth_range_support())
	{
		m_viewport.minDepth = zclip_near;
		m_viewport.maxDepth = zclip_far;
	}
	else
	{
		m_viewport.minDepth = 0.f;
		m_viewport.maxDepth = 1.f;
	}

	m_current_command_buffer->flags |= vk::command_buffer::cb_reload_dynamic_state;
}

void VKGSRender::set_scissor()
{
	if (!m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::scissor))
	{
		return;
	}

	const auto& region = m_ctx->draw_state.scissor;

	areau scissor;
	std::tie(scissor.x1, scissor.y1) = rsx::apply_resolution_scale<false>(RSX(m_ctx)->resolution_scaling_config, region.x1, region.y1, m_ctx->fb.layout.width, m_ctx->fb.layout.height);
	std::tie(scissor.x2, scissor.y2) = rsx::apply_resolution_scale<true>(RSX(m_ctx)->resolution_scaling_config, region.x2, region.y2, m_ctx->fb.layout.width, m_ctx->fb.layout.height);

	m_scissor.extent.height = scissor.height();
	m_scissor.extent.width = scissor.width();
	m_scissor.offset.x = scissor.x1;
	m_scissor.offset.y = scissor.y1;

	m_current_command_buffer->flags |= vk::command_buffer::cb_reload_dynamic_state;
}

void VKGSRender::bind_viewport()
{
	if (m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::viewport) &&
		m_device->get_unrestricted_depth_range_support())
	{
		m_viewport.minDepth = m_ctx->draw_state.viewport.z_clip_min;
		m_viewport.maxDepth = m_ctx->draw_state.viewport.z_clip_max;
	}

	vkCmdSetViewport(*m_current_command_buffer, 0, 1, &m_viewport);
	vkCmdSetScissor(*m_current_command_buffer, 0, 1, &m_scissor);
}

void VKGSRender::on_init()
{
	// Disable automatic backend reset if we crash during initialization.
	vk::disable_device_loss_protection();

	if (m_device == VK_NULL_HANDLE)
	{
		fmt::throw_exception("No Vulkan device was created");
	}

	vk::get_gpu_timer().init(*m_device);

	create_frame_context();

	if (Emu.GetBootMode() == boot_mode::application)
	{
		preload_shaders();
	}

	// Now we properly initialize the pipe compiler as per the user's configuration
	if (!g_cfg.video.shader_compiler_threads_count)
	{
		vk::resize_pipe_compiler(g_cfg.video.shader_compiler_threads_count);
	}

	// If we survived init - loading shaders, etc, then we can re-enable protection.
	vk::arm_device_loss_protection();
}

void VKGSRender::preload_shaders()
{
	if (g_cfg.video.shadermode == shader_mode::async_with_interpreter ||
		g_cfg.video.shadermode == shader_mode::interpreter_only)
	{
		std::unique_ptr<rsx::shader_loading_dialog> dlg = RSX(m_ctx)->overlay_manager()
			? std::make_unique<rsx::shader_loading_dialog_native>(RSX(m_ctx))
			: std::make_unique<rsx::shader_loading_dialog>();
		m_shader_interpreter.preload(dlg.get());
		dlg->close();
	}

	if (g_cfg.video.shadermode != shader_mode::interpreter_only)
	{
		if (!RSX(m_ctx)->overlay_manager())
		{
			m_frame->hide();
			m_shaders_cache->load(nullptr);
			m_frame->show();
		}
		else
		{
			rsx::shader_loading_dialog_native dlg(RSX(m_ctx));

			// TODO: Handle window resize messages during loading on GPUs without OUT_OF_DATE_KHR support
			m_shaders_cache->load(&dlg);
		}
	}
}

std::unique_ptr<rsx::context_resources> VKGSRender::create_context_resources(rsx::context* ctx)
{
	auto resources = std::make_unique<vk::context_resources>();

	if (g_cfg.video.disable_vertex_cache)
		resources->vertex_cache = std::make_unique<vk::null_vertex_cache>();
	else
		resources->vertex_cache = std::make_unique<vk::weak_vertex_cache>();

	resources->surface_cache.set_context(ctx);
	resources->texture_cache.set_context(ctx);
	resources->texture_cache.initialize(*m_device, m_device->get_graphics_queue(), m_texture_upload_buffer_ring_info);

	return resources;
}

rsx::device_status VKGSRender::check_device_status() const
{
	return (m_device && m_device->is_lost())
		? rsx::device_status::lost
		: rsx::device_status::ok;
}

void VKGSRender::on_bind_context(rsx::context* ctx)
{
	m_vertex_layout.set_context(ctx);
	m_shader_interpreter.set_context(ctx);

	// The scaling can have changed while this context was not bound
	if (const auto resources = res(ctx);
		resources && resources->surface_cache.scaling_config() != RSX(ctx)->resolution_scaling_config)
	{
		resources->surface_cache.sync_scaling_config(*m_current_command_buffer, RSX(ctx)->resolution_scaling_config);
	}
}

void VKGSRender::on_release_context_resources(rsx::context* ctx)
{
	if (!m_device->is_lost() &&
		!(RSX(ctx)->state & cpu_flag::exit))
	{
		// FIXME: This is very slow. It needs to be done on a background worker.
		flush_command_queue(true);
	}

	vkDeviceWaitIdle(*m_device);

	const auto resources = res(ctx);
	resources->texture_cache.destroy(); // NOTE: Always destroy this first because surface cache owns some of the resources.
	resources->surface_cache.destroy();

	// Parial flush to destroy only unused resources.
	vk::get_resource_manager()->flush_disposables();
}

void VKGSRender::on_unbind_context(rsx::context* ctx)
{
	if (const auto resources = res(ctx))
	{
		resources->vertex_cache->purge();
	}

	// The render pass and the framebuffer use this context's surfaces
	if (vk::is_renderpass_open(*m_current_command_buffer))
	{
		close_render_pass();
	}

	if (m_draw_fbo)
	{
		m_draw_fbo->release();
		m_draw_fbo = nullptr;
	}
}

void VKGSRender::on_shutdown()
{
	vk::get_gpu_timer().destroy();
	// Flush DMA queue
	while (!g_fxo->get<rsx::dma_manager>().sync())
	{
		RSX(m_ctx)->do_local_task(rsx::FIFO::state::lock_wait);
	}

	destroy_frame_context();
	vk::destroy_pipe_compiler(); // Ensure no pending shaders being compiled
}

void VKGSRender::clear()
{
	// Frameskip, a disabled stencil write mask and invalid flags have been handled by the core
	const auto& info = m_ctx->draw_state.clear;
	const auto mask = info.mask;

	set_scissor();

	constexpr u32 stencil_clear = 0;
	u32 depth_stencil_mask = 0;

	std::vector<VkClearAttachment> clear_descriptors;
	VkClearValue depth_stencil_clear_values = {}, color_clear_values = {};

	u16 scissor_x = static_cast<u16>(m_scissor.offset.x);
	u16 scissor_w = static_cast<u16>(m_scissor.extent.width);
	u16 scissor_y = static_cast<u16>(m_scissor.offset.y);
	u16 scissor_h = static_cast<u16>(m_scissor.extent.height);

	const u16 fb_width = m_draw_fbo->width();
	const u16 fb_height = m_draw_fbo->height();

	//clip region
	std::tie(scissor_x, scissor_y, scissor_w, scissor_h) = rsx::clip_region<u16>(fb_width, fb_height, scissor_x, scissor_y, scissor_w, scissor_h, true);
	VkClearRect region = { { { scissor_x, scissor_y }, { scissor_w, scissor_h } }, 0, 1 };

	const bool full_frame = (scissor_w == fb_width && scissor_h == fb_height);
	bool update_color = false, update_z = false;
	const auto surface_depth_format = info.depth_format;

	if (auto ds = std::get<1>(res()->surface_cache.m_bound_depth_stencil); ds && (mask & RSX_GCM_CLEAR_DEPTH_STENCIL_MASK))
	{
		if (mask & RSX_GCM_CLEAR_DEPTH_BIT)
		{
			f32 depth_clear = info.depth_value;
			if (vk::emulate_extended_depth_range() && rsx::is_float_depth_format(surface_depth_format)) [[ unlikely ]]
			{
				depth_clear = rsx::encode_emulated_depth(depth_clear);
			}

			depth_stencil_clear_values.depthStencil.depth = depth_clear;
			depth_stencil_clear_values.depthStencil.stencil = stencil_clear;

			depth_stencil_mask |= VK_IMAGE_ASPECT_DEPTH_BIT;
		}

		if (is_depth_stencil_format(surface_depth_format))
		{
			if (mask & RSX_GCM_CLEAR_STENCIL_BIT)
			{
				const u8 clear_stencil = info.stencil_value;
				depth_stencil_clear_values.depthStencil.stencil = clear_stencil;

				depth_stencil_mask |= VK_IMAGE_ASPECT_STENCIL_BIT;

				if (ds->samples() > 1)
				{
					if (full_frame) ds->stencil_init_flags &= 0xFF;
					ds->stencil_init_flags |= clear_stencil;
				}
			}
		}

		if ((depth_stencil_mask && depth_stencil_mask != ds->aspect()) || !full_frame)
		{
			// At least one aspect is not being cleared or the clear does not cover the full frame
			// Steps to initialize memory are required

			if (ds->state_flags & rsx::surface_state_flags::erase_bkgnd &&  // Needs initialization
				ds->old_contents.empty() && !g_cfg.video.read_depth_buffer) // No way to load data from memory, so no initialization given
			{
				// Only one aspect was cleared. Make sure to memory initialize the other before removing dirty flag
				const auto ds_mask = (mask & RSX_GCM_CLEAR_DEPTH_STENCIL_MASK);
				if (ds_mask == RSX_GCM_CLEAR_DEPTH_BIT && (ds->aspect() & VK_IMAGE_ASPECT_STENCIL_BIT))
				{
					// Depth was cleared, initialize stencil
					depth_stencil_clear_values.depthStencil.stencil = 0xFF;
					depth_stencil_mask |= VK_IMAGE_ASPECT_STENCIL_BIT;
				}
				else if (ds_mask == RSX_GCM_CLEAR_STENCIL_BIT)
				{
					// Stencil was cleared, initialize depth
					depth_stencil_clear_values.depthStencil.depth = 1.f;
					depth_stencil_mask |= VK_IMAGE_ASPECT_DEPTH_BIT;
				}
			}
			else
			{
				// Barrier required before any writes
				ds->write_barrier(*m_current_command_buffer);
			}
		}
	}

	// The color mask and value are already remapped to the surface format, and the mask is zero if the format cannot be cleared
	if (const auto colormask = info.color_mask; colormask && !m_draw_buffers.empty())
	{
		// A fast clear needs the mask to cover every channel of the format
		const bool use_fast_clear = info.color_mask_full;

		// A clear inside the open pass writes like a draw: reads of these targets made earlier in the
		// pass with their barrier left out must be ordered first (render_target::post_texture_barrier)
		vk::g_draw_write_channels = 0xF;
		for (const auto& index : res()->surface_cache.m_bound_render_target_ids)
		{
			auto* surface = res()->surface_cache.m_bound_render_targets[index].second;
			if (surface->selfread_reads_unordered_with_this_write(*m_current_command_buffer))
			{
				surface->post_texture_barrier(*m_current_command_buffer);
			}
		}

		if (!use_fast_clear || !full_frame)
		{
			// If we're not clobber all the memory, a barrier is required
			for (const auto& index : res()->surface_cache.m_bound_render_target_ids)
			{
				res()->surface_cache.m_bound_render_targets[index].second->write_barrier(*m_current_command_buffer);
			}
		}

		color_clear_values.color.float32[0] = static_cast<float>(info.color_r) / 255;
		color_clear_values.color.float32[1] = static_cast<float>(info.color_g) / 255;
		color_clear_values.color.float32[2] = static_cast<float>(info.color_b) / 255;
		color_clear_values.color.float32[3] = static_cast<float>(info.color_a) / 255;

		if (use_fast_clear)
		{
			for (u32 index = 0; index < m_draw_buffers.size(); ++index)
			{
				clear_descriptors.push_back({ VK_IMAGE_ASPECT_COLOR_BIT, index, color_clear_values });
			}
		}
		else
		{
			color4f clear_color =
			{
				color_clear_values.color.float32[0],
				color_clear_values.color.float32[1],
				color_clear_values.color.float32[2],
				color_clear_values.color.float32[3]
			};

			auto attachment_clear_pass = vk::get_overlay_pass<vk::attachment_clear_pass>();
			attachment_clear_pass->run(*m_current_command_buffer, m_draw_fbo, region.rect, colormask, clear_color, get_render_pass());
		}

		update_color = true;
	}

	if (depth_stencil_mask)
	{
		if ((depth_stencil_mask & VK_IMAGE_ASPECT_STENCIL_BIT) &&
			info.stencil_write_mask != 0xff)
		{
			// Partial stencil clear. Disables fast stencil clear
			auto ds = std::get<1>(res()->surface_cache.m_bound_depth_stencil);
			auto key = vk::get_renderpass_key({ ds });
			auto renderpass = vk::get_renderpass(*m_device, key);

			vk::get_overlay_pass<vk::stencil_clear_pass>()->run(
				*m_current_command_buffer, ds, region.rect,
				depth_stencil_clear_values.depthStencil.stencil,
				info.stencil_write_mask, renderpass);

			depth_stencil_mask &= ~VK_IMAGE_ASPECT_STENCIL_BIT;
		}

		if (depth_stencil_mask)
		{
			clear_descriptors.push_back({ static_cast<VkImageAspectFlags>(depth_stencil_mask), 0, depth_stencil_clear_values });
		}

		update_z = true;
	}

	if (update_color || update_z)
	{
		res()->surface_cache.on_write({ update_color, update_color, update_color, update_color }, update_z);
	}

	if (update_color)
	{
		// A clear inside an open pass writes the targets like a draw (render_target::texture_barrier)
		for (auto& rtt : res()->surface_cache.m_bound_render_targets)
		{
			if (auto surface = std::get<1>(rtt))
			{
				surface->selfread_written = 0xF;
			}
		}
	}

	if (!clear_descriptors.empty() && !clear_on_load(clear_descriptors, full_frame))
	{
		begin_render_pass(update_z);
		vkCmdClearAttachments(*m_current_command_buffer, ::size32(clear_descriptors), clear_descriptors.data(), 1, &region);
	}
}

// Starts the pass with LOAD_OP_CLEAR instead of loading what was there and clearing over it.
//
// On a tiled GPU the load is the expensive half: the whole attachment is read into tile memory at
// the start of the pass, only to be overwritten. On Turnip it also costs LRZ, Adreno's early depth
// rejection. A depth clear by vkCmdClearAttachments turns LRZ off for that depth buffer until the
// buffer is next cleared on load (tu_lrz.cc: "LRZ is DISABLED until depth attachment is cleared
// when: ... Clearing depth with vkCmdClearAttachments"), and this backend had no other way to
// clear depth, so LRZ never got to run.
//
// Only for whole attachments, at the start of a pass. The clear has to cover the framebuffer,
// which is the render area every pass here begins with, and the pass must not be open yet: once
// it is, its loads are behind it and the clear is done in place as before. That also covers a
// colour clear under a write mask, which draws through attachment_clear_pass and so opens the
// pass first. A partial stencil clear ends in its own pass, so the depth clear after it still
// starts this one. ARMSX3_CLEAR_ON_LOAD=0 turns it off.
bool VKGSRender::clear_on_load(const std::vector<VkClearAttachment>& clears, bool full_frame)
{
	static const bool enabled = []
	{
		const char* value = std::getenv("ARMSX3_CLEAR_ON_LOAD");
		return !(value && value[0] == '0');
	}();

	bool done = false;
	bool depth = false;

	if (enabled && full_frame && !vk::renderpass_has_no_attachments(m_current_renderpass_key))
	{
		// Colour attachment i is m_draw_buffers[i] and the depth/stencil surface comes last
		// (prepare_rtts), which is also how the clear descriptors number them.
		const u32 color_count = ::size32(m_draw_buffers);
		const bool has_ds = m_fbo_images.size() > color_count;
		const u32 attachment_count = color_count + (has_ds ? 1u : 0u);

		std::array<VkClearValue, rsx::limits::color_buffers_count + 1> values{};
		u32 color_mask = 0;
		VkImageAspectFlags ds_aspects = 0;
		bool usable = color_count <= rsx::limits::color_buffers_count && m_fbo_images.size() == attachment_count;

		for (auto clear = clears.begin(); usable && clear != clears.end(); ++clear)
		{
			if (clear->aspectMask & VK_IMAGE_ASPECT_COLOR_BIT)
			{
				if ((usable = clear->colorAttachment < color_count))
				{
					color_mask |= 1u << clear->colorAttachment;
					values[clear->colorAttachment] = clear->clearValue;
				}
			}
			else if ((usable = has_ds))
			{
				ds_aspects |= clear->aspectMask;
				values[color_count] = clear->clearValue;
			}
		}

		if (usable)
		{
			done = vk::begin_renderpass_cleared(*m_device, *m_current_command_buffer, m_current_renderpass_key, get_render_pass(),
				m_draw_fbo->value, { positionu{0u, 0u}, sizeu{m_draw_fbo->width(), m_draw_fbo->height()} },
				color_mask, ds_aspects, attachment_count, values.data());
			depth = done && (ds_aspects & VK_IMAGE_ASPECT_DEPTH_BIT);
		}
	}

	auto& stats = m_clear_stats;
	(done ? stats.on_load : full_frame ? stats.in_place : stats.partial)++;
	stats.depth_on_load += depth ? 1 : 0;

	if ((++stats.calls & 63) == 0)
	{
		const u64 now = get_system_time();

		if (!stats.window_start)
		{
			stats.window_start = now;
		}
		else if (now - stats.window_start >= 30'000'000)
		{
			rsx_log.notice("Clears in the last %.0f s: %u cleared on load (%u of them depth), %u in place, %u on part of the frame. Clear on load %s.",
				(now - stats.window_start) / 1e6, stats.on_load, stats.depth_on_load, stats.in_place, stats.partial, enabled ? "on" : "off");

			stats = {};
			stats.window_start = now;
		}
	}

	return done;
}

void VKGSRender::retire_completed_work()
{
	// Hard sync: the point is that frames actually RETIRE. check_present_status() inside
	// flush_command_queue is what returns each retired frame's ring memory, and a heap that has
	// run out has no other way to ask for it.
	flush_command_queue(true);
}

void VKGSRender::flush_command_queue(bool hard_sync, bool do_not_switch)
{
	if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[4]++; close_and_submit_command_buffer();

	if (hard_sync)
	{
		// wait for the latest instruction to execute
		m_current_command_buffer->reset();

		// Clear all command buffer statuses
		m_primary_cb_list.poke_all();

		// Drain present queue
		while (!m_queued_frames.empty())
		{
			check_present_status();
		}

		m_flush_requests.clear_pending_flag();
	}

	if (!do_not_switch)
	{
		// Grab next cb in line and make it usable
		// NOTE: Even in the case of a hard sync, this is required to free any waiters on the CB (ZCULL)
		m_current_command_buffer = m_primary_cb_list.next();
		m_current_command_buffer->reset();
	}
	else
	{
		// Special hard-sync where we must preserve the CB. This can happen when an emergency event handler is invoked and needs to flush to hw.
		ensure(hard_sync);
	}

	// Retire completed frames here.
	//
	// This was removed because the drain poked the oldest queued frame's fence, and on Adreno
	// vkGetFenceStatus blocks until signalled rather than answering, which cost 14.6ms a frame.
	// poke() no longer asks that way -- it uses vkWaitForFences with a zero timeout, which is
	// specified to return VK_TIMEOUT without waiting -- so the reason for removing this is gone
	// while the speedup stays.
	//
	// Leaving it out was not free. frame_context_cleanup is what returns a frame's ring memory,
	// so with nothing retiring frames here the data heaps never reclaimed: Ratchet & Clank drove
	// its index buffer from 16M to 256M in 290ms on requests of 2K to 5K, and the attrib buffer
	// died growing to 192M. Kilobyte allocations cannot need a quarter gigabyte -- the ring was
	// simply never wrapping.
	check_present_status();

	if (m_occlusion_query_active)
	{
		m_current_command_buffer->flags |= vk::command_buffer::cb_load_occluson_task;
	}

	m_current_command_buffer->begin();
	vk::get_gpu_timer().begin(*m_current_command_buffer, vk::gpu_timer::region::frame);
}

std::pair<volatile vk::host_data_t*, VkBuffer> VKGSRender::map_host_object_data() const
{
	return { m_host_dma_ctrl->host_ctx(), m_host_object_data->value };
}

bool VKGSRender::release_GCM_label(u32 type, u32 address, u32 args)
{
	if (!m_config.supports_host_gpu_labels)
	{
		return false;
	}

	auto host_ctx = ensure(m_host_dma_ctrl->host_ctx());

	if (type == NV4097_TEXTURE_READ_SEMAPHORE_RELEASE && host_ctx->texture_loads_completed())
	{
		// All texture loads already seen by the host GPU
		// Wait for all previously submitted labels to be flushed
		m_host_dma_ctrl->drain_label_queue();
		return false;
	}

	const auto mapping = vk::map_dma(address, 4);
	const auto write_data = std::bit_cast<u32, be_t<u32>>(args);

	if (!dynamic_cast<vk::memory_block_host*>(mapping.second->memory.get()))
	{
		// NVIDIA GPUs can disappoint when DMA blocks straddle VirtualAlloc boundaries.
		// Take the L and try the fallback.
		rsx_log.warning("Host label update at 0x%x was not possible.", address);
		m_host_dma_ctrl->drain_label_queue();
		return false;
	}

	const auto release_event_id = host_ctx->on_label_acquire();

	vk::insert_global_memory_barrier(*m_current_command_buffer);

	if (host_ctx->has_unflushed_texture_loads())
	{
		vkCmdUpdateBuffer(*m_current_command_buffer, mapping.second->value, mapping.first, 4, &write_data);
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[5]++; flush_command_queue();
	}
	else
	{
		auto cmd = m_secondary_cb_list.next();
		cmd->begin();
		vkCmdUpdateBuffer(*cmd, mapping.second->value, mapping.first, 4, &write_data);
		vkCmdUpdateBuffer(*cmd, m_host_object_data->value, ::offset32(&vk::host_data_t::commands_complete_event), 8, &release_event_id);
		cmd->end();

		vk::queue_submit_t submit_info = { m_device->get_graphics_queue(), nullptr };
		cmd->submit(submit_info);

		host_ctx->on_label_release();
	}

	return true;
}

void VKGSRender::on_guest_texture_read(const vk::command_buffer& cmd)
{
	if (!m_config.supports_host_gpu_labels)
	{
		return;
	}

	// Queue a sync update on the CB doing the load
	auto host_ctx = ensure(m_host_dma_ctrl->host_ctx());
	const auto event_id = host_ctx->on_texture_load_acquire();
	vkCmdUpdateBuffer(cmd, m_host_object_data->value, ::offset32(&vk::host_data_t::texture_load_complete_event), sizeof(u64), &event_id);
}

void VKGSRender::write_barrier(u32 address, u32 range)
{
	ensure(RSX(m_ctx)->is_current_thread());
	res()->surface_cache.invalidate_range(utils::address_range32::start_length(address, range));
}

void VKGSRender::on_sync_hint(rsx::FIFO::interrupt_hint hint, rsx::reports::sync_hint_payload_t payload)
{
	if (!(m_current_command_buffer->flags & vk::command_buffer::cb_has_occlusion_task))
	{
		// Occlusion queries not enabled, do nothing
		return;
	}

	// Occlusion test result evaluation is coming up, avoid a hard sync
	switch (hint)
	{
	case rsx::FIFO::interrupt_hint::conditional_render_eval:
	{
		// If a flush request is already enqueued, do nothing
		if (m_flush_requests.pending())
		{
			return;
		}

		// If the result is not going to be read by CELL, do nothing
		const auto ref_addr = static_cast<u32>(payload.address);
		if (!RSX(m_ctx)->zcull().is_query_result_urgent(ref_addr))
		{
			// No effect on CELL behaviour, it will be faster to handle this in RSX code
			return;
		}

		// OK, cell will be accessing the results, probably.
		// Try to avoid flush spam, it is more costly to flush the CB than it is to just upload the vertex data
		// This is supposed to be an optimization afterall.
		const auto now = get_system_time();
		if ((now - m_last_cond_render_eval_hint) > 50)
		{
			// Schedule a sync on the next loop iteration
			m_flush_requests.post(false);
			m_flush_requests.remove_one();
		}

		m_last_cond_render_eval_hint = now;
		break;
	}
	case rsx::FIFO::interrupt_hint::zcull_sync:
	{
		// Check if the required report is synced to this CB
		auto& data = m_occlusion_map[payload.query->slot_index];

		// NOTE: Currently, a special condition exists where the indices can be empty even with active draw count.
		// This is caused by async compiler and should be removed when ubershaders are added in
		if (!data.is_current(m_current_command_buffer) || data.indices.empty())
		{
			return;
		}

		// Unavoidable hard sync coming up, flush immediately
		// This heavyweight hint should be used with caution
		std::lock_guard lock(m_flush_queue_mutex);
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[6]++; flush_command_queue();

		if (m_flush_requests.pending())
		{
			// Clear without wait
			m_flush_requests.clear_pending_flag();
		}
		break;
	}
	}
}

bool VKGSRender::on_local_task(rsx::FIFO::state state)
{
	if (m_queue_status & flush_queue_state::deadlock)
	{
		// Clear offloader deadlock
		// NOTE: It is not possible to handle regular flush requests before this is cleared
		// NOTE: This may cause graphics corruption due to unsynchronized modification
		on_invalidate_memory_range(m_offloader_fault_ctx, m_offloader_fault_range, m_offloader_fault_cause);
		m_queue_status.clear(flush_queue_state::deadlock);
	}

	if (m_queue_status & flush_queue_state::flushing)
	{
		// Abort recursive CB submit requests.
		// When flushing flag is already set, only deadlock events may be processed.
		return false;
	}
	else if (m_flush_requests.pending())
	{
		if (m_flush_queue_mutex.try_lock())
		{
			// TODO: Determine if a hard sync is necessary
			// Pipeline barriers later may do a better job synchronizing than wholly stalling the pipeline
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[7]++; flush_command_queue();

			m_flush_requests.clear_pending_flag();
			m_flush_requests.consumer_wait();
			m_flush_queue_mutex.unlock();
		}
	}
	else if (!m_ctx->in_begin_end && state != rsx::FIFO::state::lock_wait)
	{
		// Early submit. A long command buffer is otherwise handed to the GPU only at the next
		// flush point, and the GPU can sit idle until then. Once enough draws are recorded and the
		// GPU has finished the previous submit, submit what we have. While the GPU is still busy,
		// ask again only after another eighth of the threshold rather than after every draw.
		// Off (threshold 0), this is never taken. Contributed by k1r4ct (PR #233).
		if (m_early_submit_threshold && m_draws_since_submit >= m_early_submit_check_at && !vk::is_uninterruptible())
		{
			if (m_primary_cb_list.previous()->poke())
			{
				// The buffer submitted below gives its ring memory back once it completes, but the vertex
				// cache keeps its ranges until the frame ends. Drop them so no later draw reads a reused range.
				if (const auto resources = res())
				{
					resources->vertex_cache->purge();
				}

				// close_and_submit_command_buffer resets the count and the next check
				flush_command_queue();
			}
			else
			{
				// The threshold is at least 256 here, so this is at least 32 draws
				m_early_submit_check_at = m_draws_since_submit + m_early_submit_threshold / 8;
			}
		}

		if (m_ctx->graphics_state & rsx::pipeline_state::framebuffer_reads_dirty)
		{
			//This will re-engage locks and break the texture cache if another thread is waiting in access violation handler!
			//Only call when there are no waiters
			if (const auto resources = res())
			{
				resources->texture_cache.do_update();
			}
			m_ctx->graphics_state.clear(rsx::pipeline_state::framebuffer_reads_dirty);
		}
	}

#ifdef __APPLE__
	if (state == rsx::FIFO::state::paused)
	{
		// iOS often kills a paused app without teardown, so write the cache now, at most once a second
		m_device->save_pipeline_cache(std::chrono::seconds(1));
	}

#endif
	// Once per 64 FIFO commands while the RSX is busy. Not while it waits on a lock another thread
	// holds: the present takes the queue's submit lock.
	if (m_present_after_generated && state != rsx::FIFO::state::lock_wait)
	{
		present_after_generated(false);
	}

	return true;
}

bool VKGSRender::load_program()
{
	RSX_PROF_SCOPE(pipeline);

	const auto shadermode = g_cfg.video.shadermode.get();

	// TODO: EXT_dynamic_state should get rid of this sillyness soon (kd)
	const auto vertex_state = vk::decode_vertex_input_assembly_state(m_ctx);

	// What the pipeline object is keyed on, which is no longer the topology the draw uses once
	// the topology is dynamic. Both are needed: this one to decide whether the current pipeline
	// still fits, the real one below to issue with the draw.
	const auto pipeline_topology = vk::get_pipeline_topology(vertex_state.primitive, vertex_state.restart_index_enabled);
	m_current_primitive_topology = vertex_state.primitive;

	// Invalidate pipeline properties if these bits change...
	constexpr u32 pipeline_properties_invalidate_bits = (RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING | RSX_SHADER_CONTROL_EMULATE_DEPTH_RANGE);
	const u32 pipeline_properties_ctrl = m_ctx->program.fragment_program.ctrl & pipeline_properties_invalidate_bits;

	const bool pipeline_state_dirty =
		m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::pipelines_dirty_vk) ||
		pipeline_properties_ctrl != m_pipeline_properties_ctrl ||
		vk::get_renderpass_format_key(m_pipeline_properties.renderpass_key) != vk::get_renderpass_format_key(m_current_renderpass_key) || // We only care about RP format mismatch
		m_pipeline_properties.state.cs.attachmentCount != m_draw_buffers.size();

	if (!pipeline_state_dirty &&
		m_program &&
		m_pipeline_properties.state.ia.topology == pipeline_topology &&
		m_pipeline_properties.state.ia.primitiveRestartEnable == vertex_state.restart_index_enabled)
	{
		if (!m_shader_interpreter.is_interpreter(m_program) &&
			m_ctx->program.cache_hint.has_vertex_program() &&
			m_ctx->program.cache_hint.has_fragment_program()) [[likely]]
		{
			return true;
		}

		if (shadermode == shader_mode::interpreter_only)
		{
			m_program = m_shader_interpreter.get(
				m_pipeline_properties,
				m_ctx->program.fp_metadata,
				m_ctx->program.vp_metadata,
				m_ctx->program.vertex_program.ctrl,
				m_ctx->program.fragment_program.ctrl);

			std::tie(m_vs_binding_table, m_fs_binding_table) = get_binding_table();
			return true;
		}
	}

	if (!!(m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING) !=
		vk::renderpass_has_input_attachments(m_current_renderpass_key))
	{
		invalidate_render_pass();
	}

	auto &vertex_program = m_ctx->program.vertex_program;
	auto &fragment_program = m_ctx->program.fragment_program;

	if (pipeline_state_dirty)
	{
		vk::pipeline_props properties = vk::decode_rsx_state(
			m_ctx,
			vertex_state,
			res()->surface_cache.m_bound_depth_stencil.second,
			m_config,
			static_cast<u8>(m_draw_buffers.size()),
			u8((m_current_renderpass_key >> 16) & 0xF),
			m_device->get_depth_bounds_support(),
			!!(m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING),
			!!(m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_EMULATE_DEPTH_RANGE)
		);

		properties.renderpass_key = m_current_renderpass_key;
		m_pipeline_properties_ctrl = pipeline_properties_ctrl;

		if (m_program &&
			!m_shader_interpreter.is_interpreter(m_program) &&
			!m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::programs) &&
			m_pipeline_properties == properties)
		{
			// Nothing changed
			return true;
		}

		// Fallthrough
		m_pipeline_properties = properties;
	}
	else
	{
		// Update primitive type and restart index. With EXT_extended_dynamic_state only the
		// topology class is left in here; restart is not covered by it and still keys pipelines.
		m_pipeline_properties.state.set_primitive_type(pipeline_topology);
		m_pipeline_properties.state.enable_primitive_restart(vertex_state.restart_index_enabled);
		m_pipeline_properties.renderpass_key = m_current_renderpass_key;
	}

	m_vertex_prog = nullptr;
	m_fragment_prog = nullptr;

	if (shadermode != shader_mode::interpreter_only) [[likely]]
	{
		vk::enter_uninterruptible();

		if (g_cfg.video.debug_overlay)
		{
			m_ctx->stats.program_cache_lookups_total += 2;
			if (m_ctx->program.cache_hint.has_fragment_program())
			{
				m_ctx->stats.program_cache_lookups_ellided++;
			}
			if (m_ctx->program.cache_hint.has_vertex_program())
			{
				m_ctx->stats.program_cache_lookups_ellided++;
			}
		}

		// Load current program from cache
		// The shader interpreter does not emulate the depth range; compile those programs synchronously instead
		const bool allow_async = shadermode != shader_mode::recompiler &&
			!(fragment_program.ctrl & RSX_SHADER_CONTROL_EMULATE_DEPTH_RANGE);

#ifdef __APPLE__
		const u64 load_started_us = get_system_time();

		// A skipped fill or copy, or a skipped first write, leaves its target unwritten
		const bool urgent = allow_async && (fragment_program.ucode_length <= tiny_fp_max_ucode_bytes || bound_target_unwritten());

		std::tie(m_program, m_vertex_prog, m_fragment_prog) = m_prog_buffer->get_graphics_pipeline(
			&m_ctx->program.cache_hint,
			vertex_program,
			fragment_program,
			m_pipeline_properties,
			allow_async, true, urgent);
#else
		std::tie(m_program, m_vertex_prog, m_fragment_prog) = m_prog_buffer->get_graphics_pipeline(
			&m_ctx->program.cache_hint,
			vertex_program,
			fragment_program,
			m_pipeline_properties,
			allow_async, true);
#endif
#ifdef __APPLE__
		if (m_prog_buffer->check_cache_missed())
		{
			const u64 us = get_system_time() - load_started_us;
			m_program_misses++;
			m_program_miss_us += us;
			m_program_miss_max_us = std::max(m_program_miss_max_us, us);

			// A missed load with async off built its pipeline here unless it was already pending.
			if (!allow_async)
			{
				m_program_inline++;
				m_program_inline_tiny += fragment_program.ucode_length <= tiny_fp_max_ucode_bytes;
				m_program_inline_us += us;
				m_program_inline_max_us = std::max(m_program_inline_max_us, us);
			}
		}
#endif

		if (vk::vspec::active())
		{
			// ARMSX3: prefer the pipeline specialized on this program's last attribute layout
			// (vk_vspec.h). Until it is built, and for draws with another layout, the generic one
			// draws. The cache miss flag, and with it the hint below, is the generic lookup's.
			m_generic_program = nullptr;
			m_bound_vtx_spec = {};

			if (m_program && m_vertex_prog && m_fragment_prog &&
				m_vertex_prog->vspec_inputs && m_vertex_prog->has_observed_vtx_spec)
			{
				if (const auto specialized = m_prog_buffer->get_specialized_pipeline(
					*m_vertex_prog, *m_fragment_prog, m_pipeline_properties, m_vertex_prog->observed_vtx_spec))
				{
					m_generic_program = m_program;
					m_program = specialized;
					m_bound_vtx_spec = m_vertex_prog->observed_vtx_spec;
				}
			}
		}

		vk::leave_uninterruptible();

		// ARMSX3: not for a pipeline that failed, whose draws are skipped for good
		if (m_prog_buffer->check_cache_missed() &&
			!(!m_program && m_vertex_prog && m_fragment_prog && vk::programs_failed(m_vertex_prog->id, m_fragment_prog->id)))
		{
			// Notify the user with HUD notification
			if (g_cfg.misc.show_shader_compilation_hint)
			{
				if (RSX(m_ctx)->overlay_manager())
				{
					rsx::overlays::show_shader_compile_notification();
				}
			}
		}
	}
	else
	{
		m_program = nullptr;
	}

	if (shadermode == shader_mode::async_with_interpreter || shadermode == shader_mode::interpreter_only)
	{
		const bool is_interpreter = !m_program;

		// ARMSX3: what the last draw that ran used, whose constants the buffers hold, laid out for it: all
		// the transform constants for the interpreter, for a recompiled vertex program only those it reads
		// unless it indexes them. m_prev_program only changes with the programs, so a hand-over between the
		// interpreter and a recompiled pipeline of the same programs (that pipeline becoming ready, or
		// another render state still compiling) could go unseen, and the draw read the other layout.
		// Contributed by k1r4ct (issue #281).
		const bool was_interpreter = m_last_program_interpreted;

		// First load the next program if not available
		if (!m_program)
		{
			m_program = m_shader_interpreter.get(
				m_pipeline_properties,
				m_ctx->program.fp_metadata,
				m_ctx->program.vp_metadata,
				m_ctx->program.vertex_program.ctrl,
				m_ctx->program.fragment_program.ctrl);

			// Program has changed, reupload
			m_interpreter_state.set(rsx::draw_state_t::group::programs);
		}

		// If swapping between interpreter and recompiler, we need to adjust some flags to reupload data as needed.
		if (is_interpreter != was_interpreter)
		{
			// Always reupload transform constants when going between interpreter and recompiler
			m_stale_constants.set(rsx::draw_state_t::group::transform_constants);

			// Always reload fragment constansts when moving from interpreter back to recompiler.
			if (was_interpreter)
			{
				m_stale_constants.set(rsx::draw_state_t::group::fragment_constants);
			}
		}

		if (m_program)
		{
			// ARMSX3: this draw runs, see was_interpreter above
			m_last_program_interpreted = is_interpreter;
		}
	}

	if (m_program)
	{
		std::tie(m_vs_binding_table, m_fs_binding_table) = get_binding_table();
	}
	else
	{
		m_vs_binding_table = nullptr;
		m_fs_binding_table = nullptr;
	}

	return m_program != nullptr;
}

void VKGSRender::load_program_env()
{
	RSX_PROF_SCOPE(descriptors);

	if (!m_program)
	{
		fmt::throw_exception("Unreachable right now");
	}

	const auto& gpu_limits = m_device->gpu().get_limits();

	const u32 fragment_constants_size = m_ctx->program.fp_metadata.program_constants_buffer_length;
	const bool is_interpreter = m_shader_interpreter.is_interpreter(m_program);

	// Constants changed since the last executed draw join the ones whose upload was deferred
	m_stale_constants |= (m_ctx->draw_state.dirty.load() & static_cast<u32>(rsx::draw_state_t::group::constants));

	const bool update_transform_constants = m_stale_constants.test(rsx::draw_state_t::group::transform_constants);
	const bool update_fragment_constants = m_stale_constants.test(rsx::draw_state_t::group::fragment_constants);
	const bool update_vertex_env = m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::vertex_env);
	const bool update_fragment_env = m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::fragment_env);
	// The self-read flags are per draw (load_texture_env), so a change in them needs a fresh upload too
	const bool update_fragment_texture_env = m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::fragment_texture_env) ||
		m_selfread_tex_mask != m_selfread_uploaded_mask;
	const bool update_instruction_buffers = (m_interpreter_state.test(rsx::draw_state_t::group::programs) && is_interpreter);
	const bool update_raster_env = (m_ctx->draw_state.stipple.enabled && m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::stipple));
	const bool update_instancing_data = REGS(m_ctx)->current_draw_clause.is_trivial_instanced_draw;

	if (update_vertex_env)
	{
		// Vertex state. Note, we're now on std430 alignment here, not hardware alignment.
		// Use the bulk allocator here
		const auto mem = m_vertex_env_allocator->alloc();
		auto buf = m_vertex_env_ring_info.map<char>(mem, 96);

		RSX(m_ctx)->draw_processor()->fill_vertex_env(buf, RSX(m_ctx)->resolution_scaling_config.scale_factor());

		m_vertex_env_ring_info.unmap();
		m_vertex_env_dynamic_offset = mem;

		m_vertex_env_buffer_info = m_vertex_env_ring_info.window<768>(m_vertex_env_dynamic_offset, 96, m_device->ubo_window_size(gpu_limits.maxUniformBufferRange));
		m_vertex_env_dynamic_offset -= m_vertex_env_buffer_info.offset;
	}

	if (update_instancing_data)
	{
		// Combines transform load + instancing lookup table
		const auto alignment = m_device->gpu().get_limits().minStorageBufferOffsetAlignment;
		usz indirection_table_offset = 0;
		usz constants_data_table_offset = 0;

		rsx::io_buffer indirection_table_buf([&](usz size) -> std::pair<void*, usz>
		{
			indirection_table_offset = m_instancing_buffer_ring_info.alloc<1>(utils::align(size, alignment));
			return std::make_pair(m_instancing_buffer_ring_info.map(indirection_table_offset, size), size);
		});

		rsx::io_buffer constants_array_buf([&](usz size) -> std::pair<void*, usz>
		{
			constants_data_table_offset = m_instancing_buffer_ring_info.alloc<1>(utils::align(size, alignment));
			return std::make_pair(m_instancing_buffer_ring_info.map(constants_data_table_offset, size), size);
		});

		const auto bound_vertex_prog = m_shader_interpreter.is_interpreter(m_program) ? nullptr : m_vertex_prog;
		RSX(m_ctx)->draw_processor()->fill_constants_instancing_buffer(indirection_table_buf, constants_array_buf, bound_vertex_prog);
		m_instancing_buffer_ring_info.unmap();

		m_instancing_indirection_buffer_info = { *m_instancing_buffer_ring_info.heap, indirection_table_offset, indirection_table_buf.size() };
		m_instancing_constants_array_buffer_info = { *m_instancing_buffer_ring_info.heap, constants_data_table_offset, constants_array_buf.size() };
	}
	else if (update_transform_constants)
	{
		// Transform constants
		usz mem_offset = 0;
		auto alloc_storage = [&](usz size) -> std::pair<void*, usz>
		{
			mem_offset = m_transform_constants_allocator->alloc_bytes(size);
			return std::make_pair(m_transform_constants_ring_info.map(mem_offset, size), size);
		};

		auto io_buf = rsx::io_buffer(alloc_storage);
		upload_transform_constants(io_buf);

		if (!io_buf.empty())
		{
			m_transform_constants_ring_info.unmap();
			m_xform_constants_dynamic_offset = mem_offset;

			m_vertex_constants_buffer_info = m_transform_constants_ring_info.window<16>(m_xform_constants_dynamic_offset, io_buf.size(), m_device->ubo_window_size(gpu_limits.maxUniformBufferRange));
			m_xform_constants_dynamic_offset -= m_vertex_constants_buffer_info.offset;
		}
	}

	if (update_fragment_constants && !m_shader_interpreter.is_interpreter(m_program))
	{
		// Fragment constants
		if (fragment_constants_size)
		{
			m_fragment_constants_dynamic_offset = m_fragment_constants_allocator->alloc_bytes(fragment_constants_size);
			auto buf = m_fragment_constants_ring_info.map(m_fragment_constants_dynamic_offset, fragment_constants_size);

			m_prog_buffer->fill_fragment_constants_buffer({ reinterpret_cast<float*>(buf), fragment_constants_size },
				*ensure(m_fragment_prog), m_ctx->program.fragment_program, false);

			m_fragment_constants_ring_info.unmap();

			m_fragment_constants_buffer_info = m_fragment_constants_ring_info.window<16>(m_fragment_constants_dynamic_offset, fragment_constants_size, m_device->ubo_window_size(gpu_limits.maxUniformBufferRange));
			m_fragment_constants_dynamic_offset -= m_fragment_constants_buffer_info.offset;
		}
	}

	if (update_fragment_env)
	{
		m_fragment_env_dynamic_offset = m_fragment_env_ring_info.static_alloc<32>();
		auto buf = m_fragment_env_ring_info.map(m_fragment_env_dynamic_offset, 32);

		RSX(m_ctx)->draw_processor()->fill_fragment_state_buffer(buf, m_ctx->program.fragment_program);
		m_fragment_env_ring_info.unmap();

		m_fragment_env_buffer_info = m_fragment_env_ring_info.window<32>(m_fragment_env_dynamic_offset, 32, m_device->ubo_window_size(gpu_limits.maxUniformBufferRange));
		m_fragment_env_dynamic_offset -= m_fragment_env_buffer_info.offset;
	}

	if (update_fragment_texture_env)
	{
		m_texture_parameters_dynamic_offset = m_fragment_texture_params_ring_info.static_alloc<256, 768>();
		auto buf = m_fragment_texture_params_ring_info.map(m_texture_parameters_dynamic_offset, 768);

		if (vk::selfread_mode() == vk::selfread_mode_t::check)
		{
			// Applied here, at the upload, because the control words are rebuilt elsewhere whenever texture state changes
			for (u32 refs = m_ctx->program.fp_metadata.referenced_textures_mask, i = 0; refs; refs >>= 1, ++i)
			{
				if (!(refs & 1)) continue;
				auto& control = m_ctx->program.fragment_program.texture_params[i].control;
				control = (m_selfread_tex_mask & (1u << i)) ? (control | (1u << vk::selfread_control_bit)) : (control & ~(1u << vk::selfread_control_bit));
			}
			m_selfread_uploaded_mask = m_selfread_tex_mask;
		}

		m_ctx->program.fragment_program.texture_params.write_to(buf, m_ctx->program.fp_metadata.referenced_textures_mask);
		m_fragment_texture_params_ring_info.unmap();

		m_fragment_texture_params_buffer_info = m_fragment_texture_params_ring_info.window<768>(m_texture_parameters_dynamic_offset, 768, m_device->ubo_window_size(gpu_limits.maxUniformBufferRange));
		m_texture_parameters_dynamic_offset -= m_fragment_texture_params_buffer_info.offset;
	}

	if (update_raster_env)
	{
		m_stipple_array_dynamic_offset = m_raster_env_ring_info.static_alloc<128>();
		auto buf = m_raster_env_ring_info.map(m_stipple_array_dynamic_offset, 128);

		std::memcpy(buf, m_ctx->draw_state.stipple.pattern.data(), 128);
		m_raster_env_ring_info.unmap();
	}

	if (update_instruction_buffers)
	{
		if (m_interpreter_state.test(rsx::draw_state_t::group::vertex_program))
		{
			// Attach vertex buffer data
			const auto vp_block_length = m_ctx->program.vp_metadata.ucode_length + 16;
			auto vp_mapping = m_vertex_instructions_buffer.alloc<256>(vp_block_length);
			auto vp_buf = static_cast<u8*>(m_vertex_instructions_buffer.map(vp_mapping, vp_block_length));

			RSX(m_ctx)->draw_processor()->fill_interpreter_vertex_header(vp_buf);

			std::memcpy(vp_buf + 16, m_ctx->program.vertex_program.data.data(), m_ctx->program.vp_metadata.ucode_length);
			m_vertex_instructions_buffer.unmap();

			m_vertex_instructions_buffer_info = { *m_vertex_instructions_buffer.heap, vp_mapping, vp_block_length };
		}

		if (m_interpreter_state.test(rsx::draw_state_t::group::fragment_program))
		{
			// Attach fragment buffer data
			const auto fp_block_length = m_ctx->program.fp_metadata.program_ucode_length + 16;
			auto fp_mapping = m_fragment_instructions_buffer.alloc<256>(fp_block_length);
			auto fp_buf = static_cast<u8*>(m_fragment_instructions_buffer.map(fp_mapping, fp_block_length));

			RSX(m_ctx)->draw_processor()->fill_interpreter_fragment_header(fp_buf);

			std::memcpy(fp_buf + 16, m_ctx->program.fragment_program.get_data(), m_ctx->program.fragment_program.ucode_length);
			m_fragment_instructions_buffer.unmap();

			m_fragment_instructions_buffer_info = { *m_fragment_instructions_buffer.heap, fp_mapping, fp_block_length };
		}
	}

	m_program->bind_uniform(m_vertex_env_buffer_info, vk::glsl::binding_set_index_vertex, m_vs_binding_table->context_buffer_location);
	m_program->bind_uniform(m_vertex_layout_stream_info, vk::glsl::binding_set_index_vertex, m_vs_binding_table->vertex_buffers_location + 2);
	m_program->bind_uniform(m_fragment_env_buffer_info, vk::glsl::binding_set_index_fragment, m_fs_binding_table->context_buffer_location);
	m_program->bind_uniform(m_fragment_texture_params_buffer_info, vk::glsl::binding_set_index_fragment, m_fs_binding_table->tex_param_location);
	m_program->bind_uniform(m_raster_env_buffer_info, vk::glsl::binding_set_index_fragment, m_fs_binding_table->polygon_stipple_params_location);

	if (m_vs_binding_table->cbuf_location != umax)
	{
		m_program->bind_uniform(m_vertex_constants_buffer_info, vk::glsl::binding_set_index_vertex, m_vs_binding_table->cbuf_location);
	}

	if (m_shader_interpreter.is_interpreter(m_program))
	{
		m_program->bind_uniform(m_vertex_instructions_buffer_info, vk::glsl::binding_set_index_vertex, m_shader_interpreter.get_vertex_instruction_location());
		m_program->bind_uniform(m_fragment_instructions_buffer_info, vk::glsl::binding_set_index_fragment, m_shader_interpreter.get_fragment_instruction_location());
	}
	else if (m_fs_binding_table->cbuf_location != umax)
	{
		m_program->bind_uniform(m_fragment_constants_buffer_info, vk::glsl::binding_set_index_fragment, m_fs_binding_table->cbuf_location);
	}

	if (vk::emulate_conditional_rendering())
	{
		const vk::buffer& predicate = m_cond_render_buffer ? *m_cond_render_buffer : *vk::get_scratch_buffer(*m_current_command_buffer, 4, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_ACCESS_NONE);
		const u32 offset = m_ctx->cond_render.hw_cond_active ? 0 : 4;
		m_program->bind_uniform({ predicate, offset, 4 }, vk::glsl::binding_set_index_vertex, m_vs_binding_table->cr_pred_buffer_location);
	}

	if (m_ctx->program.vertex_program.ctrl & RSX_SHADER_CONTROL_INSTANCED_CONSTANTS)
	{
		m_program->bind_uniform(m_instancing_indirection_buffer_info, vk::glsl::binding_set_index_vertex, m_vs_binding_table->instanced_lut_buffer_location);
		m_program->bind_uniform(m_instancing_constants_array_buffer_info, vk::glsl::binding_set_index_vertex, m_vs_binding_table->instanced_cbuf_location);
	}

	// Instanced draws carry their constants in the instancing buffer, so the regular upload stays pending
	if (!update_instancing_data)
	{
		m_stale_constants.clear(rsx::draw_state_t::group::transform_constants);
	}

	// The interpreter embeds the fragment constants in its instruction block
	if (!m_shader_interpreter.is_interpreter(m_program))
	{
		m_stale_constants.clear(rsx::draw_state_t::group::fragment_constants);
	}

	if (m_shader_interpreter.is_interpreter(m_program))
	{
		ensure(m_vertex_constants_buffer_info.range >= 468 * 16);
	}
}

std::pair<const vs_binding_table_t*, const fs_binding_table_t*> VKGSRender::get_binding_table() const
{
	ensure(m_program);

	if (!m_shader_interpreter.is_interpreter(m_program))
	{
		return { &m_vertex_prog->binding_table, &m_fragment_prog->binding_table };
	}

	const auto& [vs, fs] = m_shader_interpreter.get_shaders();
	ensure(vs && fs, "Invalid interpreter configuration");
	return { &vs->binding_table, &fs->binding_table };
}

bool VKGSRender::is_current_program_interpreted() const
{
	return m_program && m_shader_interpreter.is_interpreter(m_program);
}

void VKGSRender::upload_transform_constants(const rsx::io_buffer& buffer)
{
	const bool is_interpreter = m_shader_interpreter.is_interpreter(m_program);
	const usz transform_constants_size = (is_interpreter || m_vertex_prog->has_indexed_constants) ? 8192 : m_vertex_prog->constant_ids.size() * 16;

	if (transform_constants_size)
	{
		buffer.reserve(transform_constants_size);
		auto buf = buffer.data();

		const auto constant_ids = (transform_constants_size == 8192)
			? std::span<const u16>{}
			: std::span<const u16>(m_vertex_prog->constant_ids);
		RSX(m_ctx)->draw_processor()->fill_vertex_program_constants_data(buf, constant_ids);
	}
}

void VKGSRender::update_vertex_env(u32 id, const vk::vertex_upload_info& vertex_info)
{
#pragma pack(push, 1)
	struct rsx_prog_vertex_layout_entry_t
	{
		u32 vertex_base_index;
		u32 vertex_index_offset;
		u32 draw_id;
		u32 xform_constants_offset;
		u32 vs_context_offset;
		u32 fs_constants_offset;
		u32 fs_context_offset;
		u32 fs_texture_base_index;
		u32 fs_stipple_pattern_offset;
		u32 reserved;
		s32 attrib_data[1];
	};
#pragma pack(pop)

	// Actual allocation must have been done previously
	const u32 vs_constant_id_offset = static_cast<u32>(m_xform_constants_dynamic_offset) / 16u;
	const u32 vertex_context_offset = static_cast<u32>(m_vertex_env_dynamic_offset) / 96u;
	const u32 vertex_layout_offset = static_cast<u32>(m_vertex_layout_dynamic_offset) / 168u;
	const u32 fs_constant_id_offset = static_cast<u32>(m_fragment_constants_dynamic_offset) / 16u;
	const u32 fs_context_offset = static_cast<u32>(m_fragment_env_dynamic_offset) / 32u;
	const u32 fs_texture_base_index = static_cast<u32>(m_texture_parameters_dynamic_offset) / 48u;
	const u32 fs_stipple_pattern_offset = static_cast<u32>(m_stipple_array_dynamic_offset) / 16u;

	auto buf = m_vertex_layout_ring_info.map(m_vertex_layout_dynamic_offset + (168u * id), 168u);
	auto dst = reinterpret_cast<rsx_prog_vertex_layout_entry_t*>(buf);

	// Pack
	dst->vertex_base_index = vertex_info.vertex_index_base;
	dst->vertex_index_offset = vertex_info.vertex_index_offset;
	dst->draw_id = id;

	dst->xform_constants_offset = vs_constant_id_offset;
	dst->vs_context_offset = vertex_context_offset;

	dst->fs_constants_offset = fs_constant_id_offset;
	dst->fs_context_offset = fs_context_offset;
	dst->fs_texture_base_index = fs_texture_base_index;
	dst->fs_stipple_pattern_offset = fs_stipple_pattern_offset;

	// NOTE: The vertex shader reads the draw parameters index from the instance base when possible.
	m_draw_parameters_index = vertex_layout_offset + id;
	if (!m_device->get_shader_draw_parameters_support())
	{
		vkCmdPushConstants(
			*m_current_command_buffer,
			m_program->layout(),
			VK_SHADER_STAGE_VERTEX_BIT,
			0,
			4,
			&m_draw_parameters_index);
	}

	if (m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING)
	{
		// TODO: This should be cached aggressively.
		// The shader decodes the register layout: the RGB value in the low 16 bits, alpha in the high 16 bits.
		const auto pack_rgb_a = [](auto rgb, auto a)
		{
			return static_cast<u32>(rgb) | (static_cast<u32>(a) << 16);
		};

		const auto& blend = m_ctx->draw_state.blend;

		u32 blend_config[7];
		blend_config[0] = pack_rgb_a(blend.equation_rgb, blend.equation_a);
		blend_config[1] = pack_rgb_a(blend.sfactor_rgb, blend.sfactor_a);
		blend_config[2] = pack_rgb_a(blend.dfactor_rgb, blend.dfactor_a);
		blend_config[3] = std::bit_cast<u32>(blend.constant_color[0]);
		blend_config[4] = std::bit_cast<u32>(blend.constant_color[1]);
		blend_config[5] = std::bit_cast<u32>(blend.constant_color[2]);
		blend_config[6] = std::bit_cast<u32>(blend.constant_color[3]);

		vkCmdPushConstants(
			*m_current_command_buffer,
			m_program->layout(),
			VK_SHADER_STAGE_FRAGMENT_BIT,
			4,
			28,
			blend_config);
	}

	if (vk::vspec::active())
	{
		// ARMSX3: vertex fetch specialization (vk_vspec.h), for programs built for it. Interpreted
		// draws take the code below unchanged: the shader interpreter fetches every attribute
		// itself, knows nothing of the index rebase and has no push constants at offset 32.
		m_vin_native_mask = 0;
		m_vin_vertex_offset = 0;
		m_draw_use_generic = false;
		m_vspec_draw = m_vertex_prog && m_vertex_prog->vspec_inputs && !is_current_program_interpreted();

		if (m_vspec_draw)
		{
			// Built on the stack, because it is read back below
			s32 attrib_local[32] = {};
			RSX(m_ctx)->draw_processor()->fill_vertex_layout_state(
				m_vertex_layout,
				m_ctx->program.vp_metadata,
				vertex_info.first_vertex,
				vertex_info.allocated_vertex_count,
				attrib_local,
				vertex_info.persistent_window_offset,
				vertex_info.volatile_window_offset);

			const u16 referenced = m_ctx->program.vp_metadata.referenced_inputs_mask;

			// Native fetch through vertex input bindings, for the attributes that allow it and on
			// single draws only
			if (const auto& clause = REGS(m_ctx)->current_draw_clause;
				clause.is_single_draw() && !clause.is_trivial_instanced_draw &&
				(vertex_info.index_info || vertex_info.vertex_index_base == 0))
			{
				for (u32 i = 0; i < 16; ++i)
				{
					if (!(referenced & (1u << i)))
					{
						continue;
					}

					const u32 x = static_cast<u32>(attrib_local[i * 2]);
					const u32 y = static_cast<u32>(attrib_local[i * 2 + 1]);
					const bool is_volatile = (y >> 30) & 1;
					const auto& view = is_volatile ? m_volatile_attribute_storage : m_persistent_attribute_storage;
					if (!view || !vk::vspec::native_capable(x, y, view->info.offset))
					{
						continue;
					}

					m_vin_offsets[i] = view->info.offset + (y & 0x1FFFFFFF);
					m_vin_native_mask |= (1u << i);
				}

				if (m_vin_native_mask && vertex_info.index_info)
				{
					// Vertex input indexes from the binding offset, so rebase the indices on the GPU
					// and tell the shader-side fetches that the base is already applied.
					m_vin_vertex_offset = -static_cast<s32>(vertex_info.vertex_index_base);
					dst->vertex_base_index = 0;
					dst->vertex_index_offset = vertex_info.vertex_index_offset + vertex_info.vertex_index_base;
				}
			}

			std::memcpy(dst->attrib_data, attrib_local, sizeof(attrib_local));

			// The layout this program's next pipeline gets specialized on. A specialized shader
			// trusts its specialization, so a draw whose layout differs uses the generic variant.
			const std::array<u32, 16> observed = vk::vspec::from_layout(attrib_local, referenced, m_vin_native_mask);
			m_vertex_prog->observed_vtx_spec = observed;
			m_vertex_prog->has_observed_vtx_spec = vk::vspec::any(observed);
			m_draw_use_generic = vk::vspec::any(m_bound_vtx_spec) && m_bound_vtx_spec != observed;

			// The per-draw offsets the vertex shader reads from push constants (VKVertexProgram.cpp)
			const u32 push_block[] =
			{
				vs_constant_id_offset,
				vertex_context_offset,
				fs_constant_id_offset,
				fs_context_offset,
				fs_texture_base_index,
				fs_stipple_pattern_offset
			};
			static_assert(sizeof(push_block) == vk::vspec::push_constant_size);
			vkCmdPushConstants(*m_current_command_buffer, m_program->layout(), VK_SHADER_STAGE_VERTEX_BIT,
				vk::vspec::push_constant_offset, sizeof(push_block), push_block);

			m_vertex_layout_ring_info.unmap();
			return;
		}
	}

	// Now actually fill in the data
	RSX(m_ctx)->draw_processor()->fill_vertex_layout_state(
		m_vertex_layout,
		m_ctx->program.vp_metadata,
		vertex_info.first_vertex,
		vertex_info.allocated_vertex_count,
		dst->attrib_data,
		vertex_info.persistent_window_offset,
		vertex_info.volatile_window_offset);

	m_vertex_layout_ring_info.unmap();
}

void VKGSRender::patch_transform_constants(rsx::context* /*ctx*/, u32 index, u32 count)
{
	if (!m_program || !m_vertex_prog)
	{
		// Shouldn't be reachable, but handle it correctly anyway
		m_stale_constants.set(rsx::draw_state_t::group::transform_constants);
		return;
	}

	if (!m_vertex_prog->overlaps_constants_range(index, count))
	{
		// Nothing meaningful to us
		return;
	}

	// Buffer updates mid-pass violate the spec and destroy performance on NVIDIA
	auto allocate_mem = [&](usz size) -> std::pair<void*, usz>
	{
		const usz alignment = m_device->gpu().get_limits().minStorageBufferOffsetAlignment;
		m_xform_constants_dynamic_offset = m_transform_constants_ring_info.alloc<1>(utils::align(size, alignment));
		return std::make_pair(m_transform_constants_ring_info.map(m_xform_constants_dynamic_offset, size), size);
	};

	rsx::io_buffer iobuf(allocate_mem);
	upload_transform_constants(iobuf);

	if (!iobuf.empty())
	{
		m_transform_constants_ring_info.unmap();
	}
}

// Fence poll completion markers (Video/Vulkan "Fence Poll Completion Markers", off by default).
//
// Make the last command of [cmd] write a number of its own into a word of mapped memory, so that
// poke() can tell from a memory read that the GPU has not got to the end of [cmd] yet, and answer
// "not yet" without asking the driver about the fence.
//
// Every caller of poke() means "is it done, do not wait", and poke() asks with a zero-timeout
// vkWaitForFences, which is specified to return VK_TIMEOUT at once. Turnip over KGSL before
// kgsl_poll_timestamp() (measured: Mesa 26.3.0-devel a995eaeda4) hands the zero timeout to KGSL's
// timestamp wait as 0 ms, which KGSL takes as no timeout: the call sleeps until the fence signals.
// The poll that pays most is frame generation's, made from right after each flip on the buffers
// that copy the generated frames into the swapchain (present_after_generated): it parked the RSX
// thread until the GPU had finished the frame, while the next frame's commands were already in the
// FIFO. The polls of check_present_status() and early submit sleep the same way whenever the GPU
// is behind.
//
// The marker can only turn an answer into "not yet". While it is unwritten the fence cannot have
// signalled, because the fence signals after every command of the buffer, this fill and the
// barrier that makes its write visible to the host included. There is no barrier ahead of the
// fill, so a written marker does not prove that the commands before it have finished: poke() then
// asks the fence exactly as it does without markers.
//
// Must be the last thing recorded before end(), outside a render pass. Does nothing unless the
// setting was on when the renderer was created.
void VKGSRender::arm_completion_marker(vk::command_buffer_chunk* cmd)
{
	if (!m_cb_done_markers || vk::g_completion_marker_failed.observe())
	{
		return;
	}

	if (cmd->done_slot == umax)
	{
		// A word of its own for each command buffer, so the answer does not depend on the order
		// in which the GPU completes them
		if (m_cb_done_slots >= VK_MAX_ASYNC_CB_COUNT)
		{
			return;
		}

		cmd->done_slot = m_cb_done_slots++;
	}

	if (vk::is_renderpass_open(*cmd))
	{
		vk::end_renderpass(*cmd);
	}

	if (!++m_cb_done_seq)
	{
		// 0 is what a cleared marker reads
		++m_cb_done_seq;
	}

	const VkDeviceSize offset = cmd->done_slot * sizeof(u32);
	vkCmdFillBuffer(*cmd, m_cb_done_markers->value, offset, sizeof(u32), m_cb_done_seq);
	vk::insert_buffer_memory_barrier(*cmd, m_cb_done_markers->value, offset, sizeof(u32),
		VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);

	// Until the GPU gets there the word holds what this buffer's previous submission wrote
	cmd->done_value = m_cb_done_seq;
	cmd->done_marker = m_cb_done_marker_map + cmd->done_slot;
}

void VKGSRender::close_and_submit_command_buffer(vk::fence* pFence, VkSemaphore wait_semaphore, VkSemaphore signal_semaphore, VkPipelineStageFlags pipeline_stage_flags)
{
	// Every submit of m_current_command_buffer passes here: early submit counts from zero again
	m_draws_since_submit = 0;
	m_early_submit_check_at = m_early_submit_threshold ? m_early_submit_threshold : umax;

	RSX_PROF_SCOPE(submit);

	ensure(!m_queue_status.test_and_set(flush_queue_state::flushing));

	// Host MM sync before executing anything on the GPU
	rsx::mm_flush();

	// Workaround for deadlock occuring during RSX offloader fault
	// TODO: Restructure command submission infrastructure to avoid this condition
	const bool sync_success = g_fxo->get<rsx::dma_manager>().sync();
	const VkBool32 force_flush = !sync_success;

	if (vk::test_status_interrupt(vk::heap_dirty))
	{
		if (const auto dirty_list = m_flushable_data_heaps.filter(FN(x->is_dirty()));
			!dirty_list.empty())
		{
			auto secondary_command_buffer = m_secondary_cb_list.next();
			secondary_command_buffer->begin();

			for (auto& heap : dirty_list)
			{
				heap->sync(*secondary_command_buffer);
			}

			secondary_command_buffer->end();

			vk::queue_submit_t submit_info{ m_device->get_graphics_queue(), nullptr };
			secondary_command_buffer->submit(submit_info, force_flush);
		}

		vk::clear_status_interrupt(vk::heap_dirty);
	}

#if 0 // Currently unreachable
	if (m_current_command_buffer->flags & vk::command_buffer::cb_has_conditional_render)
	{
		ensure(m_render_pass_open);
		_vkCmdEndConditionalRenderingEXT(*m_current_command_buffer);
	}
#endif

	// End any active renderpasses; the caller should handle reopening
	if (vk::is_renderpass_open(*m_current_command_buffer))
	{
		close_render_pass();
	}

	// End open queries. Flags will be automatically reset by the submit routine
	if (m_current_command_buffer->flags & vk::command_buffer::cb_has_open_query)
	{
		auto open_query = m_occlusion_map[m_active_query_info->slot_index].indices.back();
		m_occlusion_query_manager->end_query(*m_current_command_buffer, open_query);
		m_current_command_buffer->flags &= ~vk::command_buffer::cb_has_open_query;
	}

	if (m_host_dma_ctrl && m_host_dma_ctrl->host_ctx()->needs_label_release())
	{
		vkCmdUpdateBuffer(*m_current_command_buffer,
			m_host_object_data->value,
			::offset32(&vk::host_data_t::commands_complete_event),
			sizeof(u64),
			const_cast<u64*>(&m_host_dma_ctrl->host_ctx()->last_label_acquire_event));

		m_host_dma_ctrl->host_ctx()->on_label_release();
	}

	vk::get_gpu_timer().end(*m_current_command_buffer, vk::gpu_timer::region::frame);

	if (!pFence)
	{
		// A buffer submitted with the caller's own fence is never pending for poke(), so it needs
		// no marker
		arm_completion_marker(m_current_command_buffer);
	}

	m_current_command_buffer->end();
	m_current_command_buffer->tag();

	// Supporting concurrent access vastly simplifies this logic.
	// Instead of doing CB slice injection, we can just chain these together logically with the async stream going first
	vk::queue_submit_t primary_submit_info{ m_device->get_graphics_queue(), pFence };
	vk::queue_submit_t secondary_submit_info{};

	if (wait_semaphore)
	{
		primary_submit_info.wait_on(wait_semaphore, pipeline_stage_flags);
	}

	if (auto async_scheduler = g_fxo->try_get<vk::AsyncTaskScheduler>();
		async_scheduler && async_scheduler->is_recording())
	{
		if (async_scheduler->is_host_mode())
		{
			const VkSemaphore async_sema = *async_scheduler->get_sema();
			secondary_submit_info.queue_signal(async_sema);
			primary_submit_info.wait_on(async_sema, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);

			// Delay object destruction by one cycle
			vk::get_resource_manager()->push_down_current_scope();
		}

		async_scheduler->flush(secondary_submit_info, force_flush);
	}

	if (signal_semaphore)
	{
		primary_submit_info.queue_signal(signal_semaphore);
	}

	m_current_command_buffer->submit(primary_submit_info, force_flush);

	m_queue_status.clear(flush_queue_state::flushing);
}

bool VKGSRender::is_framebuffer_bound() const
{
#if defined(__APPLE__) || defined(__ANDROID__)
	// A retired framebuffer does not count as bound, so on_framebuffer_bound rebuilds it
	return m_draw_fbo && !m_draw_fbo->retired;
#else
	return !!m_draw_fbo;
#endif
}

#ifdef __APPLE__
vk::image* VKGSRender::get_mrt_alias_dummy(vk::image* surface)
{
	const u64 key = (u64{static_cast<u32>(surface->format())} << 40) | (u64{surface->width()} << 24) | (u64{surface->height()} << 8) | surface->samples();
	auto& dummy = m_mrt_alias_dummies[key];

	if (!dummy)
	{
		dummy = std::make_unique<vk::viewable_image>(*m_device, m_device->get_memory_mapping().device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
			VK_IMAGE_TYPE_2D, surface->format(), surface->width(), surface->height(), 1, 1, 1, static_cast<VkSampleCountFlagBits>(surface->samples()),
			VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_TILING_OPTIMAL,
			VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
			0, VMM_ALLOCATION_POOL_SURFACE_CACHE, RSX_FORMAT_CLASS_COLOR);
		dummy->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
	}

	return dummy.get();
}

#endif
bool VKGSRender::on_framebuffer_bound(const rsx::framebuffer_layout& layout)
{
#if defined(__APPLE__) || defined(__ANDROID__)
	if (m_draw_fbo && m_draw_fbo->retired)
	{
		// Nulling the pointer defeats the ignore_change early return; release while the holder is alive
		m_draw_fbo->release();
		m_draw_fbo = nullptr;
	}

#endif
	// Frame dump, every pass: the targets about to be replaced are finished, so save them first.
	if (m_frame_dump.active && m_frame_dump.mode == rsx::frame_dump::dump_mode::every_pass && m_draw_fbo && m_frame_dump.draws) [[unlikely]]
	{
		frame_dump_capture("target switch");
	}

	if (m_draw_fbo && layout.ignore_change)
	{
		// Nothing has changed, we're still using the same framebuffer
		return true;
	}

	res()->surface_cache.prepare_render_target(*m_current_command_buffer,
		m_ctx->fb.layout.color_format, m_ctx->fb.layout.depth_format,
		m_ctx->fb.layout.width, m_ctx->fb.layout.height,
		m_ctx->fb.layout.target, m_ctx->fb.layout.aa_mode, m_ctx->fb.layout.raster_type,
		m_ctx->fb.layout.color_addresses, m_ctx->fb.layout.zeta_address,
		m_ctx->fb.layout.actual_color_pitch, m_ctx->fb.layout.actual_zeta_pitch,
		RSX(m_ctx)->resolution_scaling_config);

	// Reset framebuffer information
	const auto color_bpp = get_format_block_size_in_bytes(m_ctx->fb.layout.color_format);
	const auto samples = get_format_sample_count(m_ctx->fb.layout.aa_mode);

	for (u8 i = 0; i < rsx::limits::color_buffers_count; ++i)
	{
		// Flush old address if we keep missing it
		if (m_ctx->fb.surface_info[i].pitch && g_cfg.video.write_color_buffers)
		{
			const utils::address_range32 rsx_range = m_ctx->fb.surface_info[i].get_memory_range();
			res()->texture_cache.set_memory_read_flags(rsx_range, rsx::memory_read_flags::flush_once);
			res()->texture_cache.flush_if_cache_miss_likely(*m_current_command_buffer, rsx_range);
		}

		m_ctx->fb.surface_info[i].address = m_ctx->fb.surface_info[i].pitch = 0;
		m_ctx->fb.surface_info[i].width = m_ctx->fb.layout.width;
		m_ctx->fb.surface_info[i].height = m_ctx->fb.layout.height;
		m_ctx->fb.surface_info[i].color_format = m_ctx->fb.layout.color_format;
		m_ctx->fb.surface_info[i].bpp = color_bpp;
		m_ctx->fb.surface_info[i].samples = samples;
	}

	// Process depth surface as well
	{
		if (m_ctx->fb.depth_surface_info.pitch && g_cfg.video.write_depth_buffer)
		{
			const utils::address_range32 surface_range = m_ctx->fb.depth_surface_info.get_memory_range();
			res()->texture_cache.set_memory_read_flags(surface_range, rsx::memory_read_flags::flush_once);
			res()->texture_cache.flush_if_cache_miss_likely(*m_current_command_buffer, surface_range);
		}

		m_ctx->fb.depth_surface_info.address = m_ctx->fb.depth_surface_info.pitch = 0;
		m_ctx->fb.depth_surface_info.width = m_ctx->fb.layout.width;
		m_ctx->fb.depth_surface_info.height = m_ctx->fb.layout.height;
		m_ctx->fb.depth_surface_info.depth_format = m_ctx->fb.layout.depth_format;
		m_ctx->fb.depth_surface_info.bpp = get_format_block_size_in_bytes(m_ctx->fb.layout.depth_format);
		m_ctx->fb.depth_surface_info.samples = samples;
	}

	// Bind created rtts as current fbo...
	const auto draw_buffers = rsx::utility::get_rtt_indexes(m_ctx->fb.layout.target);
	m_draw_buffers.clear();
	m_fbo_images.clear();

	for (u8 index : draw_buffers)
	{
		if (auto surface = std::get<1>(res()->surface_cache.m_bound_render_targets[index]))
		{
#ifdef __APPLE__
			// One image attached twice lets the write-masked slot store stale tiles over the written one
			if (!m_ctx->fb.layout.color_write_enabled[index] &&
				std::find(m_fbo_images.begin(), m_fbo_images.end(), surface) != m_fbo_images.end())
			{
				m_fbo_images.push_back(get_mrt_alias_dummy(surface));
			}
			else
			{
				m_fbo_images.push_back(surface);
			}
#else
			m_fbo_images.push_back(surface);
#endif

			m_ctx->fb.surface_info[index].address = m_ctx->fb.layout.color_addresses[index];
			m_ctx->fb.surface_info[index].pitch = m_ctx->fb.layout.actual_color_pitch[index];
			ensure(surface->rsx_pitch == m_ctx->fb.layout.actual_color_pitch[index]);

			res()->texture_cache.notify_surface_changed(m_ctx->fb.surface_info[index].get_memory_range(m_ctx->fb.layout.aa_factors));
			m_draw_buffers.push_back(index);
		}
	}

	if (std::get<0>(res()->surface_cache.m_bound_depth_stencil) != 0)
	{
		auto ds = std::get<1>(res()->surface_cache.m_bound_depth_stencil);
		m_fbo_images.push_back(ds);

		m_ctx->fb.depth_surface_info.address = m_ctx->fb.layout.zeta_address;
		m_ctx->fb.depth_surface_info.pitch = m_ctx->fb.layout.actual_zeta_pitch;
		ensure(ds->rsx_pitch == m_ctx->fb.layout.actual_zeta_pitch);

		res()->texture_cache.notify_surface_changed(m_ctx->fb.depth_surface_info.get_memory_range(m_ctx->fb.layout.aa_factors));
	}

	// Before messing with memory properties, flush command queue if there are dma transfers queued up
	if (m_current_command_buffer->flags & vk::command_buffer::cb_has_dma_transfer)
	{
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[9]++; flush_command_queue();
	}

	if (!res()->surface_cache.superseded_surfaces.empty())
	{
		for (auto& surface : res()->surface_cache.superseded_surfaces)
		{
			res()->texture_cache.discard_framebuffer_memory_region(*m_current_command_buffer, surface->get_memory_range());
		}

		res()->surface_cache.superseded_surfaces.clear();
	}

	if (!res()->surface_cache.orphaned_surfaces.empty())
	{
		for (auto& [base_addr, surface] : res()->surface_cache.orphaned_surfaces)
		{
			bool lock = surface->is_depth_surface() ? !!g_cfg.video.write_depth_buffer :
				!!g_cfg.video.write_color_buffers;

			if (lock &&
#ifdef TEXTURE_CACHE_DEBUG
				!res()->texture_cache.is_protected(
					base_addr,
					surface->get_memory_range(),
					rsx::texture_upload_context::framebuffer_storage)
#else
				!surface->is_locked()
#endif
				)
			{
				lock = false;
			}

			if (!lock) [[likely]]
			{
				res()->texture_cache.commit_framebuffer_memory_region(*m_current_command_buffer, surface->get_memory_range());
				continue;
			}

			res()->texture_cache.lock_memory_region(
				*m_current_command_buffer, surface, surface->get_memory_range(), false,
				surface->get_surface_width<rsx::surface_metrics::pixels>(), surface->get_surface_height<rsx::surface_metrics::pixels>(), surface->get_rsx_pitch(),
				surface);
		}

		res()->surface_cache.orphaned_surfaces.clear();
	}

	for (u8 index : m_draw_buffers)
	{
		if (!m_ctx->fb.surface_info[index].address || !m_ctx->fb.surface_info[index].pitch) continue;

		const utils::address_range32 surface_range = m_ctx->fb.surface_info[index].get_memory_range();
		if (g_cfg.video.write_color_buffers)
		{
			res()->texture_cache.lock_memory_region(
				*m_current_command_buffer, res()->surface_cache.m_bound_render_targets[index].second, surface_range, true,
				m_ctx->fb.surface_info[index].width, m_ctx->fb.surface_info[index].height, m_ctx->fb.layout.actual_color_pitch[index],
				res()->surface_cache.m_bound_render_targets[index].second);
		}
		else
		{
			res()->texture_cache.commit_framebuffer_memory_region(*m_current_command_buffer, surface_range);
		}
	}

	if (m_ctx->fb.depth_surface_info.address && m_ctx->fb.depth_surface_info.pitch)
	{
		const utils::address_range32 surface_range = m_ctx->fb.depth_surface_info.get_memory_range();
		if (g_cfg.video.write_depth_buffer)
		{
			res()->texture_cache.lock_memory_region(
				*m_current_command_buffer, res()->surface_cache.m_bound_depth_stencil.second, surface_range, true,
				m_ctx->fb.depth_surface_info.width, m_ctx->fb.depth_surface_info.height, m_ctx->fb.layout.actual_zeta_pitch,
				res()->surface_cache.m_bound_depth_stencil.second);
		}
		else
		{
			res()->texture_cache.commit_framebuffer_memory_region(*m_current_command_buffer, surface_range);
		}
	}

	std::vector<u8> input_attachments{};
	if ((m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING) &&
		!m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::fragment_program))
	{
		input_attachments.resize(m_draw_buffers.size());
		std::iota(input_attachments.begin(), input_attachments.end(), 0);
	}

	if (m_ctx->graphics_state.test(rsx::rtt_config_no_attachments))
	{
		// Framebufferless rendering. The raster sample count must match what real surfaces would have used.
		ensure(m_fbo_images.empty() && input_attachments.empty());

		const u8 raster_samples = (g_cfg.video.antialiasing_level == msaa_level::_auto) ? samples : 1;
		m_current_renderpass_key = vk::get_renderpass_key_no_attachments(raster_samples);
	}
	else
	{
		m_current_renderpass_key = vk::get_renderpass_key(m_fbo_images, input_attachments);
	}

	m_cached_renderpass = vk::get_renderpass(*m_device, m_current_renderpass_key);

	// Search old framebuffers for this same configuration
	const auto [fbo_width, fbo_height] = rsx::apply_resolution_scale<true>(RSX(m_ctx)->resolution_scaling_config, m_ctx->fb.layout.width, m_ctx->fb.layout.height);

	if (m_draw_fbo)
	{
		// Release old ref
		m_draw_fbo->release();
	}

	m_draw_fbo = vk::get_framebuffer(*m_device, fbo_width, fbo_height, vk::to_bool32(!input_attachments.empty()), m_cached_renderpass, m_fbo_images);
	m_draw_fbo->add_ref();

	if (m_frame_dump.active) [[unlikely]]
	{
		const auto& l = m_ctx->fb.layout;
		m_frame_dump.fb_desc = fmt::format("%ux%u colour format %d at [0x%x 0x%x 0x%x 0x%x] writing [%d%d%d%d], depth format %d at 0x%x",
			l.width, l.height, static_cast<int>(l.color_format),
			l.color_addresses[0], l.color_addresses[1], l.color_addresses[2], l.color_addresses[3],
			+l.color_write_enabled[0], +l.color_write_enabled[1], +l.color_write_enabled[2], +l.color_write_enabled[3],
			static_cast<int>(l.depth_format), l.zeta_address);
	}

	set_viewport();
	return true;
}

bool VKGSRender::on_renderctl(u32 request_code, void* args)
{
	switch (request_code)
	{
	case vk::rctrl_queue_submit:
	{
		const auto packet = reinterpret_cast<vk::queue_submit_t*>(args);
		vk::queue_submit(packet);
		free(packet);
		return true;
	}
	default:
		return false;
	}
}

bool VKGSRender::scaled_image_from_memory(const rsx::blit_src_info& src, const rsx::blit_dst_info& dst, bool interpolate)
{
	RSX_PROF_SCOPE(blit_resolve);

	vk::gpu_scope blit_gpu_scope(*m_current_command_buffer, vk::gpu_timer::region::blit);

	if (res()->texture_cache.blit(src, dst, interpolate, res()->surface_cache, *m_current_command_buffer))
	{
		m_samplers_dirty.store(true);
		m_current_command_buffer->set_flag(vk::command_buffer::cb_has_blit_transfer);

		if (m_current_command_buffer->flags & vk::command_buffer::cb_has_dma_transfer)
		{
			// A dma transfer has been queued onto this cb
			// This likely means that we're done with the tranfers to the target (writes_likely_completed=1)
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[10]++; flush_command_queue();
		}
		return true;
	}

	return false;
}

void VKGSRender::begin_occlusion_query(rsx::reports::occlusion_query_info* query)
{
	ensure(!m_occlusion_query_active);

	query->result = 0;
	//query->sync_timestamp = get_system_time();
	m_active_query_info = query;
	m_occlusion_query_active = true;
	m_current_command_buffer->flags |= vk::command_buffer::cb_load_occluson_task;
}

void VKGSRender::end_occlusion_query(rsx::reports::occlusion_query_info* query)
{
	ensure(query == m_active_query_info);

	// NOTE: flushing the queue is very expensive, do not flush just because query stopped
	if (m_current_command_buffer->flags & vk::command_buffer::cb_has_open_query)
	{
		// VK_1_0 rules dictate that query must match subpass behavior on begin/end query.
		// This is slow, so only do this for drivers that care.
		if (vk::use_strict_query_scopes() &&
			vk::is_renderpass_open(*m_current_command_buffer))
		{
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_rp_sites[17]++; vk::end_renderpass(*m_current_command_buffer);
		}

		// End query
		auto open_query = m_occlusion_map[m_active_query_info->slot_index].indices.back();
		m_occlusion_query_manager->end_query(*m_current_command_buffer, open_query);
		m_current_command_buffer->flags &= ~vk::command_buffer::cb_has_open_query;
	}

	// Clear occlusion load flag
	m_current_command_buffer->flags &= ~vk::command_buffer::cb_load_occluson_task;

	m_occlusion_query_active = false;
	m_active_query_info = nullptr;
}

bool VKGSRender::check_occlusion_query_status(rsx::reports::occlusion_query_info* query)
{
	if (!query->num_draws)
		return true;

	auto &data = m_occlusion_map[query->slot_index];
	if (data.indices.empty())
		return true;

	if (data.is_current(m_current_command_buffer))
		return false;

	const u32 oldest = data.indices.front();
	return m_occlusion_query_manager->check_query_status(oldest);
}

void VKGSRender::get_occlusion_query_result(rsx::reports::occlusion_query_info* query)
{
	auto &data = m_occlusion_map[query->slot_index];
	if (data.indices.empty())
		return;

	if (query->num_draws)
	{
		if (data.is_current(m_current_command_buffer))
		{
			std::lock_guard lock(m_flush_queue_mutex);
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[11]++; flush_command_queue();

			if (m_flush_requests.pending())
			{
				m_flush_requests.clear_pending_flag();
			}

			rsx_log.warning("[Performance warning] Unexpected ZCULL read caused a hard sync");
			busy_wait();
		}

		data.sync();

		// Gather data
		for (const auto occlusion_id : data.indices)
		{
			query->result += m_occlusion_query_manager->get_query_result(occlusion_id);
			if (query->result && !g_cfg.video.precise_zpass_count)
			{
				// We only need one hit unless precise zcull is requested
				break;
			}
		}
	}

	m_occlusion_query_manager->free_queries(*m_current_command_buffer, data.indices);
	data.indices.clear();
}

void VKGSRender::discard_occlusion_query(rsx::reports::occlusion_query_info* query)
{
	if (m_active_query_info == query)
	{
		end_occlusion_query(query);
	}

	auto &data = m_occlusion_map[query->slot_index];
	if (data.indices.empty())
		return;

	m_occlusion_query_manager->free_queries(*m_current_command_buffer, data.indices);
	data.indices.clear();
}

void VKGSRender::emergency_query_cleanup(vk::command_buffer* commands)
{
	ensure(commands == static_cast<vk::command_buffer*>(m_current_command_buffer));

	if (m_current_command_buffer->flags & vk::command_buffer::cb_has_open_query)
	{
		auto open_query = m_occlusion_map[m_active_query_info->slot_index].indices.back();
		m_occlusion_query_manager->end_query(*m_current_command_buffer, open_query);
		m_current_command_buffer->flags &= ~vk::command_buffer::cb_has_open_query;
	}
}

void VKGSRender::on_begin_conditional_rendering(const std::vector<rsx::reports::occlusion_query_info*>& sources)
{
	ensure(!sources.empty());

	// Without the extension there is nothing that can read the predicate, so building it is
	// pure cost.
	//
	// The aggregation below fills m_cond_render_buffer and only vkCmdBeginConditionalRendering
	// consumes it. Where VK_EXT_conditional_rendering is absent the buffer is written, barriered
	// and then dropped, and the core's own bookkeeping runs after this returns regardless.
	//
	// On Adreno that waste is not merely wasted. Each insert_buffer_memory_barrier ends the
	// open render pass, and that driver allocates on every vkCmdEndRenderPass without
	// releasing it. A heap profile of a Skate 3 session put its largest allocation stacks,
	// 157MB, 152MB, 150MB and more, on exactly this path through
	// qglinternal::vkCmdEndRenderPass into calloc, and the process was killed at 4.3GB.
	//
	// The Qualcomm driver does not expose the extension at all, so this path could never
	// have predicated anything there.
	if (!m_device->get_conditional_render_support())
	{
		return;
	}

	// Flag check whether to calculate all entries or only one
	bool partial_eval;

	// Try and avoid regenerating the data if its a repeat/spam
	// NOTE: The incoming list is reversed with the first entry being the newest
	if (m_cond_render_sync_tag == sources.front()->sync_tag)
	{
		// Already synched, check subdraw which is possible if last sync happened while query was active
		if (!m_active_query_info || m_active_query_info != sources.front())
		{
			return;
		}

		// Partial evaluation only
		partial_eval = true;
	}
	else
	{
		m_cond_render_sync_tag = sources.front()->sync_tag;
		partial_eval = false;
	}

	// Time to aggregate
	if (!m_cond_render_buffer)
	{
		auto& memory_props = m_device->get_memory_mapping();
		auto usage_flags = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;

		if (m_device->get_conditional_render_support())
		{
			usage_flags |= VK_BUFFER_USAGE_CONDITIONAL_RENDERING_BIT_EXT;
		}

		m_cond_render_buffer = std::make_unique<vk::buffer>(
			*m_device, 8,
			memory_props.device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
			usage_flags, 0, VMM_ALLOCATION_POOL_UNDEFINED);

		// Fill CR+4 with all-ones. Instead of dynamic flags, just bind the all-ones word to disable CR
		vkCmdFillBuffer(*m_current_command_buffer, m_cond_render_buffer->value, 4, 4, 0xFFFFFFFFu);

		// Ensure the all-ones mask is written before next VS invocation
		vk::insert_buffer_memory_barrier(*m_current_command_buffer, m_cond_render_buffer->value, 4, 4,
			VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_VERTEX_SHADER_BIT,
			VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
	}

	VkPipelineStageFlags dst_stage;
	VkAccessFlags dst_access;
	u32 dst_offset = 0;
	u32 num_hw_queries = 0;
	usz first = 0;
	usz last = (!partial_eval) ? sources.size() : 1;

	// Count number of queries available. This is an "opening" evaluation, if there is only one source, read it as-is.
	// The idea is to avoid scheduling a compute task unless we have to.
	for (usz i = first; i < last; ++i)
	{
		auto& query_info = m_occlusion_map[sources[i]->slot_index];
		num_hw_queries += ::size32(query_info.indices);
	}

	if (m_device->get_conditional_render_support())
	{
		dst_stage = VK_PIPELINE_STAGE_CONDITIONAL_RENDERING_BIT_EXT;
		dst_access = VK_ACCESS_CONDITIONAL_RENDERING_READ_BIT_EXT;
	}
	else
	{
		dst_stage = VK_PIPELINE_STAGE_VERTEX_SHADER_BIT;
		dst_access = VK_ACCESS_SHADER_READ_BIT;
	}

	if (num_hw_queries == 1 && !partial_eval) [[ likely ]]
	{
		// Accept the first available query handle as the source of truth. No aggregation is required.
		for (usz i = first; i < last; ++i)
		{
			auto& query_info = m_occlusion_map[sources[i]->slot_index];
			if (!query_info.indices.empty())
			{
				const auto& index = query_info.indices.front();
				m_occlusion_query_manager->get_query_result_indirect(*m_current_command_buffer, index, 1, m_cond_render_buffer->value, 0);

				vk::insert_buffer_memory_barrier(*m_current_command_buffer, m_cond_render_buffer->value, 0, 4,
					VK_PIPELINE_STAGE_TRANSFER_BIT, dst_stage,
					VK_ACCESS_TRANSFER_WRITE_BIT, dst_access);

				return;
			}
		}

		// This is unreachable unless something went horribly wrong
		fmt::throw_exception("Unreachable");
	}
	else if (num_hw_queries > 0)
	{
		// We'll need to do some result aggregation using a compute shader.
		vk::buffer* scratch = nullptr;

		// Range latching. Because of how the query pool manages allocations using a stack, we get an inverse sequential set of handles/indices that we can easily group together.
		// This drastically boosts performance on some drivers like the NVIDIA proprietary one that seems to have a rather high cost for every individual query transer command.
		struct { u32 first, last; } query_range = { umax, 0 };

		auto copy_query_range_impl = [&]()
		{
			if (!scratch)
			{
				scratch = vk::get_scratch_buffer(*m_current_command_buffer, num_hw_queries * 4, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
			}

			const auto count = (query_range.last - query_range.first + 1);
			m_occlusion_query_manager->get_query_result_indirect(*m_current_command_buffer, query_range.first, count, scratch->value, dst_offset);
			dst_offset += count * 4;
		};

		for (usz i = first; i < last; ++i)
		{
			auto& query_info = m_occlusion_map[sources[i]->slot_index];
			for (const auto& index : query_info.indices)
			{
				// First iteration?
				if (query_range.first == umax)
				{
					query_range = { index, index };
					continue;
				}

				// Head?
				if ((query_range.first - 1) == index)
				{
					query_range.first = index;
					continue;
				}

				// Tail?
				if ((query_range.last + 1) == index)
				{
					query_range.last = index;
					continue;
				}

				// Flush pending queue. In practice, this is never reached and we fall out to the spill block outside the loops
				copy_query_range_impl();

				// Start a new range for the current index
				query_range = { index, index };
			}
		}

		if (query_range.first != umax)
		{
			// Dangling queries, flush
			copy_query_range_impl();
		}

		// Sanity check
		ensure(scratch && dst_offset <= scratch->size());

		if (!partial_eval)
		{
			// Fast path should have been caught above
			ensure(dst_offset > 4);

			// Clear result to zero
			vkCmdFillBuffer(*m_current_command_buffer, m_cond_render_buffer->value, 0, 4, 0);

			vk::insert_buffer_memory_barrier(*m_current_command_buffer, m_cond_render_buffer->value, 0, 4,
				VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_WRITE_BIT);
		}

		vk::insert_buffer_memory_barrier(*m_current_command_buffer, scratch->value, 0, dst_offset,
			VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
			VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);

		vk::get_compute_task<vk::cs_aggregator>()->run(*m_current_command_buffer, m_cond_render_buffer.get(), scratch, dst_offset / 4);

		vk::insert_buffer_memory_barrier(*m_current_command_buffer, m_cond_render_buffer->value, 0, 4,
			VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, dst_stage,
			VK_ACCESS_SHADER_WRITE_BIT, dst_access);
	}
	else if (m_program)
	{
		// This can sometimes happen when shaders are compiling, only log if there is a program hit
		rsx_log.warning("Dubious query data pushed to cond render! Please report to developers(q.pending=%d)", sources.front()->pending);
	}
}
