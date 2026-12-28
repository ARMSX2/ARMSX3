#include "stdafx.h"
#include "Emu/RSX/rsx_profiler.h"

#include "Utilities/mutex.h"
#include "VKRenderPass.h"
#include "VKHelpers.h"
#include "vkutils/image.h"
#include "vkutils/barriers.h"
#include "vkutils/gpu_timer.h"

#include "Emu/RSX/Common/unordered_map.hpp"

namespace vk
{
	struct active_renderpass_info_t
	{
		VkRenderPass pass = VK_NULL_HANDLE;
		VkFramebuffer fbo = VK_NULL_HANDLE;
		u64 serial = 0;        // which pass instance this is (g_renderpass_serial)
		bool cleared = false;  // it began by clearing attachments
		bool depth_no_store = false; // depth/stencil is not written back at its end
	};

	atomic_t<u64> g_cached_renderpass_key = 0;
	VkRenderPass  g_cached_renderpass = VK_NULL_HANDLE;
	rsx::unordered_map<VkCommandBuffer, active_renderpass_info_t>  g_current_renderpass;

	// Counts pass instances begun on any command buffer, so state can be tied to the one instance it holds for
	u64 g_renderpass_serial = 0;

	shared_mutex g_renderpass_cache_mutex;
	rsx::unordered_map<u64, VkRenderPass> g_renderpass_cache;

	// Key structure
	// 0-7 color_format
	// 8-15 depth_format
	// 16-21 sample_counts
	// 22-36 current layouts
	// 37-41 input attachments
	// 42-46 colour attachments cleared on load
	// 47 depth cleared on load
	// 48 stencil cleared on load
	// 49 depth/stencil not written back
	// 50-57 input attachment source index. slot ^ input index, identity encodes as 0 (upstream has it at 42)
	// 58-59 reserved
	// 60-63 flags. Allocated from bit 63 downwards.
	// NOTE: Keys are persisted in the pipeline cache. Existing fields must not move.
	//
	// The cleared-on-load bits are only ever set by begin_renderpass_cleared, for the pass it
	// begins. No pipeline or framebuffer is keyed on them: a pass that differs only in load ops is
	// compatible with the one that loads (Vulkan spec, render pass compatibility), so everything
	// built for the loading pass works inside it, and keys read back from the pipeline cache have
	// them clear.
	union renderpass_key_blob
	{
	private:
		enum RpImageLayout : u64
		{
			RP_IMAGE_LAYOUT_UNDEFINED = 0,
			RP_IMAGE_LAYOUT_GENERAL = 1,
			RP_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL = 2,
			RP_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL = 3,
			RP_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL = 4,
			RP_IMAGE_LAYOUT_UNUSED = 5,
		};

		// Low bit of each 3-bit field in layout_blob
		static constexpr u64 layout_field_lsb_mask = 0b001'001'001'001'001;

		// Internal utils
		static u64 encode_layout(VkImageLayout layout)
		{
			switch (+layout)
			{
			case VK_IMAGE_LAYOUT_GENERAL:
			case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL:
			case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL:
				return static_cast<u64>(layout);
			case VK_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL_EXT:
				return static_cast<u64>(RP_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL);
			default:
				fmt::throw_exception("Unsupported layout 0x%llx here", static_cast<usz>(layout));
			}
		}

