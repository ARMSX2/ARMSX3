#include "stdafx.h"
#include "../Common/BufferUtils.h"
#include "../Program/GLSLCommon.h"
#include "../rsx_methods.h"

#include "VKAsyncScheduler.h"
#include "VKGSRender.h"
#include "vk_vspec.h"
#include "vkutils/gpu_timer.h"
#include "Emu/RSX/rsx_profiler.h"
#include "Emu/RSX/RSXReplay.h"
#include "Emu/Memory/vm.h"
#include <unordered_set>
#include "vkutils/buffer_object.h"
#include "vkutils/chip_class.h"
#if defined(__APPLE__) && defined(ARCH_ARM64)
#include "ios_jit_dual_map.h"
#endif
#include <vulkan/vulkan_core.h>

#include "Emu/RSX/NV47/HW/context_accessors.define.h"

namespace vk
{
	// Defined in VKGSRender.cpp, where they feed the pipeline object. The draw path needs them
	// too now that the same values are issued per draw.
	VkFrontFace get_front_face(rsx::front_face ffv);
	VkCullModeFlags get_cull_face(rsx::cull_face cfv);

	VkImageViewType get_view_type(rsx::texture_dimension_extended type)
	{
		switch (type)
		{
		case rsx::texture_dimension_extended::texture_dimension_1d:
			return VK_IMAGE_VIEW_TYPE_1D;
		case rsx::texture_dimension_extended::texture_dimension_2d:
			return VK_IMAGE_VIEW_TYPE_2D;
		case rsx::texture_dimension_extended::texture_dimension_cubemap:
			return VK_IMAGE_VIEW_TYPE_CUBE;
		case rsx::texture_dimension_extended::texture_dimension_3d:
			return VK_IMAGE_VIEW_TYPE_3D;
		default: fmt::throw_exception("Unreachable");
		}
	}

	VkCompareOp get_compare_func(rsx::comparison_function op, bool reverse_direction = false)
	{
		switch (op)
		{
		case rsx::comparison_function::never: return VK_COMPARE_OP_NEVER;
		case rsx::comparison_function::greater: return reverse_direction ? VK_COMPARE_OP_LESS: VK_COMPARE_OP_GREATER;
		case rsx::comparison_function::less: return reverse_direction ? VK_COMPARE_OP_GREATER: VK_COMPARE_OP_LESS;
		case rsx::comparison_function::less_or_equal: return reverse_direction ? VK_COMPARE_OP_GREATER_OR_EQUAL: VK_COMPARE_OP_LESS_OR_EQUAL;
		case rsx::comparison_function::greater_or_equal: return reverse_direction ? VK_COMPARE_OP_LESS_OR_EQUAL: VK_COMPARE_OP_GREATER_OR_EQUAL;
		case rsx::comparison_function::equal: return VK_COMPARE_OP_EQUAL;
		case rsx::comparison_function::not_equal: return VK_COMPARE_OP_NOT_EQUAL;
		case rsx::comparison_function::always: return VK_COMPARE_OP_ALWAYS;
		default:
			fmt::throw_exception("Unknown compare op: 0x%x", static_cast<u32>(op));
		}
	}

	// MaliSX2: a render target that an earlier pass drew, sampled by a fragment shader while another
	// pass is open, needs no barrier and no layout change. The earlier pass's writes were made
	// readable when it ended (vk::end_renderpass), and the driver keeps no layouts. Recording the
	// transition would only end the open pass: one tile store and reload of every attachment.
	// Not for a target of the open pass (that is a self-read), vertex-stage reads, or MSAA.
	bool malisx2_read_needs_no_transition(const vk::command_buffer& cmd, const vk::image* raw, VkPipelineStageFlags dst_stage, const vk::framebuffer_holder* draw_fbo)
	{
		if (dst_stage != VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT || raw->samples() > 1 || !draw_fbo)
		{
			return false;
		}

		if (!vk::get_current_renderer()->get_malisx2() || vk::get_open_renderpass_framebuffer(cmd) != draw_fbo->value)
		{
			return false;
		}

		for (const auto& att : draw_fbo->attachments)
		{
			if (att->image() == raw)
			{
				return false;
			}
		}

		return true;
	}

