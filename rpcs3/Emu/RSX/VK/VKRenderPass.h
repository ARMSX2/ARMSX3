#pragma once

#include "VulkanAPI.h"
#include "Utilities/geometry.h"

#include <span>

namespace vk
{
	class image;
	class command_buffer;

	u64 get_renderpass_key(std::span<const vk::image* const> images, std::span<const u8> input_attachment_ids = {});
	u64 get_renderpass_key(std::span<const vk::image* const> images, u64 previous_key, std::span<const u8> input_attachment_ids = {});
	u64 get_renderpass_key(VkFormat surface_format, u8 color_attachment_count = 1, u8 sample_count = 1);
	u64 get_renderpass_key(VkFormat color_format, VkFormat depth_format, u8 color_attachment_count = 1, u8 sample_count = 1);
	u64 get_renderpass_key_no_attachments(u8 sample_count);
	VkRenderPass get_renderpass(VkDevice dev, u64 renderpass_key);

	bool renderpass_has_input_attachments(u64 renderpass_key);
	bool renderpass_has_no_attachments(u64 renderpass_key);

	// Decode part of the renderpass key and return only format information bits
	u64 get_renderpass_format_key(u64 renderpass_key);

	void clear_renderpass_cache(VkDevice dev);

	// Renderpass scope management helpers.
	// NOTE: These are not thread safe by design.
	void begin_renderpass(VkDevice dev, const vk::command_buffer& cmd, u64 renderpass_key, VkFramebuffer target, const coordu& framebuffer_region);
	void begin_renderpass(const vk::command_buffer& cmd, VkRenderPass pass, VkFramebuffer target, const coordu& framebuffer_region);

	// Begins renderpass_key's pass with the given attachments cleared on load instead of loaded,
	// recorded as `pass` so the draws that follow carry on inside it. Returns false, and does
	// nothing, when that pass is already open on target: then the clear has to be done in place.
	// clear_values and attachments are indexed by attachment, colour attachments first and depth/stencil last.
	bool begin_renderpass_cleared(VkDevice dev, const vk::command_buffer& cmd, u64 renderpass_key, VkRenderPass pass, VkFramebuffer target,
		const coordu& framebuffer_region, u32 color_clear_mask, VkImageAspectFlags ds_clear_aspects, u32 clear_value_count, const VkClearValue* clear_values,
		std::span<vk::image* const> attachments);
	void end_renderpass(const vk::command_buffer& cmd);
	bool is_renderpass_open(const vk::command_buffer& cmd);

	// The serial of the pass instance open on cmd (0 if none); began_cleared says whether it started by
	// clearing attachments.
	u64 get_open_renderpass_serial(const vk::command_buffer& cmd, bool& began_cleared);
	// The serial the next pass instance to begin will get
	u64 get_next_renderpass_serial();

	// Deferred default clears of new render targets (VKRenderTargets.cpp, render_target::clear_pending)
	bool has_pending_clears();
	void do_pending_clears(const vk::command_buffer& cmd);

	// MaliSX2: begins `pass` with depth/stencil not written back at its end. Only for a pass whose draws
	// write no depth or stencil: a draw or clear that does ends it first (renderpass_skips_depth_store).
	void begin_renderpass_no_depth_store(VkDevice dev, const vk::command_buffer& cmd, u64 renderpass_key, VkRenderPass pass, VkFramebuffer target,
		const coordu& framebuffer_region);
	bool renderpass_skips_depth_store(const vk::command_buffer& cmd);
	bool renderpass_key_has_depth(u64 renderpass_key);

	// The framebuffer of the pass open on this command buffer, VK_NULL_HANDLE when none is open
	VkFramebuffer get_open_renderpass_framebuffer(const vk::command_buffer& cmd);

	using renderpass_op_callback_t = std::function<void(const vk::command_buffer&, VkRenderPass, VkFramebuffer)>;
	void renderpass_op(const vk::command_buffer& cmd, const renderpass_op_callback_t& op);
}