		static VkImageLayout decode_layout(u64 encoded)
		{
			switch (encoded)
			{
			case RP_IMAGE_LAYOUT_GENERAL:
			case RP_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL:
			case RP_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL:
				return static_cast<VkImageLayout>(encoded);
			case RP_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL:
			{
				// A renderpass_key can outlive the device that produced it. pipeline_props --
				// this key included -- is written to the on-disk shader cache verbatim and
				// replayed on the next run, and on Android the driver underneath can change
				// between those two runs with two taps (adrenotools).
				// VK_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL_EXT is not a valid
				// VkImageLayout unless VK_EXT_attachment_feedback_loop_layout was enabled on
				// THIS device, so a key written where it was enabled would otherwise build a
				// render pass out of an enum this driver never agreed to. Observed on an
				// Adreno 830: Turnip exposes the extension, the stock Qualcomm blob does not,
				// and vkCreateRenderPass returned VK_SUCCESS for every invalid description.
				//
				// GENERAL is the exact fallback texture_barrier() picks on a device without the
				// extension (VKRenderTargets.cpp), so this reproduces the pass a native run
				// would have built. The entry stays dead either way -- renderpass_key is part of
				// pipeline_key, so it cannot match a live key on this device -- this only keeps
				// the invalid enum out of the driver.
				//
				// Clamped HERE because this is the single decode path: get_image_layouts()
				// (color + depth) and get_input_attachments() (VkAttachmentReference::layout,
				// VUID-VkAttachmentReference-attachmentFeedbackLoopLayout-07311) both route
				// through it, so the two consumers cannot diverge later. It runs only on a
				// g_renderpass_cache MISS, a few times per session, never per draw.
				const auto* pdev = vk::get_current_renderer();
				return (pdev && !pdev->get_framebuffer_loops_support())
					? VK_IMAGE_LAYOUT_GENERAL
					: VK_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL_EXT;
			}
			case RP_IMAGE_LAYOUT_UNUSED:
				return VK_IMAGE_LAYOUT_UNDEFINED;
			default:
				fmt::throw_exception("Unsupported layout encoding 0x%llx here", encoded);
			}
		}

	public:
		// Flags relative to the flags field
		enum : u64
		{
			flag_no_attachments = (1ull << 3), // Bit 63. Renderpass has no attachments
		};

		u64 encoded;

		struct
		{
			u64 color_format  : 8;
			u64 depth_format  : 8;
			u64 sample_count  : 6;
			u64 layout_blob   : 15;
			u64 input_attachments_mask : 5;
			u64 color_clear_mask : 5;
			u64 depth_clear   : 1;
			u64 stencil_clear : 1;
			u64 depth_no_store : 1;  // begin variant: depth/stencil not written back (MaliSX2)
			u64 input_attachments_lookup : 8;  // Redirection table for blank slots
			u64 reserved      : 2;
			u64 flags         : 4;
		};

		renderpass_key_blob(u64 encoded_) : encoded(encoded_)
		{}

		// Encoders
		inline void set_layout(u32 index, VkImageLayout layout)
		{
			switch (+layout)
			{
			case VK_IMAGE_LAYOUT_ATTACHMENT_FEEDBACK_LOOP_OPTIMAL_EXT:
			case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL:
			case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL:
			case VK_IMAGE_LAYOUT_GENERAL:
				layout_blob |= encode_layout(layout) << (index * 3);
				break;
			default:
				fmt::throw_exception("Unsupported image layout 0x%x", static_cast<u32>(layout));
			}
		}

		inline void set_unused(u32 index)
		{
			layout_blob |= static_cast<u64>(RP_IMAGE_LAYOUT_UNUSED) << (index * 3);
		}

		inline void set_input_attachment(u32 index, u32 source)
		{
			ensure(index < 4 && source < 4);
			input_attachments_mask |= (1ull << index);
			input_attachments_lookup |= static_cast<u64>(source ^ index) << (index * 2);
		}

		inline void set_format(VkFormat format)
		{
			switch (format)
			{
			case VK_FORMAT_D16_UNORM:
			case VK_FORMAT_D32_SFLOAT:
			case VK_FORMAT_D24_UNORM_S8_UINT:
			case VK_FORMAT_D32_SFLOAT_S8_UINT:
				depth_format = static_cast<u64>(format);
				break;
			default:
				color_format = static_cast<u64>(format);
				break;
			}
		}

		// Decoders
		inline VkSampleCountFlagBits get_sample_count() const
		{
			return static_cast<VkSampleCountFlagBits>(sample_count);
		}

		inline VkFormat get_color_format() const
		{
			return static_cast<VkFormat>(color_format);
		}

		inline VkFormat get_depth_format() const
		{
			return static_cast<VkFormat>(depth_format);
		}