	void validate_image_layout_for_read_access(
		vk::command_buffer& cmd,
		vk::image_view* view,
		VkPipelineStageFlags dst_stage,
		const rsx::sampled_image_descriptor_base* sampler_state,
		const vk::framebuffer_holder* draw_fbo = nullptr)
	{
		switch (auto raw = view->image(); +raw->current_layout)
		{
		default:
			//case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL:
			break;
		case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL:
			//ensure(sampler_state->upload_context == rsx::texture_upload_context::blit_engine_dst);
			raw->change_layout(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
			break;
		case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL:
			ensure(sampler_state->upload_context == rsx::texture_upload_context::blit_engine_src);
			raw->change_layout(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
			break;
		case VK_IMAGE_LAYOUT_GENERAL:
		case VK_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL_EXT:
			ensure(sampler_state->upload_context == rsx::texture_upload_context::framebuffer_storage);
			if (sampler_state->is_cyclic_reference) [[ unlikely ]]
			{
				// Nothing to do
				break;
			}

			if (malisx2_read_needs_no_transition(cmd, raw, dst_stage, draw_fbo))
			{
				raw->current_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
				if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_rp_sites_saved++;
				break;
			}

			// This was used in a cyclic ref before, but is missing a barrier
			// No need for a full stall, use a custom barrier instead
			VkPipelineStageFlags src_stage;
			VkAccessFlags src_access, dst_access;
			if (raw->aspect() == VK_IMAGE_ASPECT_COLOR_BIT)
			{
				src_stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
				src_access = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
				dst_access = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT;
				dst_stage |= VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
			}
			else
			{
				src_stage = VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
				src_access = VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
				dst_access = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT;
				dst_stage |= VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
			}

			vk::insert_image_memory_barrier(
				cmd,
				raw->value,
				raw->current_layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
				src_stage, dst_stage,
				src_access, dst_access,
				{ raw->aspect(), 0, 1, 0, 1 });

			raw->current_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
			break;
		case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL:
		case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL:
			ensure(sampler_state->upload_context == rsx::texture_upload_context::framebuffer_storage);
			if (!sampler_state->is_cyclic_reference) [[ likely ]]
			{
				if (malisx2_read_needs_no_transition(cmd, raw, dst_stage, draw_fbo))
				{
					raw->current_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
					if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_rp_sites_saved++;
					break;
				}

				// Standard pre-read barrier.
				raw->change_layout(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
				break;
			}

			// Normally this shouldn't happen. But that is only guaranteed if the attachment state never changes outside of RTT rebind interrupts.
			// If the shader changes between binds to "disable" the cyclic nature, we could end up here.
			// Draw 1 (cyllic) -> texture_barrier -> Draw 2 (no textures) -> attachment_optimal -> Draw 3 (cylic again, no new data) -> incorrect layout.
			vk::as_rtt(raw)->texture_barrier(cmd);
			break;
		}
	}
}

void VKGSRender::begin_render_pass(bool writes_depth_stencil)
{
	// MaliSX2: new targets this pass draws to are cleared by it on load, not by a pass of their own
	if (vk::has_pending_clears() && !vk::renderpass_has_no_attachments(m_current_renderpass_key)) [[unlikely]]
	{
		const u32 color_count = ::size32(m_draw_buffers);
		const bool has_ds = m_fbo_images.size() > color_count;
		const u32 attachment_count = color_count + (has_ds ? 1u : 0u);

		// With a blank slot the attachments no longer sit at their slot number: begin_renderpass does the clears instead
		if (color_count <= rsx::limits::color_buffers_count && m_fbo_images.size() == attachment_count &&
			std::ranges::none_of(m_fbo_images, FN(x == nullptr)))
		{
			std::array<VkClearValue, rsx::limits::color_buffers_count + 1> values{};
			std::array<vk::render_target*, rsx::limits::color_buffers_count> cleared{};
			u32 color_mask = 0;
			VkImageAspectFlags ds_aspects = 0;

			for (u32 i = 0; i < color_count; ++i)
			{
				if (auto* rtt = vk::try_as_rtt(m_fbo_images[i]); vk::take_pending_clear(rtt))
				{
					color_mask |= 1u << i;
					values[i].color = { { 0.f, 0.f, 0.f, 1.f } };
					cleared[i] = rtt;
				}
			}

			vk::render_target* ds = has_ds ? vk::try_as_rtt(m_fbo_images[color_count]) : nullptr;
			if (vk::take_pending_clear(ds))
			{
				ds_aspects = ds->aspect();
				values[color_count].depthStencil = { 1.f, 255 };
			}

			if (color_mask || ds_aspects)
			{
				if (vk::begin_renderpass_cleared(*m_device, *m_current_command_buffer, m_current_renderpass_key, get_render_pass(),
					m_draw_fbo->value, { positionu{0u, 0u}, sizeu{m_draw_fbo->width(), m_draw_fbo->height()} },
					color_mask, ds_aspects, attachment_count, values.data(), m_fbo_images))
				{
					for (auto* rtt : cleared)
					{
						if (rtt) rtt->selfread_written = 0xF;
					}
					return;
				}

				// This pass is already open, so its loads are done: clear them the old way
				for (auto* rtt : cleared)
				{
					if (rtt) rtt->clear_to_default(*m_current_command_buffer);
				}
				if (ds_aspects) ds->clear_to_default(*m_current_command_buffer);
			}
		}
	}

	// MaliSX2: a pass that never writes depth or stencil leaves the depth buffer as it was, so it
	// starts without the depth write-back at its end (the store is a full copy of the buffer out
	// of tile memory). The first draw or clear that does write ends that pass and starts the
	// normal one here, before anything is written: the open pass is recorded as the normal pass,
	// so without this check begin_renderpass would carry on in the one that does not store.
	if (m_device->get_store_op_none_support() && vk::renderpass_key_has_depth(m_current_renderpass_key))
	{
		if (!writes_depth_stencil)
		{
			vk::begin_renderpass_no_depth_store(*m_device, *m_current_command_buffer, m_current_renderpass_key, get_render_pass(),
				m_draw_fbo->value, { positionu{0u, 0u}, sizeu{m_draw_fbo->width(), m_draw_fbo->height()} });
			return;
		}

		if (vk::renderpass_skips_depth_store(*m_current_command_buffer))
		{
			vk::end_renderpass(*m_current_command_buffer);
		}
	}

	vk::begin_renderpass(
		*m_current_command_buffer,
		get_render_pass(),
		m_draw_fbo->value,
		{ positionu{0u, 0u}, sizeu{m_draw_fbo->width(), m_draw_fbo->height()} });
}

void VKGSRender::close_render_pass()
{
	vk::end_renderpass(*m_current_command_buffer);
}

VkRenderPass VKGSRender::get_render_pass()
{
	if (!m_cached_renderpass)
	{
		m_cached_renderpass = vk::get_renderpass(*m_device, m_current_renderpass_key);
	}

	return m_cached_renderpass;
}

void VKGSRender::invalidate_render_pass()
{
	// Regenerate renderpass key for the next draw call
	std::vector<u8> input_attachments{};
	if (m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING)
	{
		input_attachments = m_read_buffers;
	}

	if (const auto key = vk::get_renderpass_key(m_fbo_images, m_current_renderpass_key, input_attachments);
		key != m_current_renderpass_key)
	{
		m_current_renderpass_key = key;
		m_cached_renderpass = VK_NULL_HANDLE;
	}
}

namespace
{
	// ARMSX3 (RSXReplay.h): the per-draw dynamic state the draw path last recorded, and the command
	// buffer state epoch it was recorded under. While the epoch is unchanged no other graphics
	// pipeline has been bound and the buffer has not restarted, so the buffer still holds these
	// values and recording them again changes nothing. RSX thread only.
	struct draw_dynamic_state_shadow
	{
		// Render pass changes reset this to 0, which no command buffer epoch takes
		u64 epoch = 0;

		bool eds_valid = false;
		VkPrimitiveTopology topology{};
		VkCullModeFlags cull_mode{};
		VkFrontFace front_face{};
		VkBool32 depth_test = VK_FALSE;
		VkBool32 depth_write = VK_FALSE;
		VkCompareOp depth_compare = VK_COMPARE_OP_NEVER;

		bool line_width_valid = false;
		u32 line_width_bits = 0;

		bool blend_constants_valid = false;
		std::array<u32, 4> blend_constants_bits{};

		// Per face: write mask, compare mask, reference
		bool stencil_valid = false;
		std::array<u32, 3> stencil_front{};
		std::array<u32, 3> stencil_back{};

		// True if the state recorded under the previous epoch can be relied on; otherwise forgets it
		bool sync(u64 cb_epoch)
		{
			if (epoch == cb_epoch && cb_epoch)
			{
				return true;
			}

			*this = {};
			epoch = cb_epoch;
			return false;
		}
	};

	draw_dynamic_state_shadow s_dyn_shadow;

	bool draw_state_replay_enabled()
	{
		static const bool s_on = rsx::replay::read_switch();
		return s_on;
	}
}

void VKGSRender::set_extended_dynamic_state()
{
	// Deliberately NOT folded into update_draw_state(). That runs once per draw clause and only
	// when the render pass is (re)started, which was safe while these values were part of the
	// pipeline object -- a change to any of them produced a different pipeline. Now it does not,
	// so consecutive draws share one object and the state has to be re-issued for each of them.
	//
	// It is also why this cannot be skipped when the pipeline handle is unchanged: overlays,
	// blits and the present path bind pipelines that declare these states statically, and doing
	// so discards the dynamic values. The redundant-bind cache in command_buffer::bind_pipeline
	// then means the game's own bind is elided on the way back and never restores them.
	const VkCullModeFlags cull_mode = REGS(m_ctx)->cull_face_enabled()
		? vk::get_cull_face(REGS(m_ctx)->cull_face_mode())
		: VK_CULL_MODE_NONE;

	const VkFrontFace front_face = vk::get_front_face(REGS(m_ctx)->front_face_mode());

	// Depth write and compare op are meaningless with the test off, and decode_rsx_state left
	// both at zero in that case rather than at whatever the RSX registers happened to hold.
	// Reproduce that exactly: a driver that reads the compare op regardless of the test must see
	// the value it saw before this change.
	const bool depth_test_enabled = REGS(m_ctx)->depth_test_enabled();
	const VkBool32 depth_test = depth_test_enabled ? VK_TRUE : VK_FALSE;
	const VkBool32 depth_write = (depth_test_enabled && REGS(m_ctx)->depth_write_enabled()) ? VK_TRUE : VK_FALSE;
	const VkCompareOp depth_compare = depth_test_enabled ? vk::get_compare_func(REGS(m_ctx)->depth_func()) : VK_COMPARE_OP_NEVER;

	if (draw_state_replay_enabled()) [[unlikely]]
	{
		// RSXReplay.h: all six or none, so a recorded set is always the one the normal path records.
		// Keyed on the command buffer's state epoch, which every actual pipeline bind renews (the
		// overlay and blit binds above included), not on the pipeline handle.
		auto& shadow = s_dyn_shadow;
		if (shadow.sync(m_current_command_buffer->graphics_state_epoch()) &&
			shadow.eds_valid &&
			shadow.topology == m_current_primitive_topology &&
			shadow.cull_mode == cull_mode &&
			shadow.front_face == front_face &&
			shadow.depth_test == depth_test &&
			shadow.depth_write == depth_write &&
			shadow.depth_compare == depth_compare)
		{
			return;
		}

		shadow.eds_valid = true;
		shadow.topology = m_current_primitive_topology;
		shadow.cull_mode = cull_mode;
		shadow.front_face = front_face;
		shadow.depth_test = depth_test;
		shadow.depth_write = depth_write;
		shadow.depth_compare = depth_compare;
	}

	_vkCmdSetPrimitiveTopologyEXT(*m_current_command_buffer, m_current_primitive_topology);
	_vkCmdSetCullModeEXT(*m_current_command_buffer, cull_mode);
	_vkCmdSetFrontFaceEXT(*m_current_command_buffer, front_face);
	_vkCmdSetDepthTestEnableEXT(*m_current_command_buffer, depth_test);
	_vkCmdSetDepthWriteEnableEXT(*m_current_command_buffer, depth_write);
	_vkCmdSetDepthCompareOpEXT(*m_current_command_buffer, depth_compare);
}

void VKGSRender::update_draw_state()
{
	m_profiler.start();

	const auto& raster = m_ctx->draw_state.raster;
	const auto& depth_stencil = m_ctx->draw_state.depth_stencil;
	const auto& blend = m_ctx->draw_state.blend;

	// RSXReplay.h: a call is left out only when the command buffer already holds its exact value.
	// Compared as bits, so a NaN or a signed zero is never taken for a match it is not.
	const bool replay = draw_state_replay_enabled();
	auto& shadow = s_dyn_shadow;
	const bool shadow_valid = replay && shadow.sync(m_current_command_buffer->graphics_state_epoch());

	// Update conditional dynamic state
	if (REGS(m_ctx)->current_draw_clause.primitive >= rsx::primitive_type::points &&   // AMD/AMDVLK driver does not like it if you render points without setting line width for some reason
		REGS(m_ctx)->current_draw_clause.primitive <= rsx::primitive_type::line_strip)
	{
		const float actual_line_width =
			m_device->get_wide_lines_support() ? raster.line_width * RSX(m_ctx)->resolution_scaling_config.scale_factor() : 1.f;

		if (shadow_valid && shadow.line_width_valid && shadow.line_width_bits == std::bit_cast<u32>(actual_line_width))
		{
			// the command buffer already holds this value
		}
		else
		{
			if (replay)
			{
				shadow.line_width_valid = true;
				shadow.line_width_bits = std::bit_cast<u32>(actual_line_width);
			}

			vkCmdSetLineWidth(*m_current_command_buffer, actual_line_width);
		}
	}

	if (blend.enable_mask)
	{
		// Update blend constants
		const std::array<u32, 4> constants_bits = std::bit_cast<std::array<u32, 4>>(blend.constant_color);

		if (shadow_valid && shadow.blend_constants_valid && shadow.blend_constants_bits == constants_bits)
		{
			// the command buffer already holds this value
		}
		else
		{
			if (replay)
			{
				shadow.blend_constants_valid = true;
				shadow.blend_constants_bits = constants_bits;
			}

			vkCmdSetBlendConstants(*m_current_command_buffer, blend.constant_color.data());
		}
	}

	if (depth_stencil.stencil_test_enabled)
	{
		const bool two_sided_stencil = depth_stencil.two_sided_stencil_test_enabled;
		VkStencilFaceFlags face_flag = (two_sided_stencil) ? VK_STENCIL_FACE_FRONT_BIT : VK_STENCIL_FRONT_AND_BACK;

		// What each face holds once the calls below are made: one-sided stencil sets both faces from the front values
		const std::array<u32, 3> front = { depth_stencil.front.write_mask, depth_stencil.front.func_mask, depth_stencil.front.func_ref };
		const std::array<u32, 3> back = two_sided_stencil
			? std::array<u32, 3>{ depth_stencil.back.write_mask, depth_stencil.back.func_mask, depth_stencil.back.func_ref }
			: front;

		if (shadow_valid && shadow.stencil_valid && shadow.stencil_front == front && shadow.stencil_back == back)
		{
			// the command buffer already holds these values
		}
		else
		{
			if (replay)
			{
				shadow.stencil_valid = true;
				shadow.stencil_front = front;
				shadow.stencil_back = back;
			}

			vkCmdSetStencilWriteMask(*m_current_command_buffer, face_flag, depth_stencil.front.write_mask);
			vkCmdSetStencilCompareMask(*m_current_command_buffer, face_flag, depth_stencil.front.func_mask);
			vkCmdSetStencilReference(*m_current_command_buffer, face_flag, depth_stencil.front.func_ref);

			if (two_sided_stencil)
			{
				vkCmdSetStencilWriteMask(*m_current_command_buffer, VK_STENCIL_FACE_BACK_BIT, depth_stencil.back.write_mask);
				vkCmdSetStencilCompareMask(*m_current_command_buffer, VK_STENCIL_FACE_BACK_BIT, depth_stencil.back.func_mask);
				vkCmdSetStencilReference(*m_current_command_buffer, VK_STENCIL_FACE_BACK_BIT, depth_stencil.back.func_ref);
			}
		}
	}

	// The remaining dynamic state should only be set once and we have signals to enable/disable mid-renderpass
	if (!(m_current_command_buffer->flags & vk::command_buffer::cb_reload_dynamic_state))
	{
		// Dynamic state already set
		m_ctx->stats.setup_time += m_profiler.duration();
		return;
	}

	if (raster.poly_offset_fill_enabled)
	{
		// offset_bias is the constant factor, multiplied by the implementation factor R
		// offst_scale is the slope factor, multiplied by the triangle slope factor M
		// R is implementation dependent and has to be derived empirically for supported implementations.
		// Lucky for us, only NVIDIA currently supports fixed-point 24-bit depth buffers.

		const auto polygon_offset_scale = raster.poly_offset_scale;
		auto polygon_offset_bias = raster.poly_offset_bias;

		if (!m_draw_fbo->attachments.empty() &&
			m_draw_fbo->depth_format() == VK_FORMAT_D24_UNORM_S8_UINT &&
			is_NVIDIA(vk::get_chip_family()))
		{
			// Empirically derived to be 0.5 * (2^24 - 1) for fixed type on Pascal. The same seems to apply for other NVIDIA GPUs.
			// RSX seems to be using 2^24 - 1 instead making the biases twice as large when using fixed type Z-buffer on NVIDIA.
			// Note, that the formula for floating point is complicated, but actually works out for us.
			// Since the exponent range for a polygon is around 0, and we have 23 (+1) mantissa bits, R just works out to the same range by chance \o/.
			polygon_offset_bias *= 0.5f;
		}

		vkCmdSetDepthBias(*m_current_command_buffer, polygon_offset_bias, 0.f, polygon_offset_scale);
	}
	else
	{
		// Zero bias value - disables depth bias
		vkCmdSetDepthBias(*m_current_command_buffer, 0.f, 0.f, 0.f);
	}

	if (m_device->get_depth_bounds_support())
	{
		f32 bounds_min, bounds_max;
		if (depth_stencil.depth_bounds_test_enabled)
		{
			// Update depth bounds min/max, already saturated into the RSX depth format's range by the core
			bounds_min = depth_stencil.depth_bounds_min;
			bounds_max = depth_stencil.depth_bounds_max;
		}
		else
		{
			// Avoid special case where min=max and depth bounds (incorrectly) fails
			bounds_min = std::min(0.f, m_ctx->draw_state.viewport.z_clip_min);
			bounds_max = std::max(1.f, m_ctx->draw_state.viewport.z_clip_max);
		}

		if (!m_config.supports_extended_depth_range)
		{
			if (depth_stencil.depth_bounds_test_enabled && RSX(m_ctx)->core().graph().requires_depth_range_emulation()) [[ unlikely ]]
			{
				bounds_min = rsx::encode_emulated_depth(bounds_min);
				bounds_max = rsx::encode_emulated_depth(bounds_max);
			}

			bounds_min = std::clamp(bounds_min, 0.f, 1.f);
			bounds_max = std::clamp(bounds_max, 0.f, 1.f);
		}

		vkCmdSetDepthBounds(*m_current_command_buffer, bounds_min, bounds_max);
	}

	bind_viewport();

	m_current_command_buffer->flags &= ~vk::command_buffer::cb_reload_dynamic_state;
	m_ctx->stats.setup_time += m_profiler.duration();
}

// Profiler only: each distinct self-read (a draw sampling a still-bound target) is logged once,
// with what deciding whether it reads only the pixel it writes needs: both programs' ucode, the
// draw's shape, the viewport, and the texture/target sizes and coordinate transform. Capped, and
// reset with the profiler's own counters never, so a long run logs each shape once.
void VKGSRender::log_selfread_signature(u32 index, const vk::image_view* view)
{
	static std::unordered_set<u64> s_seen;
	if (s_seen.size() >= 256)
	{
		return;
	}

	const auto& vp = m_ctx->program.vertex_program;
	const auto& fp = m_ctx->program.fragment_program;
	const auto& clause = REGS(m_ctx)->current_draw_clause;
	const u64 vp_hash = program_hash_util::vertex_program_utils::get_vertex_program_ucode_hash(vp);
	const u64 fp_hash = program_hash_util::fragment_program_utils::get_fragment_program_ucode_hash(fp);
	const u32 count = clause.get_elements_count();
	const u64 sig = vp_hash ^ (fp_hash * 0x9E3779B97F4A7C15ull) ^ (u64{index} << 56) ^ (u64{static_cast<u8>(clause.primitive)} << 48) ^ (u64{std::min(count, 0xffffu)} << 32);
	if (!s_seen.insert(sig).second)
	{
		return;
	}

	const auto& tex = REGS(m_ctx)->fragment_textures[index];
	const auto* desc = static_cast<vk::texture_cache::sampled_image_descriptor*>(m_fs_sampler_descriptors[index].get());
	const auto& x = desc->texcoord_xform;

	std::string vp_hex, fp_hex;
	for (usz w = vp.entry * 4; w < vp.data.size() && w < vp.entry * 4 + 128; ++w)
	{
		fmt::append(vp_hex, "%08x", vp.data[w]);
	}
	if (const auto* fp_data = static_cast<const be_t<u32>*>(fp.get_data()))
	{
		for (u32 w = 0; w < fp.ucode_length / 4 && w < 256; ++w)
		{
			fmt::append(fp_hex, "%08x", u32{fp_data[w]});
		}
	}

	// The first vertices of an array draw, raw and big-endian as the guest wrote them, for every
	// attribute the vertex program reads. Enough to tell where a full-screen quad lands.
	std::string verts;
	if (clause.command == rsx::draw_command::array && !clause.is_immediate_draw)
	{
		const u32 first = clause.min_index();
		const u32 n = std::min<u32>(count, 6);
		for (u32 a = 0; a < 16; ++a)
		{
			const auto& info = REGS(m_ctx)->vertex_arrays_info[a];
			if (!(REGS(m_ctx)->vertex_attrib_input_mask() & (1u << a)) || !info.size() || !info.stride())
			{
				continue;
			}

			const u32 elem = std::min<u32>(rsx::get_vertex_type_size_on_host(info.type(), info.size()), 16);
			const u32 base = rsx::get_address(m_ctx,
				rsx::get_vertex_offset_from_base(REGS(m_ctx)->vertex_data_base_offset(), info.offset() & 0x7fffffff),
				info.offset() >> 31);
			fmt::append(verts, " a%u(t%u s%u st%u):", a, static_cast<u32>(info.type()), info.size(), info.stride());
			for (u32 v = 0; v < n; ++v)
			{
				const u32 addr = base + (first + v) * info.stride();
				if (!vm::check_addr(addr, vm::page_readable, elem))
				{
					verts += " ?";
					break;
				}
				verts += ' ';
				const u8* bytes = vm::_ptr<u8>(addr);
				for (u32 b = 0; b < elem; ++b) fmt::append(verts, "%02x", bytes[b]);
			}
		}
	}

	rsx_log.notice("SELFREAD tex%u vp=%016llx fp=%016llx prim=%u count=%u cmd=%u inline=%d ranges=%u "
		"tex=%ux%u fmt=0x%x min=%u mag=%u view=%ux%u aspect=%u xform scale=%f,%f bias=%f,%f clamp=%d "
		"clip=%ux%u vpscale=%f,%f vpoffset=%f,%f center=%u origin=%u vpflags=0x%x fpctrl=0x%x tcmask=0x%x vpout=0x%x "
		"verts=%s vp_ucode=%s fp_ucode=%s",
		index, vp_hash, fp_hash, static_cast<u32>(clause.primitive), count, static_cast<u32>(clause.command),
		clause.is_immediate_draw, clause.pass_count(),
		tex.width(), tex.height(), tex.format(), static_cast<u32>(tex.min_filter()), static_cast<u32>(tex.mag_filter()),
		view ? view->image()->width() : 0, view ? view->image()->height() : 0, view ? static_cast<u32>(view->image()->aspect()) : 0,
		x.scale[0], x.scale[1], x.bias[0], x.bias[1], x.clamp,
		REGS(m_ctx)->surface_clip_width(), REGS(m_ctx)->surface_clip_height(),
		REGS(m_ctx)->viewport_scale_x(), REGS(m_ctx)->viewport_scale_y(),
		REGS(m_ctx)->viewport_offset_x(), REGS(m_ctx)->viewport_offset_y(),
		static_cast<u32>(REGS(m_ctx)->pixel_center()), static_cast<u32>(REGS(m_ctx)->shader_window_origin()),
		vp.ctrl, fp.ctrl, fp.texcoord_control_mask, vp.output_mask,
		verts, vp_hex, fp_hex);
}

namespace vk
{
	selfread_mode_t selfread_mode()
	{
		// On by default on MaliSX2 and Adreno. ARMSX3_SELFREAD=off|elide|check in driver_env.txt overrides it.
		// Decided per device, not per process: the app can boot one game on the system driver and the
		// next on MaliSX2 without restarting, and a mode fixed at the first boot would keep it off.
		static const int s_override = []
		{
			if (const char* v = std::getenv("ARMSX3_SELFREAD"))
			{
				const std::string_view s = v;
				if (s == "off") return static_cast<int>(selfread_mode_t::off);
				if (s == "elide") return static_cast<int>(selfread_mode_t::elide);
				if (s == "check") return static_cast<int>(selfread_mode_t::check);
			}
			return -1;
		}();

		// Adreno too, on both drivers: the A/B build ran it on Adreno testers' devices half the time with
		// no glitches reported and no fps lost, and testers found that build smoother. A barrier is only
		// left out when nothing has written the channels the draw reads since the last one.
		const auto renderer = vk::get_current_renderer();
		const auto vendor = vk::get_driver_vendor();
		const bool default_on = renderer->get_malisx2() ||
			vendor == vk::driver_vendor::ADRENO || vendor == vk::driver_vendor::TURNIP;
		const selfread_mode_t mode = s_override >= 0 ? static_cast<selfread_mode_t>(s_override) :
			default_on ? selfread_mode_t::elide : selfread_mode_t::off;

		static selfread_mode_t s_logged = static_cast<selfread_mode_t>(0xff);
		if (mode != s_logged)
		{
			s_logged = mode;
			constexpr const char* names[] = { "off", "elide", "check" };
			rsx_log.notice("Self-reads of the bound colour target: %s", names[static_cast<int>(mode)]);
		}
		return mode;
	}
}

// A fragment texture that samples the colour target this draw renders to, in a way where a read at the
// shaded pixel is the same texel: one sample per pixel, nearest filtering, normalized coordinates, the
// whole surface at 1:1 with no clip or offset. Whether the shader's coordinate actually lands on the
// shaded pixel is decided per pixel in the shader (_selfread_texel).
bool VKGSRender::is_selfread_candidate(u32 index) const
{
	const auto* desc = static_cast<const vk::texture_cache::sampled_image_descriptor*>(m_fs_sampler_descriptors[index].get());
	if (!desc || !desc->is_cyclic_reference || !desc->image_handle || desc->samples != 1 ||
		desc->image_type != rsx::texture_dimension_extended::texture_dimension_2d)
	{
		return false;
	}

	const auto& x = desc->texcoord_xform;
	if (x.clamp || x.scale[0] != 1.f || x.scale[1] != 1.f || x.bias[0] != 0.f || x.bias[1] != 0.f)
	{
		return false;
	}

	const auto& tex = REGS(m_ctx)->fragment_textures[index];
	const auto min = tex.min_filter();
	if ((tex.format() & CELL_GCM_TEXTURE_UN) || tex.mag_filter() != rsx::texture_magnify_filter::nearest ||
		(min != rsx::texture_minify_filter::nearest && min != rsx::texture_minify_filter::nearest_nearest && min != rsx::texture_minify_filter::nearest_linear))
	{
		return false;
	}

	auto* image = desc->image_handle->image();
	if (!image || image->aspect() != VK_IMAGE_ASPECT_COLOR_BIT || image->samples() != 1)
	{
		return false;
	}

	const auto* rtt = vk::try_as_rtt(image);
	return rtt && rtt->matches_dimensions(static_cast<u16>(tex.width()), static_cast<u16>(tex.height()));
}

// Colour channels (VK_COLOR_COMPONENT_*) the current draw can change, over all its colour targets. A
// channel is left alone when its write mask is off, or when hardware blending keeps it (result =
// src * 0 + dst * 1, exact on every format). The single-channel formats remap the mask
// (RSXCoreRenderer), so they count as changing everything, as does programmable blending.
u8 VKGSRender::get_draw_color_write_channels() const
{
	const auto& regs = *REGS(m_ctx);
	const auto format = regs.surface_color();
	if (format == rsx::surface_color_format::b8 || format == rsx::surface_color_format::g8b8 ||
		(m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING))
	{
		return 0xF;
	}

	const auto keeps_dst = [](rsx::blend_equation eq, rsx::blend_factor src, rsx::blend_factor dst)
	{
		return src == rsx::blend_factor::zero && dst == rsx::blend_factor::one &&
			(eq == rsx::blend_equation::add || eq == rsx::blend_equation::reverse_subtract);
	};

	const bool blending = !regs.logic_op_enabled();
	const bool keeps_rgb = blending && keeps_dst(regs.blend_equation_rgb(), regs.blend_func_sfactor_rgb(), regs.blend_func_dfactor_rgb());
	const bool keeps_a = blending && keeps_dst(regs.blend_equation_a(), regs.blend_func_sfactor_a(), regs.blend_func_dfactor_a());
	const u32 blend_mask = regs.blend_enabled_mask();

	u8 channels = 0;
	for (int i = 0, count = static_cast<int>(std::max<usz>(m_draw_buffers.size(), 1)); i < count; ++i)
	{
		const bool blended = !!(blend_mask & (1u << i));
		channels |= (regs.color_mask_r(i) && !(blended && keeps_rgb) ? VK_COLOR_COMPONENT_R_BIT : 0) |
			(regs.color_mask_g(i) && !(blended && keeps_rgb) ? VK_COLOR_COMPONENT_G_BIT : 0) |
			(regs.color_mask_b(i) && !(blended && keeps_rgb) ? VK_COLOR_COMPONENT_B_BIT : 0) |
			(regs.color_mask_a(i) && !(blended && keeps_a) ? VK_COLOR_COMPONENT_A_BIT : 0);
	}

	return channels;
}

rsx::flags32_t VKGSRender::load_texture_env()
{
	// Per-draw texture cache search, surface-cache expiry tests and sampler lookup.
	// texcache_lookup's only other site is on_access_violation, which runs on guest
	// threads, so none of this draw-path work was ever attributed.
	RSX_PROF_SCOPE(texcache_lookup);

	// Load textures
	rsx::flags32_t invalidated_programs = 0;
	bool check_for_cyclic_refs = false;
	auto check_surface_cache_sampler_valid = [&](auto descriptor, const auto& tex)
	{
		if (!res()->texture_cache.test_if_descriptor_expired(*m_current_command_buffer, res()->surface_cache, descriptor, tex))
		{
			check_for_cyclic_refs |= descriptor->is_cyclic_reference;
			return true;
		}

		return false;
	};

	auto get_border_color = [&](const rsx::Texture auto& tex, bool remap_colorspace)
	{
		return m_device->get_custom_border_color_support().require_border_color_remap
			? tex.remapped_border_color(remap_colorspace)
			: rsx::decode_border_color(tex.border_color(remap_colorspace));
	};

	std::lock_guard lock(m_sampler_mutex);

	// For render_target::texture_barrier: which unit of this draw's program is looking its texture up
	const bool elide_selfreads = vk::selfread_mode() == vk::selfread_mode_t::elide;
	const u8 draw_write_channels = elide_selfreads ? get_draw_color_write_channels() : 0xF;
	vk::selfread_hint_t selfread_hint{};

	for (u32 textures_ref = m_ctx->program.fp_metadata.referenced_textures_mask, i = 0; textures_ref; textures_ref >>= 1, ++i)
	{
		vk::g_selfread_hint = nullptr;

		if (!(textures_ref & 1))
		{
			continue;
		}

		if (elide_selfreads)
		{
			const auto& ftex = REGS(m_ctx)->fragment_textures[i];
			const auto min = ftex.min_filter();
			if (ftex.enabled() && !(ftex.format() & CELL_GCM_TEXTURE_UN) &&
				ftex.get_extended_texture_dimension() == rsx::texture_dimension_extended::texture_dimension_2d &&
				ftex.mag_filter() == rsx::texture_magnify_filter::nearest &&
				(min == rsx::texture_minify_filter::nearest || min == rsx::texture_minify_filter::nearest_nearest || min == rsx::texture_minify_filter::nearest_linear))
			{
				selfread_hint =
				{
					.program = &m_ctx->program.fragment_program,
					.unit = i,
					.remap = ftex.decoded_remap(),
					.width = static_cast<u16>(ftex.width()),
					.height = static_cast<u16>(ftex.height()),
					.draw_write = draw_write_channels,
					.alpha_kill = ftex.alpha_kill_enabled()
				};
				vk::g_selfread_hint = &selfread_hint;
			}
		}

		if (!m_fs_sampler_descriptors[i])
		{
			m_fs_sampler_descriptors[i] = std::make_unique<vk::texture_cache::sampled_image_descriptor>();
		}

		auto sampler_state = static_cast<vk::texture_cache::sampled_image_descriptor*>(m_fs_sampler_descriptors[i].get());
		const auto& tex = REGS(m_ctx)->fragment_textures[i];
		const auto previous_format_class = m_fs_sampler_descriptors[i]->format_class;

		if (!m_samplers_dirty &&
			!(m_ctx->textures.fragment_textures_dirty & (1u << i)) &&
			check_surface_cache_sampler_valid(sampler_state, tex))
		{
			continue;
		}

		const bool is_sampler_dirty = !!(m_ctx->textures.fragment_textures_dirty & (1u << i));

		if (!tex.enabled())
		{
			*sampler_state = {};
			continue;
		}

		*sampler_state = res()->texture_cache.upload_texture(*m_current_command_buffer, tex, res()->surface_cache);
		if (!sampler_state->validate())
		{
			continue;
		}

		if (sampler_state->is_cyclic_reference)
		{
			check_for_cyclic_refs |= true;
		}

		if (!is_sampler_dirty)
		{
			if (sampler_state->format_class != previous_format_class)
			{
				// Host details changed but RSX is not aware
				invalidated_programs |= rsx::fragment_program_state_dirty;
			}

			if (sampler_state->format_ex)
			{
				// Nothing to change, use cached sampler
				continue;
			}
		}

		sampler_state->format_ex = tex.format_ex();

		if (sampler_state->format_ex.texel_remap_control &&
			sampler_state->image_handle &&
			sampler_state->upload_context == rsx::texture_upload_context::shader_read &&
			(m_ctx->program.fp_metadata.bx2_texture_reads_mask & (1u << i)) == 0 &&
			!g_cfg.video.disable_hardware_texel_remapping) [[ unlikely ]]
		{
			// Check if we need to override the view format
			const auto vk_format = sampler_state->image_handle->format();
			VkFormat format_override = vk_format;;
			rsx::flags32_t flags_to_erase = 0u;
			rsx::flags32_t host_flags_to_set = 0u;

			if (sampler_state->format_ex.hw_SNORM_possible())
			{
				format_override = vk::get_compatible_snorm_format(vk_format);
				flags_to_erase = rsx::texture_control_bits::SEXT_MASK;
				host_flags_to_set = rsx::RSX_HOST_FORMAT_FEATURE_SNORM;
			}
			else if (sampler_state->format_ex.hw_SRGB_possible())
			{
				format_override = vk::get_compatible_srgb_format(vk_format);
				flags_to_erase = rsx::texture_control_bits::GAMMA_CTRL_MASK;
				host_flags_to_set = rsx::RSX_HOST_FORMAT_FEATURE_SRGB;
			}

			if (format_override != VK_FORMAT_UNDEFINED && format_override != vk_format)
			{
				sampler_state->image_handle = sampler_state->image_handle->as(format_override);
				sampler_state->format_ex.texel_remap_control &= (~flags_to_erase);
				sampler_state->format_ex.host_features |= host_flags_to_set;
			}
		}

		VkFilter mag_filter;
		vk::minification_filter min_filter;
		f32 min_lod = 0.f, max_lod = 0.f;
		f32 lod_bias = 0.f;

		const u32 texture_format = sampler_state->format_ex.format();
		VkBool32 compare_enabled = VK_FALSE;
		VkCompareOp depth_compare_mode = VK_COMPARE_OP_NEVER;

		if (texture_format >= CELL_GCM_TEXTURE_DEPTH24_D8 && texture_format <= CELL_GCM_TEXTURE_DEPTH16_FLOAT)
		{
			compare_enabled = VK_TRUE;
			depth_compare_mode = vk::get_compare_func(tex.zfunc(), true);
		}

		const f32 af_level = vk::max_aniso(tex.max_aniso());
		const auto wrap_s = vk::vk_wrap_mode(tex.wrap_s());
		const auto wrap_t = vk::vk_wrap_mode(tex.wrap_t());
		const auto wrap_r = vk::vk_wrap_mode(tex.wrap_r());

		// NOTE: In vulkan, the border color can bypass the sample swizzle stage.
		// Check the device properties to determine whether to pre-swizzle the colors or not.
		const bool sext_conv_required = (sampler_state->format_ex.texel_remap_control & rsx::texture_control_bits::SEXT_MASK) != 0;
		vk::border_color_t border_color(VK_BORDER_COLOR_FLOAT_OPAQUE_BLACK);

		if (rsx::is_border_clamped_texture(tex))
		{
			auto color_value = get_border_color(tex, sext_conv_required);
			if (sampler_state->format_ex.host_snorm_format_active())
			{
				// Convert the border color in host space (2N - 1)
				// HW does the conversion in integer space as (x - 128) / 127 which introduces a biasing error.
				const float bias_v = 128.f / 255.f;
				const float scale_v = 255.f / 127.f;

				color4f scale{ 1.f }, bias{ 0.f };
				const auto snorm_mask = tex.argb_signed();
				if (snorm_mask & 1) { scale.a = scale_v; bias.a = -bias_v; }
				if (snorm_mask & 2) { scale.r = scale_v; bias.r = -bias_v; }
				if (snorm_mask & 4) { scale.g = scale_v; bias.g = -bias_v; }
				if (snorm_mask & 8) { scale.b = scale_v; bias.b = -bias_v; }
				color_value = (color_value + bias) * scale;
			}

			border_color = color_value;
		}

		// Check if non-point filtering can even be used on this format
		bool can_sample_linear;
		if (sampler_state->format_class == RSX_FORMAT_CLASS_COLOR) [[likely]]
		{
			// Most PS3-like formats can be linearly filtered without problem
			// Exclude textures that require SNORM conversion however
			can_sample_linear = !sext_conv_required;
		}
		else if (sampler_state->format_class != rsx::classify_format(texture_format) &&
			(texture_format == CELL_GCM_TEXTURE_A8R8G8B8 || texture_format == CELL_GCM_TEXTURE_D8R8G8B8))
		{
			// Depth format redirected to BGRA8 resample stage. Do not filter to avoid bits leaking
			can_sample_linear = false;
		}
		else
		{
			// Not all GPUs support linear filtering of depth formats
			const auto vk_format = sampler_state->image_handle ? sampler_state->image_handle->image()->format() :
				vk::get_compatible_sampler_format(m_device->get_formats_support(), sampler_state->external_subresource_desc.gcm_format);

			can_sample_linear = m_device->get_format_properties(vk_format).optimalTilingFeatures & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
		}

		const auto mipmap_count = tex.get_exact_mipmap_count();
		min_filter = vk::get_min_filter(tex.min_filter());

		if (can_sample_linear)
		{
			mag_filter = vk::get_mag_filter(tex.mag_filter());
		}
		else
		{
			mag_filter = VK_FILTER_NEAREST;
			min_filter.filter = VK_FILTER_NEAREST;
			min_filter.mipmap_mode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
		}

		if (min_filter.sample_mipmaps && mipmap_count > 1)
		{
			f32 actual_mipmaps;
			if (sampler_state->upload_context == rsx::texture_upload_context::shader_read)
			{
				actual_mipmaps = static_cast<f32>(mipmap_count);
			}
			else if (sampler_state->external_subresource_desc.op != rsx::deferred_request_command::nop)
			{
				actual_mipmaps = sampler_state->external_subresource_desc.exact_mip_count();
			}
			else
			{
				actual_mipmaps = 1.f;
			}

			if (actual_mipmaps > 1.f)
			{
				min_lod = tex.min_lod();
				max_lod = tex.max_lod();
				lod_bias = tex.bias();

				min_lod = std::min(min_lod, actual_mipmaps - 1.f);
				max_lod = std::min(max_lod, actual_mipmaps - 1.f);

				if (min_filter.mipmap_mode == VK_SAMPLER_MIPMAP_MODE_NEAREST)
				{
					// Round to nearest 0.5 to work around some broken games
					// Unlike openGL, sampler parameters cannot be dynamically changed on vulkan, leading to many permutations
					lod_bias = std::floor(lod_bias * 2.f + 0.5f) * 0.5f;
				}
			}
			else
			{
				min_lod = max_lod = lod_bias = 0.f;
				min_filter.mipmap_mode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
			}
		}

		if (fs_sampler_handles[i] &&
			fs_sampler_handles[i]->matches(wrap_s, wrap_t, wrap_r, false, lod_bias, af_level, min_lod, max_lod,
				min_filter.filter, mag_filter, min_filter.mipmap_mode, border_color, compare_enabled, depth_compare_mode))
		{
			continue;
		}

		fs_sampler_handles[i] = vk::get_resource_manager()->get_sampler(
			*m_device,
			fs_sampler_handles[i],
			wrap_s, wrap_t, wrap_r,
			false,
			lod_bias, af_level, min_lod, max_lod,
			min_filter.filter, mag_filter, min_filter.mipmap_mode,
			border_color, compare_enabled, depth_compare_mode);
	}

	vk::g_selfread_hint = nullptr;

	for (u32 textures_ref = m_ctx->program.vp_metadata.referenced_textures_mask, i = 0; textures_ref; textures_ref >>= 1, ++i)
	{
		if (!(textures_ref & 1))
		{
			continue;
		}

		if (!m_vs_sampler_descriptors[i])
		{
			m_vs_sampler_descriptors[i] = std::make_unique<vk::texture_cache::sampled_image_descriptor>();
		}

		auto sampler_state = static_cast<vk::texture_cache::sampled_image_descriptor*>(m_vs_sampler_descriptors[i].get());
		const auto& tex = REGS(m_ctx)->vertex_textures[i];
		const auto previous_format_class = sampler_state->format_class;

		if (!m_samplers_dirty &&
			!(m_ctx->textures.vertex_textures_dirty & (1u << i)) &&
			check_surface_cache_sampler_valid(sampler_state, tex))
		{
			continue;
		}

		const bool is_sampler_dirty = !!(m_ctx->textures.vertex_textures_dirty & (1u << i));

		if (!REGS(m_ctx)->vertex_textures[i].enabled())
		{
			*sampler_state = {};
			continue;
		}

		*sampler_state = res()->texture_cache.upload_texture(*m_current_command_buffer, tex, res()->surface_cache);
		if (!sampler_state->validate())
		{
			continue;
		}

		if (sampler_state->is_cyclic_reference || sampler_state->external_subresource_desc.do_not_cache)
		{
			check_for_cyclic_refs |= true;
		}

		if (!is_sampler_dirty)
		{
			if (sampler_state->format_class != previous_format_class)
			{
				// Host details changed but RSX is not aware
				invalidated_programs |= rsx::vertex_program_state_dirty;
			}

			if (vs_sampler_handles[i])
			{
				continue;
			}
		}

		const VkBool32 unnormalized_coords = !!(tex.format() & CELL_GCM_TEXTURE_UN);
		const auto min_lod = tex.min_lod();
		const auto max_lod = tex.max_lod();
		const auto wrap_s = vk::vk_wrap_mode(tex.wrap_s());
		const auto wrap_t = vk::vk_wrap_mode(tex.wrap_t());

		// NOTE: In vulkan, the border color can bypass the sample swizzle stage.
		// Check the device properties to determine whether to pre-swizzle the colors or not.
		const auto border_color = is_border_clamped_texture(tex)
			? vk::border_color_t(get_border_color(tex, false))
			: vk::border_color_t(VK_BORDER_COLOR_FLOAT_OPAQUE_BLACK);

		if (vs_sampler_handles[i] &&
			vs_sampler_handles[i]->matches(wrap_s, wrap_t, VK_SAMPLER_ADDRESS_MODE_REPEAT,
				unnormalized_coords, 0.f, 1.f, min_lod, max_lod, VK_FILTER_NEAREST, VK_FILTER_NEAREST, VK_SAMPLER_MIPMAP_MODE_NEAREST, border_color))
		{
			continue;
		}

		vs_sampler_handles[i] = vk::get_resource_manager()->get_sampler(
			*m_device,
			vs_sampler_handles[i],
			wrap_s, wrap_t, VK_SAMPLER_ADDRESS_MODE_REPEAT,
			unnormalized_coords,
			0.f, 1.f, min_lod, max_lod,
			VK_FILTER_NEAREST, VK_FILTER_NEAREST, VK_SAMPLER_MIPMAP_MODE_NEAREST, border_color);
	}

	vk::g_selfread_hint = nullptr;
	m_samplers_dirty.store(false);

	// Recomputed every draw: the loop above skips samplers that did not change, but what is bound can.
	m_selfread_tex_mask = 0;
	if (vk::selfread_mode() == vk::selfread_mode_t::check)
	{
		for (u32 refs = m_ctx->program.fp_metadata.referenced_textures_mask, i = 0; refs; refs >>= 1, ++i)
		{
			if ((refs & 1) && is_selfread_candidate(i))
			{
				m_selfread_tex_mask |= (1u << i);
			}
		}
	}

	if (m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_EMULATE_DEPTH_COMPARE)
	{
		// Transition our FBO to a loop-friendly format.
		// We can also convert it into an input attachment, but for now this is easier.
		auto ds = ensure(res()->surface_cache.m_bound_depth_stencil.second, "Invalid FS export configuration.");
		ds->texture_barrier(*m_current_command_buffer);

		check_for_cyclic_refs = true;
	}

	if (rsx::prof::enabled()) [[unlikely]]
	{
		// Size the self-reads (rsx_profiler.h selfread_bucket). Counted per draw, unlike the upload
		// loop above, which skips samplers that did not change.
		bool any = !!(m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_EMULATE_DEPTH_COMPARE);
		if (any) rsx::prof::g_selfread[rsx::prof::selfread_depth]++;
		for (u32 refs = m_ctx->program.fp_metadata.referenced_textures_mask, i = 0; refs; refs >>= 1, ++i)
		{
			if (!(refs & 1) || !m_fs_sampler_descriptors[i] || !m_fs_sampler_descriptors[i]->is_cyclic_reference)
			{
				continue;
			}

			any = true;
			const auto& tex = REGS(m_ctx)->fragment_textures[i];
			const auto* desc = static_cast<vk::texture_cache::sampled_image_descriptor*>(m_fs_sampler_descriptors[i].get());
			const auto* view = desc->image_handle;
			m_selfread_log_mask |= (1u << i); // logged once the draw clause has begun (end())
			if (view && view->image()->aspect() != VK_IMAGE_ASPECT_COLOR_BIT)
			{
				rsx::prof::g_selfread[rsx::prof::selfread_depth]++;
			}
			else if (tex.mag_filter() != rsx::texture_magnify_filter::nearest ||
				(tex.min_filter() != rsx::texture_minify_filter::nearest && tex.min_filter() != rsx::texture_minify_filter::nearest_nearest &&
				 tex.min_filter() != rsx::texture_minify_filter::nearest_linear))
			{
				rsx::prof::g_selfread[rsx::prof::selfread_color_filtered]++;
			}
			else if (tex.format() & CELL_GCM_TEXTURE_UN)
			{
				rsx::prof::g_selfread[rsx::prof::selfread_color_exact]++;
			}
			else
			{
				rsx::prof::g_selfread[rsx::prof::selfread_color_nearest]++;
			}
		}
		if (any) rsx::prof::g_selfread[rsx::prof::selfread_draws]++;
	}

	if (check_for_cyclic_refs)
	{
		// Regenerate renderpass key
		invalidate_render_pass();
	}

	if (m_config.supports_asynchronous_compute)
	{
		// We have to do this here, because we have to assume the CB will be dumped
		auto async_task_scheduler = g_fxo->try_get<vk::AsyncTaskScheduler>();

		if (async_task_scheduler &&
			async_task_scheduler->is_recording() &&
			!async_task_scheduler->is_host_mode())
		{
			// Sync any async scheduler tasks
			if (auto ev = async_task_scheduler->get_primary_sync_label())
			{
				ev->gpu_wait(*m_current_command_buffer, m_async_compute_dependency_info);
			}
		}
	}

	return invalidated_programs;
}

bool VKGSRender::bind_texture_env()
{
	// Sampler setup and any upload the bind forces. texcache_lookup already covers the
	// cache search itself, so nesting keeps the two separate rather than double counting.
	RSX_PROF_SCOPE(texture_upload);

	bool out_of_memory = false;

	for (u32 textures_ref = m_ctx->program.fp_metadata.referenced_textures_mask, i = 0; textures_ref; textures_ref >>= 1, ++i)
	{
		if (!(textures_ref & 1))
		{
			// Unused TIU
			continue;
		}

		if (m_fs_binding_table->ftex_location[i] == umax)
		{
			// Corrupt shader table
			break;
		}

		vk::image_view* view = nullptr;
		auto sampler_state = static_cast<vk::texture_cache::sampled_image_descriptor*>(m_fs_sampler_descriptors[i].get());

		if (REGS(m_ctx)->fragment_textures[i].enabled() &&
			sampler_state->validate())
		{
			if (view = sampler_state->image_handle; !view)
			{
				//Requires update, copy subresource
				if (!(view = res()->texture_cache.create_temporary_subresource(*m_current_command_buffer, sampler_state->external_subresource_desc)))
				{
					out_of_memory = true;
				}
			}
			else
			{
				validate_image_layout_for_read_access(*m_current_command_buffer, view, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, sampler_state, m_draw_fbo);
			}
		}

		if (view) [[likely]]
		{
			m_program->bind_uniform({ *view, *fs_sampler_handles[i] },
				vk::glsl::binding_set_index_fragment,
				m_fs_binding_table->ftex_location[i]);

			if (m_ctx->program.fragment_program.texture_state.redirected_textures & (1 << i))
			{
				// Stencil mirror required
				auto root_image = static_cast<vk::viewable_image*>(view->image());
#ifdef __APPLE__
				// A rebuilt feedback copy of a depth surface can be a colour image with no stencil; bind nothing, as for a disabled TIU
				auto stencil_view = (root_image->aspect() & VK_IMAGE_ASPECT_STENCIL_BIT)
					? root_image->get_view(rsx::default_remap_vector, VK_IMAGE_ASPECT_STENCIL_BIT)
					: vk::null_image_view(*m_current_command_buffer, vk::get_view_type(m_ctx->program.fragment_program.get_texture_dimension(i)));
#else
				auto stencil_view = root_image->get_view(rsx::default_remap_vector, VK_IMAGE_ASPECT_STENCIL_BIT);
#endif

				if (!m_stencil_mirror_sampler)
				{
					m_stencil_mirror_sampler = std::make_unique<vk::sampler>(*m_device,
						VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER,
						VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER,
						VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_BORDER,
						VK_FALSE, 0.f, 1.f, 0.f, 0.f,
						VK_FILTER_NEAREST, VK_FILTER_NEAREST, VK_SAMPLER_MIPMAP_MODE_NEAREST,
						VK_BORDER_COLOR_INT_OPAQUE_BLACK);
				}

				m_program->bind_uniform({ *stencil_view, *m_stencil_mirror_sampler },
					vk::glsl::binding_set_index_fragment,
					m_fs_binding_table->ftex_stencil_location[i]);
			}
		}
		else
		{
			const VkImageViewType view_type = vk::get_view_type(m_ctx->program.fragment_program.get_texture_dimension(i));
			const VkDescriptorImageInfoEx desc = { *vk::null_image_view(*m_current_command_buffer, view_type), vk::null_sampler() };
			m_program->bind_uniform(desc,
				vk::glsl::binding_set_index_fragment,
				m_fs_binding_table->ftex_location[i]);

			if (m_ctx->program.fragment_program.texture_state.redirected_textures & (1 << i))
			{
				m_program->bind_uniform(desc,
					vk::glsl::binding_set_index_fragment,
					m_fs_binding_table->ftex_stencil_location[i]);
			}
		}
	}

	for (u32 textures_ref = m_ctx->program.vp_metadata.referenced_textures_mask, i = 0; textures_ref; textures_ref >>= 1, ++i)
	{
		if (!(textures_ref & 1))
		{
			// Unused TIU
			continue;
		}

		if (m_vs_binding_table->vtex_location[i] == umax)
		{
			// Corrupt shader
			break;
		}

		if (!REGS(m_ctx)->vertex_textures[i].enabled())
		{
			const auto view_type = vk::get_view_type(m_ctx->program.vertex_program.get_texture_dimension(i));
			m_program->bind_uniform({ *vk::null_image_view(*m_current_command_buffer, view_type), vk::null_sampler() },
				vk::glsl::binding_set_index_vertex,
				m_vs_binding_table->vtex_location[i]);

			continue;
		}

		auto sampler_state = static_cast<vk::texture_cache::sampled_image_descriptor*>(m_vs_sampler_descriptors[i].get());
		auto image_ptr = sampler_state->image_handle;

		if (!image_ptr && sampler_state->validate())
		{
			if (!(image_ptr = res()->texture_cache.create_temporary_subresource(*m_current_command_buffer, sampler_state->external_subresource_desc)))
			{
				out_of_memory = true;
			}
		}

		if (!image_ptr)
		{
			rsx_log.error("Texture upload failed to vtexture index %d. Binding null sampler.", i);
			const auto view_type = vk::get_view_type(m_ctx->program.vertex_program.get_texture_dimension(i));

			m_program->bind_uniform({ *vk::null_image_view(*m_current_command_buffer, view_type), vk::null_sampler() },
				vk::glsl::binding_set_index_vertex,
				m_vs_binding_table->vtex_location[i]);

			continue;
		}

		validate_image_layout_for_read_access(*m_current_command_buffer, image_ptr, VK_PIPELINE_STAGE_VERTEX_SHADER_BIT, sampler_state);

		m_program->bind_uniform({ *image_ptr, *vs_sampler_handles[i] },
			vk::glsl::binding_set_index_vertex,
			m_vs_binding_table->vtex_location[i]);
	}

	if (m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_EMULATE_DEPTH_COMPARE)
	{
		auto ds = ensure(res()->surface_cache.m_bound_depth_stencil.second);
		auto view = ds->get_view(rsx::default_remap_vector, VK_IMAGE_ASPECT_DEPTH_BIT);
		m_program->bind_uniform({ *view, vk::null_sampler() }, vk::glsl::binding_set_index_fragment, m_fs_binding_table->frag_depth_input_location);
	}

	if (m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING)
	{
		ensure(m_ctx->program.fragment_program.mrt_buffers_count == m_draw_buffers.size());
		const auto remap = rsx::default_remap_vector.with_encoding(vk::VK_REMAP_IDENTITY);

		for (u32 i = 0; i < m_ctx->program.fragment_program.mrt_buffers_count; ++i)
		{
			auto viewable = static_cast<vk::viewable_image*>(m_fbo_images[m_read_buffers[i]]);
			if (viewable->current_layout != VK_IMAGE_LAYOUT_GENERAL &&
				viewable->current_layout != VK_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL_EXT)
			{
				// Renderpass key is derived from the current layout, regenerate it after the transition
				vk::as_rtt(viewable)->texture_barrier(*m_current_command_buffer);
				invalidate_render_pass();
			}

			const auto view = viewable->get_view(remap);
			m_program->bind_uniform(*view, vk::glsl::binding_set_index_fragment, m_fs_binding_table->frag_src_location[i]);
		}
	}

	return out_of_memory;
}

bool VKGSRender::bind_interpreter_texture_env()
{
	// ARMSX3: a draw that samples nothing can still get an interpreter with the texture arrays: the base
	// variant preload() registers under the key of the draw's own variant, which get() returns until
	// that variant is built. Its arrays then get the null textures below, like any slot no texture is
	// bound to. Left alone they would keep the views of an earlier draw, which may be destroyed by then,
	// or, until a draw that samples has gone through that pipeline, no descriptor at all: a null sampler,
	// which Turnip dereferences when it writes the descriptor set, and a write template of one descriptor
	// per array, which the next draw that samples fails in update_descriptor_template().
	// Contributed by k1r4ct (issue #281).
	if (m_ctx->program.fp_metadata.referenced_textures_mask == 0 &&
		!m_shader_interpreter.has_fragment_textures())
	{
		// Nothing to do
		return false;
	}

	std::array<VkDescriptorImageInfoEx, 68> texture_env;
	VkDescriptorImageInfoEx fallback =
	{
		*vk::null_image_view(*m_current_command_buffer, VK_IMAGE_VIEW_TYPE_1D),
		vk::null_sampler()
	};

	auto start = texture_env.begin();
	auto end = start;

	// Fill default values
	// 1D
	std::advance(end, 16);
	std::fill(start, end, fallback);
	// 2D
	start = end;
	fallback.imageView = vk::null_image_view(*m_current_command_buffer, VK_IMAGE_VIEW_TYPE_2D)->value;
	std::advance(end, 16);
	std::fill(start, end, fallback);
	// 3D
	start = end;
	fallback.imageView = vk::null_image_view(*m_current_command_buffer, VK_IMAGE_VIEW_TYPE_3D)->value;
	std::advance(end, 16);
	std::fill(start, end, fallback);
	// CUBE
	start = end;
	fallback.imageView = vk::null_image_view(*m_current_command_buffer, VK_IMAGE_VIEW_TYPE_CUBE)->value;
	std::advance(end, 16);
	std::fill(start, end, fallback);

	bool out_of_memory = false;

	auto decay_view_for_interpreter = [&](
		const rsx::image_section_attributes_t& attr,
		vk::texture_cache::sampled_image_descriptor* desc,
		vk::image_view* base,
		const rsx::texture_channel_remap_t& decoded_remap,
		bool is_msaa,
		bool is_redirected) -> vk::image_view*
	{
		if (!is_msaa && !is_redirected)
		{
			return base;
		}

		if (is_redirected && desc->image_type > rsx::texture_dimension_extended::texture_dimension_2d)
		{
			// Cannot handle redirect on 3D or cubemap with the interpreter.
			auto view_type = vk::get_view_type(desc->image_type);
			return vk::null_image_view(*m_current_command_buffer, view_type);
		}

		using deferred_subresource_t = vk::texture_cache::deferred_subresource;
		auto image = static_cast<vk::viewable_image*>(base->image());
		auto rtt = vk::try_as_rtt(base->image());

		if (is_msaa)
		{
			// MSAA resolve
			ensure(rtt);
			rtt->memory_barrier(*m_current_command_buffer, rsx::surface_access::transfer_read);
			image = rtt->get_surface(rsx::surface_access::transfer_read);
		}

		if (is_redirected)
		{
			// Force bitcast
			rsx::image_section_attributes_t flatten_attrs{};
			flatten_attrs.address = desc->ref_address;
			flatten_attrs.gcm_format = desc->format_ex.format();
			flatten_attrs.width = image->width();
			flatten_attrs.height = image->height();
			flatten_attrs.depth = 1;

			const coord3u flatten_rect = { 0, 0, 0, flatten_attrs.width, flatten_attrs.height, 1 };
			auto flatten_op = deferred_subresource_t::create_copy(
				image, flatten_attrs, flatten_rect, rsx::surface_transform::identity, decoded_remap, desc->is_cyclic_reference);

			ensure(desc->ref_address);
			flatten_op.cache_range = rtt
				? rtt->get_memory_range()
				: utils::address_range32::start_length(desc->ref_address, attr.pitch * attr.height);

			return res()->texture_cache.create_temporary_subresource(*m_current_command_buffer, flatten_op);
		}

		image->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
		return image->get_view(decoded_remap, base->info.subresourceRange.aspectMask);
	};

	for (u32 textures_ref = m_ctx->program.fp_metadata.referenced_textures_mask, i = 0; textures_ref; textures_ref >>= 1, ++i)
	{
		if (!(textures_ref & 1))
			continue;

		vk::image_view* view = nullptr;
		auto sampler_state = static_cast<vk::texture_cache::sampled_image_descriptor*>(m_fs_sampler_descriptors[i].get());

		auto& tex = REGS(m_ctx)->fragment_textures[i];
		if (tex.enabled() && sampler_state->validate())
		{
			if (view = sampler_state->image_handle; !view)
			{
				//Requires update, copy subresource
				if (!(view = res()->texture_cache.create_temporary_subresource(*m_current_command_buffer, sampler_state->external_subresource_desc)))
				{
					out_of_memory = true;
				}
			}
		}

		if (!view)
		{
			// OOM or disabled texture
			continue;
		}

		auto primary_view = view;

		// Flatten MSAA and DEPTH24S8 redirects
		if (view->image()->samples() > 1 || view->info.subresourceRange.aspectMask != VK_IMAGE_ASPECT_COLOR_BIT)
		{
			const auto mask = (1u << i);
			const bool is_redirected = !!(m_ctx->program.fragment_program.texture_state.redirected_textures & mask);
			const bool is_msaa = !!(m_ctx->program.fragment_program.texture_state.multisampled_textures & mask);
			if (is_redirected || is_msaa)
			{
				view = decay_view_for_interpreter(
					tex.attributes(),
					sampler_state,
					view,
					tex.decoded_remap(),
					is_msaa,
					is_redirected);

				if (!view)
				{
					// OOM
					out_of_memory = true;
					continue;
				}
			}
		}

		if (primary_view == view)
		{
			validate_image_layout_for_read_access(*m_current_command_buffer, view, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, sampler_state, m_draw_fbo);
		}

		const int offsets[] = { 0, 16, 48, 32 };
		auto& sampled_image_info = texture_env[offsets[static_cast<u32>(sampler_state->image_type)] + i];
		sampled_image_info = { *view, *fs_sampler_handles[i] };
	}

	m_shader_interpreter.update_fragment_textures(texture_env);
	return out_of_memory;
}

void VKGSRender::emit_geometry(u32 sub_index)
{
	// Vertex and index upload plus the draw itself. Without this the whole cost landed in
	// fifo_decode, which is the bucket the FIFO loop leaves active, so the first Arkham City
	// profile read 83.9% there and could not say what any of it was.
	RSX_PROF_SCOPE(vertex);

	auto &draw_call = REGS(m_ctx)->current_draw_clause;
	m_profiler.start();

	const rsx::flags32_t vertex_state_mask = rsx::vertex_base_changed | rsx::vertex_arrays_changed;
	const rsx::flags32_t state_flags = (sub_index == 0) ? rsx::vertex_arrays_changed : draw_call.execute_pipeline_dependencies(m_ctx);

	if (state_flags & rsx::vertex_arrays_changed)
	{
		RSX(m_ctx)->draw_processor()->analyse_inputs_interleaved(m_vertex_layout, m_ctx->program.vp_metadata);
	}
	else if (state_flags & rsx::vertex_base_changed)
	{
		// Rebase vertex bases instead of
		for (auto& info : m_vertex_layout.interleaved_blocks)
		{
			info->vertex_range.second = 0;
			const auto vertex_base_offset = REGS(m_ctx)->vertex_data_base_offset();
			info->real_offset_address = rsx::get_address(m_ctx, rsx::get_vertex_offset_from_base(vertex_base_offset, info->base_offset), info->memory_location);
		}
	}
	else
	{
		// Discard cached results
		for (auto& info : m_vertex_layout.interleaved_blocks)
		{
			info->vertex_range.second = 0;
		}
	}

	if ((state_flags & vertex_state_mask) && !m_vertex_layout.validate())
	{
		// No vertex inputs enabled
		// Execute remainining pipeline barriers with NOP draw
		do
		{
			draw_call.execute_pipeline_dependencies(m_ctx);
		}
		while (draw_call.next());

		draw_call.end();
		return;
	}

	// Programs data is dependent on vertex state
	auto upload_info = upload_vertex_data();
	if (!upload_info.vertex_draw_count)
	{
		// Malformed vertex setup; abort
		return;
	}

	m_ctx->stats.vertex_upload_time += m_profiler.duration();

	// Everything from here on records the draw: queries, vertex env, render pass, state and the
	// draw call itself. Charged to "Cmdbuf record" so "Vertex/index" is only the input analysis and
	// the copies, and a profile can tell the two apart.
	RSX_PROF_SCOPE(cmdbuf);

	// Faults are allowed during vertex upload. Ensure consistent CB state after uploads.
	// The slot is taken here, since that can end the open pass (a new query pool is reset outside one).
	// The query itself begins further down, next to the draw. Ending a pass ends any open query with it
	// (vk::end_renderpass), and the draw can still end one below, when it moves to another target: begun
	// here, the query was closed before the draw and reported 0 pixels, and the game left the object out
	// (Uncharted: Drake's Fortune, a piece of Drake's hair).
	//
	// Asks for the query rather than for cb_load_occluson_task alone: a query cut short by the end of a
	// pass or of a command buffer carries on in the next draw, with a slot of its own.
	u32 occlusion_id = umax;
	if (m_occlusion_query_active && !(m_current_command_buffer->flags & vk::command_buffer::cb_has_open_query))
	{
		occlusion_id = m_occlusion_query_manager->allocate_query(*m_current_command_buffer);
		if (occlusion_id == umax)
		{
			// Force flush
			rsx_log.warning("[Performance Warning] Out of free occlusion slots. Forcing hard sync.");
			RSX(m_ctx)->zcull().sync(RSX(m_ctx));

			occlusion_id = m_occlusion_query_manager->allocate_query(*m_current_command_buffer);
			if (occlusion_id == umax)
			{
				//rsx_log.error("Occlusion pool overflow");
				if (auto task = RSX(m_ctx)->zcull().get_current_query_task()) task->result = 1;
			}
		}

		// Before starting a query, we need to match RP scope (VK_1_0 rules).
		// We always want our queries to start outside a renderpass whenever possible.
		// We ignore this for performance reasons whenever possible of course and only do this for sensitive drivers.
		if (vk::use_strict_query_scopes() &&
			vk::is_renderpass_open(*m_current_command_buffer))
		{
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_rp_sites[0]++; vk::end_renderpass(*m_current_command_buffer);
		}

		m_current_command_buffer->flags &= ~vk::command_buffer::cb_load_occluson_task;
	}

	const auto begin_pending_query = [&]()
	{
		if (occlusion_id == umax)
		{
			return;
		}

		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_pass_query();

		m_occlusion_query_manager->begin_query(*m_current_command_buffer, occlusion_id);

		auto& data = m_occlusion_map[m_active_query_info->slot_index];
		data.indices.push_back(occlusion_id);
		data.set_sync_command_buffer(m_current_command_buffer);

		m_current_command_buffer->flags |= (vk::command_buffer::cb_has_occlusion_task | vk::command_buffer::cb_has_open_query);
		occlusion_id = umax;
	};

	VkDescriptorBufferViewEx persistent_buffer = m_persistent_attribute_storage ? *m_persistent_attribute_storage : *null_buffer_view;
	VkDescriptorBufferViewEx volatile_buffer = m_volatile_attribute_storage ? *m_volatile_attribute_storage : *null_buffer_view;
	bool update_descriptors = false;

	if (m_current_draw.subdraw_id == 0)
	{
		update_descriptors = true;

		// Allocate stream layout memory for this batch
		const u64 alloc_size = REGS(m_ctx)->current_draw_clause.pass_count() * 168;
		m_vertex_layout_dynamic_offset = m_vertex_layout_ring_info.alloc<8>(alloc_size);
	}
	else
	{
		// The upload above can replace a view when its data falls outside the 64M the view covers, and
		// the offsets it returns are then relative to the new view. Later ranges of a draw have to bind
		// it too, or they read through the old one: Minecraft drew map sections with the vertices of
		// other sections for single frames (RPCS3 issue 17392). Unchanged views are skipped in bind_uniform.
		update_descriptors = true;
	}

	// Update vertex fetch parameters
	update_vertex_env(sub_index, upload_info);

	if (update_descriptors)
	{
		m_program->bind_uniform(persistent_buffer, vk::glsl::binding_set_index_vertex, m_vs_binding_table->vertex_buffers_location);
		m_program->bind_uniform(volatile_buffer, vk::glsl::binding_set_index_vertex, m_vs_binding_table->vertex_buffers_location + 1);
	}

	bool reload_state = (!m_current_draw.subdraw_id++);
	vk::renderpass_op(*m_current_command_buffer, [&](const vk::command_buffer& cmd, VkRenderPass pass, VkFramebuffer fbo)
	{
		if (get_render_pass() == pass && m_draw_fbo->value == fbo)
		{
			// Nothing to do
			return;
		}

		if (pass)
		{
			// Subpass mismatch, end it before proceeding
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_rp_sites[1]++; vk::end_renderpass(cmd);
		}

		// Starting a new renderpass should clobber dynamic state
		m_current_command_buffer->flags |= vk::command_buffer::cb_reload_dynamic_state;

		// The draw state shadow treats it the same way (RSXReplay.h)
		s_dyn_shadow.epoch = 0;

		reload_state = true;
	});

	// MaliSX2 reads in rasterization order instead (the pass and pipelines carry the flag), which is
	// what this barrier stands in for; there it would be a fullscreen draw per target per draw.
	if ((m_ctx->program.fragment_program.ctrl & RSX_SHADER_CONTROL_PROGRAMMABLE_BLENDING) &&
		!m_device->get_rasterization_order_color_support())
	{
		// Subpass inter-draw dependency for input attachment reads. Preserves open renderpasses.
		for (u32 i = 0; i < m_ctx->program.fragment_program.mrt_buffers_count; ++i)
		{
			if (!m_fbo_images[i])
			{
				continue;
			}

			vk::insert_image_memory_barrier(
				*m_current_command_buffer,
				m_fbo_images[i]->value,
				m_fbo_images[i]->current_layout,
				m_fbo_images[i]->current_layout,
				VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
				VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
				VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
				VK_ACCESS_INPUT_ATTACHMENT_READ_BIT,
				{ VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
				true,
				VK_DEPENDENCY_BY_REGION_BIT
			);
		}
	}

	// Bind both pipe and descriptors in one go
	// FIXME: We only need to rebind the pipeline when reload state is set. Flags?
	m_program->bind(*m_current_command_buffer, VK_PIPELINE_BIND_POINT_GRAPHICS);

	if (m_draw_use_generic && m_generic_program)
	{
		// ARMSX3: this draw's attribute layout differs from the specialization of m_program
		// (vk_vspec.h). Same shader module with spec constants 0 and an identically defined
		// pipeline layout, so the descriptor sets and push constants bound for m_program stay valid.
		m_current_command_buffer->bind_pipeline(m_generic_program->value(), VK_PIPELINE_BIND_POINT_GRAPHICS);
	}

	if (m_device->get_extended_dynamic_state_support())
	{
		set_extended_dynamic_state();
	}

	if (reload_state)
	{
		update_draw_state();

		if (vk::use_strict_query_scopes())
		{
			// Outside the pass, which ended above
			begin_pending_query();
		}

		// Counted as a write whenever the test is on: the stencil write mask and ops are not
		// looked at, so a pass is only ever kept from storing when nothing in it can write.
		const auto* regs = REGS(m_ctx);
		begin_render_pass((regs->depth_test_enabled() && regs->depth_write_enabled()) || regs->stencil_test_enabled());

		if (m_ctx->cond_render.hw_cond_active && m_device->get_conditional_render_support())
		{
			// It is inconvenient that conditional rendering breaks other things like compute dispatch
			// TODO: If this is heavy, add refactor the resources into global and add checks around compute dispatch
			VkConditionalRenderingBeginInfoEXT info{};
			info.sType = VK_STRUCTURE_TYPE_CONDITIONAL_RENDERING_BEGIN_INFO_EXT;
			info.buffer = m_cond_render_buffer->value;

			_vkCmdBeginConditionalRenderingEXT(*m_current_command_buffer, &info);
			m_current_command_buffer->flags |= vk::command_buffer::cb_has_conditional_render;
		}
	}

	// Nothing from here to the draw ends the pass
	begin_pending_query();

	// Bind the new set of descriptors for use with this draw call
	m_ctx->stats.setup_time += m_profiler.duration();

	if (m_vspec_draw)
	{
		// ARMSX3: the vertex inputs of a program built for vertex fetch specialization (vk_vspec.h).
		// Bindings 0..15 feed the natively fetched locations, binding 16 is the zero-stride dummy.
		constexpr u32 binding_count = vk::vspec::vertex_binding_count;
		VkBuffer vin_buffers[binding_count];
		VkDeviceSize vin_offsets[binding_count];
		for (u32 i = 0; i < binding_count; ++i)
		{
			vin_buffers[i] = m_attrib_ring_info.heap->value;
			vin_offsets[i] = (i < 16 && (m_vin_native_mask & (1u << i))) ? m_vin_offsets[i] : 0;
		}
		vkCmdBindVertexBuffers(*m_current_command_buffer, 0, binding_count, vin_buffers, vin_offsets);
	}

	// The vertex shader uses the instance base as the draw parameters index
	const u32 first_instance = m_device->get_shader_draw_parameters_support() ? m_draw_parameters_index : 0;

	if (!upload_info.index_info)
	{
		if (draw_call.is_trivial_instanced_draw)
		{
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_subdraws(draw_call.pass_count());
			vkCmdDraw(*m_current_command_buffer, upload_info.vertex_draw_count, draw_call.pass_count(), 0, first_instance);
		}
		else if (draw_call.is_single_draw())
		{
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_subdraws(1);
			vkCmdDraw(*m_current_command_buffer, upload_info.vertex_draw_count, 1, 0, first_instance);
		}
		else if (m_device->get_multidraw_support())
		{
			const auto& subranges = draw_call.get_subranges();
			auto ptr = utils::bless<const VkMultiDrawInfoEXT>(&subranges.front().first);
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_subdraws(::size32(subranges));
			_vkCmdDrawMultiEXT(*m_current_command_buffer, ::size32(subranges), ptr, 1, first_instance, sizeof(rsx::draw_range_t));
		}
		else
		{
			u32 vertex_offset = 0;
			const auto& subranges = draw_call.get_subranges();
			for (const auto& range : subranges)
			{
				if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_subdraws(1);
				vkCmdDraw(*m_current_command_buffer, range.count, 1, vertex_offset, first_instance);
				vertex_offset += range.count;
			}
		}
	}
	else
	{
		const VkIndexType index_type = std::get<1>(*upload_info.index_info);
		const VkDeviceSize offset = std::get<0>(*upload_info.index_info);

		vkCmdBindIndexBuffer(*m_current_command_buffer, m_index_buffer_ring_info.heap->value, offset, index_type);

		if (draw_call.is_trivial_instanced_draw)
		{
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_subdraws(draw_call.pass_count());
			vkCmdDrawIndexed(*m_current_command_buffer, upload_info.vertex_draw_count, draw_call.pass_count(), 0, 0, first_instance);
		}
		else if (REGS(m_ctx)->current_draw_clause.is_single_draw())
		{
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_subdraws(1);
			vkCmdDrawIndexed(*m_current_command_buffer, upload_info.vertex_draw_count, 1, 0, m_vin_vertex_offset, first_instance);
		}
		else if (m_device->get_multidraw_support())
		{
			const auto& subranges = draw_call.get_subranges();
			const auto subranges_count = ::size32(subranges);
			const auto allocation_size = subranges_count * sizeof(VkMultiDrawIndexedInfoEXT);

			m_multidraw_parameters_buffer.resize(allocation_size);
			auto base_ptr = utils::bless<VkMultiDrawIndexedInfoEXT>(m_multidraw_parameters_buffer.data());

			u32 vertex_offset = 0;
			auto _ptr = base_ptr;

			for (const auto& range : subranges)
			{
				const auto count = get_index_count(draw_call.primitive, range.count);
				_ptr->firstIndex = vertex_offset;
				_ptr->indexCount = count;
				_ptr->vertexOffset = 0;

				_ptr++;
				vertex_offset += count;
			}
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_subdraws(subranges_count);
			_vkCmdDrawMultiIndexedEXT(*m_current_command_buffer, subranges_count, base_ptr, 1, first_instance, sizeof(VkMultiDrawIndexedInfoEXT), nullptr);
		}
		else
		{
			u32 vertex_offset = 0;
			const auto& subranges = draw_call.get_subranges();
			for (const auto& range : subranges)
			{
				const auto count = get_index_count(draw_call.primitive, range.count);
				if (rsx::prof::enabled()) [[unlikely]] rsx::prof::note_subdraws(1);
				vkCmdDrawIndexed(*m_current_command_buffer, count, 1, vertex_offset, 0, first_instance);
				vertex_offset += count;
			}
		}
	}

	m_draws_since_submit++;
	m_ctx->stats.draw_exec_time += m_profiler.duration();
}

void VKGSRender::begin_draw()
{
	// Everything a draw costs before geometry is emitted. The scopes it calls into nest inside
	// and are charged to themselves; draw_setup is only ever the remainder. Calling that
	// remainder "setup" hid 23 ms/frame of barriers and epilogue work behind a plausible name,
	// so every block with a body of its own now carries a scope and this keeps the leftovers.
	RSX_PROF_SCOPE(draw_setup);

	set_scissor();

	if (m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::programs))
	{
		// Shaders need to be reloaded.
		m_prev_program = m_program;
		m_program = nullptr;
	}
}

bool VKGSRender::resolve_sampler_state(rsx::flags32_t& invalidated_programs)
{
	// Draw setup that used to open end_draw(): the frame resource check and the texture
	// environment. Billed to the same draw_setup bucket as end_draw(), so the split does not
	// show in the report.
	RSX_PROF_SCOPE(draw_setup);

	// Check for frame resource status here because it is possible for an async flip to happen between begin/end
	// This runs before any texture upload of the current draw is recorded
	if (m_current_frame->flags & frame_context_state::dirty) [[unlikely]]
	{
		RSX_PROF_SCOPE(present_check);

		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_present_checks++;

		// Deliberately not draining the present queue here.
		//
		// Draining means poking a fence, and on this driver a fence poke blocks until the
		// fence signals -- vkGetFenceStatus and vkWaitForFences with a zero timeout both do,
		// measured at 17-28 ms a call and never once returning not-ready. Doing that here put
		// a full GPU sync in front of the first draw of every frame, so the CPU recorded only
		// after the GPU had finished and frame time came to GPU plus CPU rather than the
		// larger of the two: 42 ms of 27.7 GPU and 14.3 CPU, which is both of them in series.
		//
		// The pipeline is bounded at flip instead, which is the same wait moved to after this
		// frame's recording rather than before it, so the recording happens while the GPU is
		// still working.
		if (m_current_frame->swap_command_buffer) [[unlikely]]
		{
			if (!m_aux_frame_context.swap_command_buffer)
			{
				// Borrow time by using the auxilliary context
				m_aux_frame_context.grab_resources(*m_current_frame);
				m_current_frame = &m_aux_frame_context;
			}
			else
			{
				// Rotated context and the one borrow slot are both still in flight. The
				// throttle at flip is supposed to make this unreachable; if it ever is not,
				// waiting is wrong but aborting is worse.
				frame_context_cleanup(m_current_frame);
			}
		}

		ensure(!m_current_frame->swap_command_buffer);

		m_current_frame->flags &= ~frame_context_state::dirty;
	}

#if defined(__APPLE__) && defined(ARCH_ARM64)
	// At its 128 MiB ceiling a full upload ring can only swap mid-upload, and holding two gets 4 GB iPhones killed
	static u64 s_upload_ring_reclaim_frame = umax;
	if (utils::low_memory_device() && m_texture_upload_buffer_ring_info.size() >= 128 * 0x100000 &&
		m_texture_upload_buffer_ring_info.needs_room(32 * 0x100000) && s_upload_ring_reclaim_frame != vk::get_current_frame_id())
	{
		s_upload_ring_reclaim_frame = vk::get_current_frame_id();
		flush_command_queue(true);
	}
#endif

	invalidated_programs = load_texture_env();
	return true;
}

#ifdef __APPLE__
bool VKGSRender::bound_target_unwritten()
{
	// dirty() stays true until the first write after creation or re-format.
	if (auto ds = std::get<1>(res()->surface_cache.m_bound_depth_stencil); ds && ds->dirty())
	{
		return true;
	}

	for (auto& rtt : res()->surface_cache.m_bound_render_targets)
	{
		if (auto surface = std::get<1>(rtt); surface && surface->dirty())
		{
			return true;
		}
	}

	return false;
}

#endif
bool VKGSRender::end_draw()
{
	// begin_draw() carries a scope and end_draw() did not, so every per-draw cost here fell
	// through to fifo_decode -- which is the ENCLOSING scope of the whole RSX loop, not a decode
	// measurement. That is why fifo_decode read as 100% of the RSX thread while the FIFO
	// itself only accounts for a couple of milliseconds.
	RSX_PROF_SCOPE(draw_setup);

	if (m_frame_dump.active) [[unlikely]]
	{
		// ARMSX3_DUMP_DRAWS: the target as it stands before this draw
		if (const u32 draw = m_frame_dump.frame_draws + m_frame_dump.draws;
			m_frame_dump.mode == rsx::frame_dump::dump_mode::every_pass && m_draw_fbo && rsx::frame_dump::draw_wanted(draw))
		{
			const std::string why = fmt::format("before draw %u", draw);
			frame_dump_capture(why.c_str());
		}

		m_frame_dump.draws++;
	}

	// Groups changed since the last executed draw. Loading an interpreter program adds both programs.
	m_interpreter_state = m_ctx->draw_state.dirty;

	if (!load_program())
	{
		// Program is not ready, skip drawing this
#ifdef __APPLE__
		m_async_skipped_draws++;
		if (m_ctx->program.fragment_program.ucode_length <= tiny_fp_max_ucode_bytes)
		{
			m_async_skipped_tiny++;
		}

		m_async_skipped_first_write += bound_target_unwritten();

#endif
		std::this_thread::yield();
		// res()->surface_cache.on_write(); - breaks games for obvious reasons
		return false;
	}

	// Load program execution environment
	load_program_env();
	m_ctx->stats.setup_time += m_profiler.duration();

	// Apply write memory barriers
	{
		// Each write_barrier can resolve, copy or tear down the render pass, which on a tiler
		// is the most expensive thing available. Unscoped it read as flat per-draw setup cost.
		RSX_PROF_SCOPE(wr_barrier);

		// For the write-after-read ordering of elided self-reads (render_target::post_texture_barrier)
		vk::g_draw_write_channels = vk::selfread_mode() == vk::selfread_mode_t::elide ? get_draw_color_write_channels() : 0xF;

		if (auto ds = std::get<1>(res()->surface_cache.m_bound_depth_stencil))
		{
			ds->write_barrier(*m_current_command_buffer);

			if (m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::depth_cyclic_barrier) &&
				ds->current_layout != VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
			{
				// We actually need to end the subpass as a minimum. Without this, early-Z optimiazations in following draws will clobber reads from previous draws and cause flickering.
				// Since we're ending the subpass, might as well restore DCC/HiZ for extra performance
				ds->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
				ds->reset_surface_counters();

				// Regenerate render pass key
				invalidate_render_pass();
			}
		}

		for (auto &rtt : res()->surface_cache.m_bound_render_targets)
		{
			if (auto surface = std::get<1>(rtt))
			{
				surface->write_barrier(*m_current_command_buffer);
			}
		}
	}

	m_ctx->stats.setup_time += m_profiler.duration();

	// Now bind the shader resources. It is important that this takes place after the barriers so that we don't end up with stale descriptors
	for (int retry = 0; retry < 3; ++retry)
	{
		if (retry > 0 && m_samplers_dirty) [[ unlikely ]]
		{
			// Reload texture env if referenced objects were invalidated during OOM handling.
			load_texture_env();

			// NOTE: We don't want to change the program - it's too late for that now. We just need to harmonize the state.
			RSX(m_ctx)->core().refresh_program_state();
		}

		const bool out_of_memory = m_shader_interpreter.is_interpreter(m_program)
			? bind_interpreter_texture_env()
			: bind_texture_env();

		if (!out_of_memory)
		{
			break;
		}

		// Handle OOM
		if (!on_vram_exhausted(rsx::problem_severity::fatal))
		{
			// It is not possible to free memory. Just use placeholder textures. Can cause graphics glitches but shouldn't crash otherwise
			break;
		}
	}

	{
		RSX_PROF_SCOPE(tex_release);
		res()->texture_cache.release_uncached_temporary_subresources();
	}

	m_ctx->stats.textures_upload_time += m_profiler.duration();

	u32 sub_index = 0;               // RSX subdraw ID
	m_current_draw.subdraw_id = 0;   // Host subdraw ID. Invalid RSX subdraws do not increment this value

	// Scissor changes request the reload themselves when they are applied (set_scissor)
	if (m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::raster) ||
		m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::depth_stencil) ||
		m_ctx->draw_state.dirty.test(rsx::draw_state_t::group::viewport))
	{
		m_current_command_buffer->flags |= vk::command_buffer::cb_reload_dynamic_state;
	}

	auto& draw_call = REGS(m_ctx)->current_draw_clause;
	draw_call.begin();

	// Profiler only. Needs the clause's current range, which is valid from begin() on.
	for (u32 mask = std::exchange(m_selfread_log_mask, 0), i = 0; mask; mask >>= 1, ++i)
	{
		if ((mask & 1) && m_fs_sampler_descriptors[i])
		{
			log_selfread_signature(i, static_cast<vk::texture_cache::sampled_image_descriptor*>(m_fs_sampler_descriptors[i].get())->image_handle);
		}
	}
	do
	{
		emit_geometry(sub_index++);

		if (draw_call.is_trivial_instanced_draw)
		{
			// We already completed. End the draw.
			draw_call.end();
		}
	}
	while (draw_call.next());

	if (m_current_command_buffer->flags & vk::command_buffer::cb_has_conditional_render)
	{
		_vkCmdEndConditionalRenderingEXT(*m_current_command_buffer);
		m_current_command_buffer->flags &= ~(vk::command_buffer::cb_has_conditional_render);
	}

	{
		// Touches every bound surface and can queue cache invalidations, so it is per-draw
		// work in the same class as the write barriers rather than bookkeeping.
		RSX_PROF_SCOPE(rtt_write);
		res()->surface_cache.on_write(m_ctx->fb.layout.color_write_enabled, m_ctx->fb.layout.zeta_write_enabled);
	}

	if (vk::selfread_mode() == vk::selfread_mode_t::elide)
	{
		// Every draw's writes count against self-read barrier elision (render_target::texture_barrier)
		const u8 channels = get_draw_color_write_channels();
		for (auto& rtt : res()->surface_cache.m_bound_render_targets)
		{
			if (auto surface = std::get<1>(rtt))
			{
				surface->selfread_written |= channels;
			}
		}
	}

	return true;
}