		std::vector<VkAttachmentReference> get_input_attachments() const
		{
			if (input_attachments_mask == 0) [[likely]]
			{
				return {};
			}

			const auto layouts = get_image_layouts();
			std::vector<VkAttachmentReference> result;

			for (u32 i = 0; i < 4; ++i)
			{
				if (!(input_attachments_mask & (1ull << i)))
				{
					continue;
				}

				if (!input_attachments_lookup) [[ likely ]]
				{
					result.push_back({ i, layouts[i] });
					continue;
				}

				const u32 source_id = i ^ ((input_attachments_lookup >> (i * 2)) & 0x3);
				ensure(layouts[source_id] != VK_IMAGE_LAYOUT_UNDEFINED);

				// Sparse slots are skipped in the attachment reference
				const u64 blanks_below = get_blank_layouts() & ((1ull << (source_id * 3)) - 1);
				const u32 attachment_index = source_id - static_cast<u32>(std::popcount(blanks_below & layout_field_lsb_mask));
				result.push_back({ attachment_index, layouts[source_id] });
			}

			return result;
		}

		std::vector<VkImageLayout> get_image_layouts() const
		{
			std::vector<VkImageLayout> result;

			for (u32 i = 0, layout_offset = 0; i < 5; ++i, layout_offset += 3)
			{
				if (const auto layout_encoding = (layout_blob >> layout_offset) & 0x7)
				{
					result.push_back(decode_layout(layout_encoding));
				}
				else
				{
					break;
				}
			}

			return result;
		}

		inline bool has_no_attachments() const
		{
			return !!(flags & flag_no_attachments);
		}

		inline u64 get_blank_layouts() const
		{
			// Bit-twiddling to encode all blank slots with RP_IMAGE_LAYOUT_UNUSED
			const u64 blob = layout_blob;
			const u64 blanks = blob & ~(blob >> 1) & (blob >> 2) & layout_field_lsb_mask;
			return blanks * RP_IMAGE_LAYOUT_UNUSED;
		}
	};

	static_assert(sizeof(renderpass_key_blob) == sizeof(u64));

	u64 get_renderpass_key(std::span<const vk::image* const> images, std::span<const u8> input_attachment_sources)
	{
		// Use get_renderpass_key_no_attachments for passes without attachments
		ensure(!images.empty());

		renderpass_key_blob key(0);

		for (u32 i = 0; i < ::size32(images); ++i)
		{
			const auto& surface = images[i];
			if (!surface)
			{
				key.set_unused(i);
				continue;
			}

			key.set_format(surface->format());
			key.set_layout(i, surface->current_layout);
			key.sample_count = surface->samples();
		}

		for (u32 i = 0; i < ::size32(input_attachment_sources); ++i)
		{
			key.set_input_attachment(i, input_attachment_sources[i]);
		}

		return key.encoded;
	}

	u64 get_renderpass_key(std::span<const vk::image* const> images, u64 previous_key, std::span<const u8> input_attachment_sources)
	{
		// Partial update; assumes compatible renderpass keys
		renderpass_key_blob key(previous_key);
		key.layout_blob = 0;
		key.input_attachments_mask = 0;
		key.input_attachments_lookup = 0;

		for (u32 i = 0; i < ::size32(images); ++i)
		{
			if (!images[i])
			{
				key.set_unused(i);
				continue;
			}

			key.set_layout(i, images[i]->current_layout);
		}

		for (u32 i = 0; i < ::size32(input_attachment_sources); ++i)
		{
			key.set_input_attachment(i, input_attachment_sources[i]);
		}

		return key.encoded;
	}

	u64 get_renderpass_key(VkFormat surface_format, u8 color_attachment_count, u8 sample_count)
	{
		renderpass_key_blob key(0);
		key.sample_count = sample_count;

		switch (surface_format)
		{
		case VK_FORMAT_D16_UNORM:
		case VK_FORMAT_D32_SFLOAT:
		case VK_FORMAT_D24_UNORM_S8_UINT:
		case VK_FORMAT_D32_SFLOAT_S8_UINT:
			key.depth_format = static_cast<u64>(surface_format);
			key.layout_blob = static_cast<u64>(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
			break;
		default:
			key.color_format = static_cast<u64>(surface_format);
			for (u8 i = 0; i < color_attachment_count; ++i)
			{
				key.set_layout(i, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
			}
			break;
		}

		return key.encoded;
	}

	u64 get_renderpass_key(VkFormat color_format, VkFormat depth_format, u8 color_attachment_count, u8 sample_count)
	{
		renderpass_key_blob key(0);
		key.sample_count = sample_count;

		u32 image_index = 0;
		if (color_format != VK_FORMAT_UNDEFINED)
		{
			key.set_format(color_format);
			for (u8 i = 0; i < color_attachment_count; ++i)
			{
				key.set_layout(image_index++, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
			}
		}

		if (depth_format != VK_FORMAT_UNDEFINED)
		{
			key.set_format(depth_format);
			key.set_layout(image_index++, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
		}

		return key.encoded;
	}

	u64 get_renderpass_key_no_attachments(u8 sample_count)
	{
		renderpass_key_blob key(0);
		key.sample_count = sample_count;
		key.flags = renderpass_key_blob::flag_no_attachments;
		return key.encoded;
	}

	VkRenderPass get_renderpass(VkDevice dev, u64 renderpass_key)
	{
		// 99.999% of checks will go through this block once on-disk shader cache has loaded
		{
			reader_lock lock(g_renderpass_cache_mutex);

			auto found = g_renderpass_cache.find(renderpass_key);
			if (found != g_renderpass_cache.end())
			{
				return found->second;
			}
		}

		std::lock_guard lock(g_renderpass_cache_mutex);

		// Check again
		auto found = g_renderpass_cache.find(renderpass_key);
		if (found != g_renderpass_cache.end())
		{
			return found->second;
		}

		// Decode
		renderpass_key_blob key(renderpass_key);
		VkSampleCountFlagBits samples = static_cast<VkSampleCountFlagBits>(key.sample_count);
		std::vector<VkImageLayout> rtv_layouts;
		VkImageLayout dsv_layout = VK_IMAGE_LAYOUT_UNDEFINED;

		VkFormat color_format = static_cast<VkFormat>(key.color_format);
		VkFormat depth_format = static_cast<VkFormat>(key.depth_format);

		if (key.has_no_attachments())
		{
			// Raster-only pass. Only the sample count is meaningful, the rest decodes to an empty subpass.
			ensure(!color_format && !depth_format && !key.layout_blob && !key.input_attachments_mask);
		}

		std::vector<VkAttachmentDescription> attachments = {};
		std::vector<VkAttachmentReference> attachment_references;

		rtv_layouts = key.get_image_layouts();
		if (depth_format)
		{
			dsv_layout = rtv_layouts.back();
			rtv_layouts.pop_back();
		}

		u32 attachment_count = 0;
		for (const auto &layout : rtv_layouts)
		{
			if (layout == VK_IMAGE_LAYOUT_UNDEFINED)
			{
				// Blank slot
				attachment_references.push_back({ VK_ATTACHMENT_UNUSED, VK_IMAGE_LAYOUT_UNDEFINED });
				continue;
			}

			const bool clear_on_load = !!(key.color_clear_mask & (1u << attachment_count));

			VkAttachmentDescription color_attachment_description = {};
			color_attachment_description.format = color_format;
			color_attachment_description.samples = samples;
			color_attachment_description.loadOp = clear_on_load ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD;
			color_attachment_description.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
			color_attachment_description.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
			color_attachment_description.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
			color_attachment_description.initialLayout = layout;
			color_attachment_description.finalLayout = layout;

			attachments.push_back(std::move(color_attachment_description));
			attachment_references.push_back({ attachment_count++, layout });
		}

		if (depth_format)
		{
			VkAttachmentDescription depth_attachment_description = {};
			depth_attachment_description.format = depth_format;
			depth_attachment_description.samples = samples;
			depth_attachment_description.loadOp = key.depth_clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD;
			depth_attachment_description.storeOp = key.depth_no_store ? VK_ATTACHMENT_STORE_OP_NONE_EXT : VK_ATTACHMENT_STORE_OP_STORE;
			depth_attachment_description.stencilLoadOp = key.stencil_clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD;
			depth_attachment_description.stencilStoreOp = key.depth_no_store ? VK_ATTACHMENT_STORE_OP_NONE_EXT : VK_ATTACHMENT_STORE_OP_STORE;
			depth_attachment_description.initialLayout = dsv_layout;
			depth_attachment_description.finalLayout = dsv_layout;
			attachments.push_back(std::move(depth_attachment_description));

			attachment_references.push_back({ attachment_count, dsv_layout });
		}

		VkSubpassDescription subpass = {};
		subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
		subpass.colorAttachmentCount = ::size32(rtv_layouts);
		subpass.pColorAttachments = rtv_layouts.empty() ? nullptr : attachment_references.data();
		subpass.pDepthStencilAttachment = depth_format? &attachment_references.back() : nullptr;

		// MaliSX2 (see device.h). Every subpass dependency here, self-dependencies included, is
		// turned by Mesa's render pass layer into a fragment-to-fragment barrier recorded BEFORE
		// the pass begins, so on MaliSX2 each pass waited for every earlier pass's fragment work.
		// The wide one below exists only for barriers inside a pass, and on Android the only one
		// left is programmable blending's, which has its own dependency, or with ordered reads no
		// barrier at all. ARMSX2 declares none on MaliSX2 either.
		const auto* render_dev = vk::get_current_renderer();
		const bool malisx2 = render_dev && render_dev->get_malisx2();
		const bool ordered_reads = render_dev && render_dev->get_rasterization_order_color_support();

		rsx::simple_array<VkSubpassDependency> subpass_dependencies;
		const auto input_attachments = key.get_input_attachments();
		if (!input_attachments.empty() && ordered_reads)
		{
			// Programmable blending reads its targets in rasterization order (the pipelines carry
			// the matching flag, VKPipelineCompiler.cpp), so no barrier is recorded between its
			// draws and no dependency is needed for one.
			subpass.inputAttachmentCount = ::size32(input_attachments);
			subpass.pInputAttachments = input_attachments.data();
			subpass.flags |= VK_SUBPASS_DESCRIPTION_RASTERIZATION_ORDER_ATTACHMENT_COLOR_ACCESS_BIT_EXT;
		}
		else if (!input_attachments.empty())
		{
			subpass.inputAttachmentCount = ::size32(input_attachments);
			subpass.pInputAttachments = input_attachments.data();

			subpass_dependencies.push_back({
				.srcSubpass = 0,
				.dstSubpass = 0,
				.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
				.dstStageMask = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
				.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
				.dstAccessMask = VK_ACCESS_INPUT_ATTACHMENT_READ_BIT,
				.dependencyFlags = VK_DEPENDENCY_BY_REGION_BIT
			});
		}

		// A self-dependency, so a barrier may be issued INSIDE the pass for the feedback case:
		// an attachment sampled while it is still bound.
		//
		// Vulkan forbids vkCmdPipelineBarrier inside a render pass unless the subpass declares
		// a dependency on itself, and this cache declared none at all. The only legal option
		// was therefore to end the pass, which is exactly what insert_texture_barrier did, 20
		// to 23 times per frame in Arkham City out of roughly 83 passes. On a tiled GPU every
		// one of those is a tile store and a reload of the whole attachment.
		//
		// Framebuffer-local stages only. VK_DEPENDENCY_BY_REGION_BIT is what makes the
		// dependency tile-local rather than a full pipeline flush, and it requires every stage
		// named here to be framebuffer-space, which rules out the vertex stage.
		VkSubpassDependency self_dependency = {};
		self_dependency.srcSubpass = 0;
		self_dependency.dstSubpass = 0;
		self_dependency.srcStageMask =
			VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
			VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT |
			VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
		self_dependency.dstStageMask =
			VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT |
			VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
			VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT |
			VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
		self_dependency.srcAccessMask =
			VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT |
			VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
		self_dependency.dstAccessMask =
			VK_ACCESS_SHADER_READ_BIT |
			VK_ACCESS_INPUT_ATTACHMENT_READ_BIT |
			VK_ACCESS_COLOR_ATTACHMENT_READ_BIT |
			VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT;
		self_dependency.dependencyFlags = VK_DEPENDENCY_BY_REGION_BIT;

		// Upstream added subpass_dependencies above and its own narrower entry for programmable
		// blending (colour write -> input attachment read). Ours is the wider feedback case and
		// also covers depth and plain shader reads, so both go in rather than one being assumed
		// to subsume the other. Two self-dependencies on subpass 0 are legal.
		if (!malisx2)
		{
			subpass_dependencies.push_back(self_dependency);
		}

		VkRenderPassCreateInfo rp_info = {};
		rp_info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
		rp_info.attachmentCount = ::size32(attachments);
		rp_info.pAttachments = attachments.data();
		rp_info.subpassCount = 1;
		rp_info.pSubpasses = &subpass;
		rp_info.dependencyCount = subpass_dependencies.size();
		rp_info.pDependencies = subpass_dependencies.data();

		VkRenderPass result;
		CHECK_RESULT(vkCreateRenderPass(dev, &rp_info, NULL, &result));

		g_renderpass_cache[renderpass_key] = result;
		return result;
	}

	bool renderpass_has_input_attachments(u64 renderpass_key)
	{
		renderpass_key_blob key(renderpass_key);
		return key.input_attachments_mask != 0u;
	}

	bool renderpass_has_no_attachments(u64 renderpass_key)
	{
		renderpass_key_blob key(renderpass_key);
		return key.has_no_attachments();
	}

	u64 get_renderpass_format_key(u64 renderpass_key)
	{
		renderpass_key_blob key(renderpass_key);
		key.layout_blob = key.get_blank_layouts();
		key.input_attachments_mask = 0;
		key.input_attachments_lookup = 0;
		return key.encoded;
	}

	void clear_renderpass_cache(VkDevice dev)
	{
		// Wipe current status
		g_cached_renderpass_key = 0;
		g_cached_renderpass = VK_NULL_HANDLE;
		g_current_renderpass.clear();

		// Destroy cache
		for (const auto &renderpass : g_renderpass_cache)
		{
			vkDestroyRenderPass(dev, renderpass.second, nullptr);
		}

		g_renderpass_cache.clear();
	}

	// Begins begin_pass and records it as `pass`, which is the same pass or one it is compatible
	// with, so the callers that compare against the open pass see the one they bound.
	static void begin_renderpass_instance(const vk::command_buffer& cmd, active_renderpass_info_t& renderpass_info,
		VkRenderPass pass, VkRenderPass begin_pass, VkFramebuffer target, const coordu& framebuffer_region,
		u32 clear_value_count, const VkClearValue* clear_values)
	{
		if (renderpass_info.pass != VK_NULL_HANDLE)
		{
			end_renderpass(cmd);
		}

		// A pass that did not take the deferred clears (VKGSRender::begin_render_pass) gets them done
		// here first, outside any pass, as they were before they were deferred
		if (has_pending_clears()) [[unlikely]]
		{
			do_pending_clears(cmd);
		}

		VkRenderPassBeginInfo rp_begin = {};
		rp_begin.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
		rp_begin.renderPass = begin_pass;
		rp_begin.framebuffer = target;
		rp_begin.renderArea.offset.x = static_cast<s32>(framebuffer_region.x);
		rp_begin.renderArea.offset.y = static_cast<s32>(framebuffer_region.y);
		rp_begin.renderArea.extent.width = framebuffer_region.width;
		rp_begin.renderArea.extent.height = framebuffer_region.height;
		rp_begin.clearValueCount = clear_value_count;
		rp_begin.pClearValues = clear_values;

		// Counted here, at the only place a pass actually starts. Counting calls to the
		// wrapper instead gave about 1900 per frame, because it early-outs when the same
		// pass and framebuffer are already bound, and almost every call takes that path.
		if (rsx::prof::enabled()) [[unlikely]]
		{
			rsx::prof::g_render_passes++;
			rsx::prof::g_pass_ordinal++;

			if (rsx::prof::g_pass_ordinal < rsx::prof::pass_slot_count)
			{
				rsx::prof::g_pass_width[rsx::prof::g_pass_ordinal] = static_cast<u16>(framebuffer_region.width);
				rsx::prof::g_pass_height[rsx::prof::g_pass_ordinal] = static_cast<u16>(framebuffer_region.height);
			}
		}

		// The draw region was declared and never recorded anywhere, so the one figure that
		// says how much of the GPU is actually drawing the game has been missing while
		// everything else about the GPU was measured.
		//
		// Timed from outside the pass on both ends deliberately. On a tiler the load at the
		// start and the store at the end are the expensive part, and a timestamp placed
		// inside the pass would exclude exactly the cost worth knowing about.
		vk::get_gpu_timer().begin(cmd, vk::gpu_timer::region::draw);

		vkCmdBeginRenderPass(cmd, &rp_begin, VK_SUBPASS_CONTENTS_INLINE);
		renderpass_info = { pass, target, ++g_renderpass_serial, clear_value_count != 0 };
	}

	void begin_renderpass(const vk::command_buffer& cmd, VkRenderPass pass, VkFramebuffer target, const coordu& framebuffer_region)
	{
		auto& renderpass_info = g_current_renderpass[cmd];
		if (renderpass_info.pass == pass && renderpass_info.fbo == target)
		{
			return;
		}

		begin_renderpass_instance(cmd, renderpass_info, pass, pass, target, framebuffer_region, 0, nullptr);
	}

	bool begin_renderpass_cleared(VkDevice dev, const vk::command_buffer& cmd, u64 renderpass_key, VkRenderPass pass, VkFramebuffer target,
		const coordu& framebuffer_region, u32 color_clear_mask, VkImageAspectFlags ds_clear_aspects, u32 clear_value_count, const VkClearValue* clear_values,
		std::span<vk::image* const> attachments)
	{
		auto& renderpass_info = g_current_renderpass[cmd];
		if (renderpass_info.pass == pass && renderpass_info.fbo == target)
		{
			// Already inside this pass: its loads happened at its start, so the clear has to be done in place.
			return false;
		}

		// The clear is a write at the start of the pass, and these passes declare no dependency on the
		// ones before them, so nothing orders it after an earlier pass's store to the same image. On
		// Turnip that store can land after the clear: Batman: Arkham City draws its sky probe into the
		// corner of the depth buffer, clears the whole buffer on load two passes later, and the probe's
		// depth came back, leaving a dark unfogged block on screen. Clearing in place loads first, which
		// kept the order by luck. Write after write, so stages only, for the attachments cleared.
		if (renderpass_info.pass != VK_NULL_HANDLE)
		{
			end_renderpass(cmd);
		}

		for (u32 i = 0; i < attachments.size(); ++i)
		{
			auto* image = attachments[i];
			const bool is_ds = !!(image->aspect() & (VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT));
			if (is_ds ? !ds_clear_aspects : !(color_clear_mask & (1u << i)))
			{
				continue;
			}

			const VkPipelineStageFlags stages = is_ds
				? (VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
				: VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
			const VkAccessFlags access = is_ds
				? VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
				: VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;

			vk::insert_image_memory_barrier(cmd, image->value, image->current_layout, image->current_layout,
				stages | VK_PIPELINE_STAGE_TRANSFER_BIT, stages, access | VK_ACCESS_TRANSFER_WRITE_BIT, access,
				{ image->aspect(), 0, 1, 0, 1 });
		}

		renderpass_key_blob key(renderpass_key);
		ensure(!key.has_no_attachments());
		key.color_clear_mask = color_clear_mask;
		key.depth_clear = (ds_clear_aspects & VK_IMAGE_ASPECT_DEPTH_BIT) ? 1 : 0;
		key.stencil_clear = (ds_clear_aspects & VK_IMAGE_ASPECT_STENCIL_BIT) ? 1 : 0;

		const VkRenderPass clear_pass = get_renderpass(dev, key.encoded);
		begin_renderpass_instance(cmd, renderpass_info, pass, clear_pass, target, framebuffer_region, clear_value_count, clear_values);
		return true;
	}

	void begin_renderpass_no_depth_store(VkDevice dev, const vk::command_buffer& cmd, u64 renderpass_key, VkRenderPass pass, VkFramebuffer target,
		const coordu& framebuffer_region)
	{
		auto& renderpass_info = g_current_renderpass[cmd];
		if (renderpass_info.pass == pass && renderpass_info.fbo == target)
		{
			return;
		}

		renderpass_key_blob key(renderpass_key);
		ensure(!key.has_no_attachments() && key.depth_format);
		key.depth_no_store = 1;

		// Store ops do not affect compatibility: the pass is recorded as `pass`, and pipelines made for it serve
		const VkRenderPass begin_pass = get_renderpass(dev, key.encoded);
		begin_renderpass_instance(cmd, renderpass_info, pass, begin_pass, target, framebuffer_region, 0, nullptr);
		renderpass_info.depth_no_store = true;
	}

	bool renderpass_skips_depth_store(const vk::command_buffer& cmd)
	{
		const auto& active = g_current_renderpass[cmd];
		return active.pass != VK_NULL_HANDLE && active.depth_no_store;
	}

	bool renderpass_key_has_depth(u64 renderpass_key)
	{
		return renderpass_key_blob(renderpass_key).depth_format != 0;
	}

	void begin_renderpass(VkDevice dev, const vk::command_buffer& cmd, u64 renderpass_key, VkFramebuffer target, const coordu& framebuffer_region)
	{
		if (renderpass_key != g_cached_renderpass_key)
		{
			g_cached_renderpass = get_renderpass(dev, renderpass_key);
			g_cached_renderpass_key = renderpass_key;
		}

		begin_renderpass(cmd, g_cached_renderpass, target, framebuffer_region);
	}

	void end_renderpass(const vk::command_buffer& cmd)
	{
		// A query that began inside a render pass instance has to end inside that same instance.
		// Ending the pass underneath an open one leaves it permanently unavailable: the driver
		// never marks it ready, and on Turnip it takes the device with it, reported later
		// against poke_query because that is the first call that waits on a result.
		//
		// Queries do begin inside render passes here. VKDraw only lifts them out when
		// use_strict_query_scopes() is set, and that is wired to Strict Rendering Mode, a user
		// performance setting rather than a driver quirk, so it is off for almost everyone.
		//
		// The check belongs here rather than at the call sites. There are twenty-one of them and
		// only one, in VKDraw, ever paired itself with a cleanup; change_image_layout alone ends
		// 41 passes a frame in Web of Shadows, and any of them can land while a query is open.
		// Fixing two of the sites moved the device loss later instead of removing it.
		if (cmd.flags & vk::command_buffer::cb_has_open_query)
		{
			// const_cast: ending the query is a recording operation on this very buffer, and
			// every caller here holds it non-const. The signature is const by history.
			do_query_cleanup(const_cast<vk::command_buffer&>(cmd));
		}

		vkCmdEndRenderPass(cmd);

		// MaliSX2: everything this pass wrote to its attachments is made readable by fragment shaders
		// of later passes, here, once. Sampling a target that an earlier pass drew then needs no
		// barrier of its own, so binding it as a texture no longer ends whatever pass is open
		// (VKDraw.cpp, validate_image_layout_for_read_access). The driver keeps no image layouts
		// (bmd, 12-05), so leaving the layout transition out costs nothing on it.
		if (vk::get_current_renderer()->get_malisx2())
		{
			VkMemoryBarrier barrier = { .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER };
			barrier.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
			barrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
			vkCmdPipelineBarrier(cmd,
				VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
				VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
				0, 1, &barrier, 0, nullptr, 0, nullptr);
		}

		// After the pass ends, so the tile store it triggers is charged to the region.
		vk::get_gpu_timer().end(cmd, vk::gpu_timer::region::draw);

		g_current_renderpass[cmd] = {};
	}

	u64 get_open_renderpass_serial(const vk::command_buffer& cmd, bool& began_cleared)
	{
		const auto& active = g_current_renderpass[cmd];
		began_cleared = active.cleared;
		return active.pass != VK_NULL_HANDLE ? active.serial : 0;
	}

	u64 get_next_renderpass_serial()
	{
		return g_renderpass_serial + 1;
	}

	VkFramebuffer get_open_renderpass_framebuffer(const vk::command_buffer& cmd)
	{
		const auto& active = g_current_renderpass[cmd];
		return active.pass != VK_NULL_HANDLE ? active.fbo : VK_NULL_HANDLE;
	}

	bool is_renderpass_open(const vk::command_buffer& cmd)
	{
		return g_current_renderpass[cmd].pass != VK_NULL_HANDLE;
	}

	void renderpass_op(const vk::command_buffer& cmd, const renderpass_op_callback_t& op)
	{
		const auto& active = g_current_renderpass[cmd];
		op(cmd, active.pass, active.fbo);
	}
}
