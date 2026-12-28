#include "stdafx.h"
#ifdef __APPLE__
#include <TargetConditionals.h>
#endif
#include "VKCommandStream.h"
#include "VKGSRender.h"
#include "VKFrameGen.h"
#include "ZeroFG/VKZeroFG.h"
#include "vkutils/buffer_object.h"
#include "vkutils/memory.h"
#include "Emu/RSX/Overlays/overlay_manager.h"
#include "Emu/RSX/Overlays/overlay_debug_overlay.h"
#include "Emu/Cell/Modules/cellVideoOut.h"
#include "Emu/RSX/rsx_profiler.h"
#include "Emu/RSX/vertical_stretch.h"
#include "vkutils/gpu_timer.h"

#include "upscalers/bilinear_pass.hpp"
#include "upscalers/fsr_pass.h"
#ifdef __ANDROID__
#include "upscalers/sgsr_pass.h"
#endif
#include "upscalers/nearest_pass.hpp"
#if defined(__ANDROID__) || (defined(__APPLE__) && TARGET_OS_IPHONE)
#include "upscalers/librashader_pass.h"
#endif
#include "util/asm.hpp"
#include "util/video_provider.h"

#include <bit>

#ifdef __ANDROID__
#include <android/hardware_buffer.h>
#endif
#include "Emu/RSX/NV47/HW/context_accessors.define.h"

extern atomic_t<bool> g_user_asked_for_screenshot;
extern atomic_t<bool> g_flush_pipeline_cache_requested;
extern atomic_t<u64> g_pipeline_cache_flush_generation;
extern atomic_t<recording_mode> g_recording_mode;
// android/src/armsx3-core.cpp: Cardboard VR, packed (see _armsx3_setCardboardVr)
extern atomic_t<u32> g_cardboard_vr;
// android/src/remote_play.cpp
extern atomic_t<u32> g_remote_play_max_size;
extern atomic_t<u32> g_remote_play_frames;
extern atomic_t<u32> g_remote_play_skipped;
extern atomic_t<bool> g_remote_play_hardware;

namespace vk
{
	// Set in swapchain.cpp: whether the WSI images can be read back (TRANSFER_SRC).
	extern bool g_swapchain_transfer_src;
}

namespace
{
	VkFormat RSX_display_format_to_vk_format(u8 format)
	{
		switch (format)
		{
		default:
			rsx_log.error("Unhandled video output format 0x%x", static_cast<s32>(format));
			[[fallthrough]];
		case CELL_VIDEO_OUT_BUFFER_COLOR_FORMAT_X8R8G8B8:
			return VK_FORMAT_B8G8R8A8_UNORM;
		case CELL_VIDEO_OUT_BUFFER_COLOR_FORMAT_X8B8G8R8:
			return VK_FORMAT_R8G8B8A8_UNORM;
		case CELL_VIDEO_OUT_BUFFER_COLOR_FORMAT_R16G16B16X16_FLOAT:
			return VK_FORMAT_R16G16B16A16_SFLOAT;
		}
	}
}

void VKGSRender::zerofg_update_authority()
{
#if defined(ANDROID) || (defined(__APPLE__) && TARGET_OS_IPHONE)
	const bool wanted = zerofg_wanted();
	VKZeroFG::SetUserSettings(wanted, zerofg_multiplier());

	auto* wsi = dynamic_cast<vk::swapchain_WSI*>(m_swapchain.get());
	if (!wsi || swapchain_unavailable || m_zerofg_handoff_reinit)
	{
		// A rebuild is under way; reinitialize_swapchain deals with ZeroFG's side of it.
		return;
	}

	// ARMSX3: ZeroFG's device B exists only while ZeroFG is on. Switched on in game, it comes up here, before
	// the swapchain is rebuilt for it below. Switched off, it goes once the window is this renderer's again:
	// the swapchain rebuilt without ZeroFG and nothing connected, so no frame of this or an earlier flip
	// still feeds it (the release also waits for this device to go idle).
	if (wanted)
	{
		VKZeroFG::BringUpForSetting();
	}
	else if (m_swapchain_zerofg == wanted && !wsi->is_offscreen() && !VKZeroFG::Connected())
	{
		VKZeroFG::ReleaseForSetting();
	}

	if (m_swapchain_zerofg != wanted)
	{
		// ZeroFG was switched on or off in game, and the swapchain was built for the other state: its
		// images lack TRANSFER_SRC when built with ZeroFG off, so nothing could be captured (this is
		// why switching it back on never armed). ZeroFG leaves the window first, then the swapchain is
		// rebuilt (reinitialize_swapchain sets m_swapchain_zerofg); the next flip offers the window again.
		if (VKZeroFG::Connected())
		{
			VKZeroFG::DisconnectSurface();
		}

		if (wsi->is_offscreen())
		{
			wsi->set_offscreen(false);
		}

		swapchain_unavailable = true;
		return;
	}

	const bool failed = VKZeroFG::ReconnectRequested();

	if (failed || (VKZeroFG::Connected() && (!wanted || VKZeroFG::ModeChanged() || VKZeroFG::CaptureChanged())))
	{
		// The presenter gave the window back, or ZeroFG was switched off (or to another engine) in
		// game, or the output path changed what kind of frame it gets (CaptureChanged: a new connection
		// generates at the new kind's size): take it off the window, and give this renderer a real
		// swapchain on the surface again. CanConnect offers the window again on a later flip.
		if (failed)
		{
			VKZeroFG::FailOpen();
		}
		else
		{
			VKZeroFG::DisconnectSurface();
		}

		if (wsi->is_offscreen())
		{
			wsi->set_offscreen(false);
			swapchain_unavailable = true;
		}
	}
	else if (!wsi->is_offscreen() && wanted && VKZeroFG::CanConnect() &&
		(m_swapchain->supports_automatic_wm_reports() ||
			(m_swapchain_dims.width == m_frame->client_width() + 0u &&
				m_swapchain_dims.height == m_frame->client_height() + 0u)))
	{
		// Only on a swapchain that matches the window. Right after a rotation the window has its new
		// size but the swapchain still has the old one (the size check in flip, below this call,
		// rebuilds it): connected then, the presenter took the old size, the game's next frames did
		// not fit it (invalid_geometry), and it gave the window back, one of its three fail-opens.
		VKZeroFG::OutputSurface output;
#if defined(__APPLE__) && TARGET_OS_IPHONE
		output.window = m_frame->handle();
#else
		output.window = std::get<ANativeWindow*>(m_frame->handle());
#endif
		output.surface = wsi->get_surface();
		output.width = m_swapchain->get_width();
		output.height = m_swapchain->get_height();
		output.format = m_swapchain->get_surface_format();
		VKZeroFG::ConnectSurface(output);
	}
	else if (!wsi->is_offscreen() && VKZeroFG::OwnsOutput() && VKZeroFG::MainSurfaceHandoffPending())
	{
		// The swapchain goes, the surface stays for ZeroFG's presenter. Rebuilt as offscreen images
		// by reinitialize_swapchain (which drains the device first); ZeroFG is told once that is done.
		wsi->set_offscreen(true);
		m_zerofg_handoff_reinit = true;
		swapchain_unavailable = true;
	}
#endif
}

bool VKGSRender::reinitialize_swapchain()
{
	// Never rebuild a swapchain on a lost device.
	//
	// Guarded at the function rather than at its three call sites, because enumerating call sites
	// is how the previous two attempts at this missed one.
	//
	// Measured on the Odin 3: with the waits latched but this unguarded, the latch fired, flip()
	// carried on, vkAcquireNextImageKHR returned VK_ERROR_OUT_OF_DATE_KHR, and the recreate path
	// ran against the dead device. libvulkan logged "getting images for non-active swapchain
	// 0x6f1dfaf8d0" twice and scudo then aborted the process with "corrupted chunk header at
	// address 0x200006f1dfaf8d0" -- the same swapchain pointer -- inside rsx::thread. So the
	// recreate attempt is not merely futile here, it corrupts the heap and turns a recoverable
	// stop into SIGABRT.
	if (g_gpu_device_lost)
	{
		return false;
	}

	// A frame still held for frame generation goes to the swapchain it was acquired from while that
	// swapchain still exists; the lost-surface path below destroys it first thing. present() skips
	// it when the swapchain is already unusable.
	present_after_generated(true);

	// A rebuild while ZeroFG holds the window (a resize, a rotation, a new window): its presenter is on
	// the surface this is about to rebuild around, so it leaves first, and this renderer goes back to a
	// real swapchain. The next flip offers the window again (zerofg_update_authority). The handoff
	// itself is also a rebuild, but one that is meant to end offscreen.
	if (auto* zerofg_wsi = dynamic_cast<vk::swapchain_WSI*>(m_swapchain.get());
		zerofg_wsi && zerofg_wsi->is_offscreen() && !m_zerofg_handoff_reinit)
	{
		VKZeroFG::DisconnectSurface();
		zerofg_wsi->set_offscreen(false);

		// Offscreen images cannot tell that the window was replaced; a real swapchain finds out by
		// failing, and by then the surface is the one that has to be rebuilt.
		if (m_display_epoch != m_frame->display_epoch())
		{
			m_surface_lost = true;
		}
	}

	if (m_surface_lost)
	{
		// ZeroFG's presenter may be on the surface that is about to be destroyed.
		VKZeroFG::DisconnectSurface();

		// Not while the emulator is stopping. Leaving a game closes its screen, so Android destroys
		// the window while the renderer is still drawing its last frames, and the surface is lost
		// mid-stop. handle() cannot wait for a new window then and hands back the one it already
		// had, which is the window being destroyed: building a surface on it failed with
		// VK_ERROR_NATIVE_WINDOW_IN_USE_KHR, a fatal error, on every exit that hit this window.
		// Seen on an Odin 3 and in issue #180 (Galaxy S25 Ultra): "surface event 2", "Stopping
		// emulator...", then the fatal in make_WSI_surface. Nothing is shown again once stopping.
		if (Emu.IsStopped())
		{
			swapchain_unavailable = true;
			return false;
		}

		// handle() blocks until the app hands us a live native window again, so
		// this parks here for as long as the user is away and resumes the moment
		// they come back.
		if (auto* wsi = dynamic_cast<vk::swapchain_WSI*>(m_swapchain.get()))
		{
			const display_handle_t window = m_frame->handle();

			// The same case, starting while handle() waited.
			if (Emu.IsStopped())
			{
				swapchain_unavailable = true;
				return false;
			}

			rsx_log.warning("Surface was lost; rebuilding it from the current native window.");

			// ORDER MATTERS. The swapchain has to be destroyed before the surface
			// it was built from -- Vulkan forbids destroying a surface that a live
			// swapchain still references, and doing it the other way round faulted
			// inside the driver on the very next present.
			wsi->destroy_swapchain_only();
			wsi->replace_surface(m_instance.recreate_surface(window));
		}

		// A NEW surface is new state, so the SUBOPTIMAL latch from the old one must not carry
		// over. m_suboptimal_handled_at is set once when a rebuild is attempted at a given width
		// and was never cleared anywhere, so after the window was destroyed and recreated -- which
		// Android does routinely -- the recovery stayed disarmed at that width for the rest of the
		// process. The swapchain then sat SUBOPTIMAL forever and the picture never came back,
		// which is why rotating the device "fixed" it: rotating changes the width.
		//
		// Cleared here and not in the general rebuild path below, because the latch still has to
		// stop a rebuild that changes nothing from repeating every frame.
		m_suboptimal_handled_at = 0;

		m_surface_lost = false;
	}

	m_swapchain_dims.width = m_frame->client_width();
	m_swapchain_dims.height = m_frame->client_height();
	m_display_epoch = m_frame->display_epoch();

	// A genuine rebuild re-arms the SUBOPTIMAL handling above: the latch exists to stop a rebuild
	// that changes nothing from repeating, not to disable the signal for the rest of the session.
	m_suboptimal_present_count = 0;

	// Reject requests to acquire new swapchain if the window is minimized
	// The NVIDIA driver will spam VK_ERROR_OUT_OF_DATE_KHR if you try to acquire an image from the swapchain and the window is minimized
	// However, any attempt to actually renew the swapchain will crash the driver with VK_ERROR_DEVICE_LOST while the window is in this state
	if (m_swapchain_dims.width == 0 || m_swapchain_dims.height == 0)
	{
		swapchain_unavailable = true;
		return false;
	}

	// NOTE: This operation will create a hard sync point
	if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[12]++; close_and_submit_command_buffer();
	m_current_command_buffer->reset();
	m_current_command_buffer->begin();

	for (auto &ctx : m_frame_context_storage)
	{
		if (ctx.present_image == umax)
			continue;

		// Release present image by presenting it
		frame_context_cleanup(&ctx);
	}

	// NOTE: frame_context_cleanup alters the queued_frames structure.
	while (!m_queued_frames.empty())
	{
		auto& frame = m_queued_frames.front();
		if (!frame->swap_command_buffer)
		{
			// Drop it
			m_queued_frames.pop_front();
			continue;
		}

		frame_context_cleanup(frame);
	}
	ensure(m_queued_frames.empty());

	// Discard the current upscaling pipeline if any
	m_upscaler.reset();
	m_framegen_upscale_src.reset();

	// Drain all the queues
	vkDeviceWaitIdle(*m_device);

	// Clean the FBO caches
	for (u32 i = 0; i < m_swapchain->get_swap_image_count(); ++i)
	{
		vk::remove_framebuffers_with_image(m_swapchain->get_image(i));
	}

	// The upright frame of a turned swapchain is shaped for that swapchain (see flip()); the next
	// turned flip makes one for the new one. The queues are idle, so it can go now.
	if (m_prerotation_frame)
	{
		vk::remove_framebuffers_with_image(m_prerotation_frame->value);
		m_prerotation_frame.reset();
	}

	// Reset frame context storage
	for (auto& ctx : m_frame_context_storage)
	{
		ctx.destroy(*m_device);
	}
	m_current_frame = nullptr;
	m_max_async_frames = 0;
	m_current_queue_index = 0;
	m_frame_context_storage.clear();

	// The frame frame generation was holding back lives in the storage just cleared, and its
	// swapchain image belongs to the swapchain about to be destroyed. There is nothing left to
	// present it to, so drop it rather than carry a pointer into freed contexts.
	m_deferred_present_frame = nullptr;
	m_framegen_blit_cb_count = 0;

	// Presented at the top of this function; cleared again so nothing can point into freed contexts.
	m_present_after_generated = nullptr;
	m_held_generated_count = 0;

	// Read with the same setting init() reads to pick the present mode. See m_swapchain_framegen.
	m_swapchain_framegen = lsfg_wanted();
	m_swapchain_zerofg = zerofg_wanted();
	m_swapchain_prerotation = !g_cfg.video.disable_swapchain_prerotation;

	// Rebuild swapchain. Old swapchain destruction is handled by the init_swapchain call
	if (!m_swapchain->init(m_swapchain_dims.width, m_swapchain_dims.height))
	{
		rsx_log.warning("Swapchain initialization failed. Request ignored [%dx%d]", m_swapchain_dims.width, m_swapchain_dims.height);
		swapchain_unavailable = true;

		if (m_zerofg_handoff_reinit)
		{
			// The offscreen images could not be made: ZeroFG leaves, and the retry builds a real swapchain.
			m_zerofg_handoff_reinit = false;
			VKZeroFG::DisconnectSurface();

			if (auto* zerofg_wsi = dynamic_cast<vk::swapchain_WSI*>(m_swapchain.get()))
			{
				zerofg_wsi->set_offscreen(false);
			}
		}

		// Distinguish "no usable window right now" from "the VkSurfaceKHR is dead". Retrying
		// against a dead surface queries the same dead handle forever; the block at the top of
		// this function is what rebuilds it, and it only runs when this flag is set.
		if (auto* wsi = dynamic_cast<vk::swapchain_WSI*>(m_swapchain.get());
			wsi && wsi->surface_is_lost())
		{
			m_surface_lost = true;
		}

		return false;
	}

	// Adopt the size the swapchain came back with. The WSI backend prefers the surface's
	// currentExtent over the requested one, and every platform that reports an extent will
	// therefore hand back something we did not ask for the moment the window changes shape.
	//
	// m_swapchain_dims is not just bookkeeping: it sizes the framebuffer that the swapchain
	// image is attached to, and the present blit region. Leaving the requested value in it
	// draws a frame of one size into images of another, which on Android rotation is a
	// screenful of garbage that never recovers -- the mismatch is also what the resize check
	// in flip() compares against, so it re-confirms the stale size forever.
	if (m_swapchain->get_width() != m_swapchain_dims.width ||
		m_swapchain->get_height() != m_swapchain_dims.height)
	{
		rsx_log.notice("Swapchain: surface returned %dx%d for a %dx%d request.",
			m_swapchain->get_width(), m_swapchain->get_height(), m_swapchain_dims.width, m_swapchain_dims.height);

		m_swapchain_dims.width = m_swapchain->get_width();
		m_swapchain_dims.height = m_swapchain->get_height();
	}

	// Re-initialize CPU frame contexts
	m_max_async_frames = m_swapchain->get_swap_image_count();
	m_frame_context_storage.resize(m_max_async_frames);
	for (auto& ctx : m_frame_context_storage)
	{
		ctx.init(*m_device);
	}
	m_current_queue_index = 0;
	m_current_frame = &m_frame_context_storage[0];

	// Prepare new swapchain images for use.
	//
	// Headless only -- see the identical block in VKGSRender::on_init_thread for why touching
	// un-acquired WSI images is a spec violation. flip() starts every acquired image at
	// UNDEFINED, so nothing downstream needs these images pre-transitioned.
	if (m_swapchain->is_headless())
	{
		for (u32 i = 0; i < m_swapchain->get_swap_image_count(); ++i)
		{
			const auto target_layout = m_swapchain->get_optimal_present_layout();
			const auto target_image = m_swapchain->get_image(i);
			VkClearColorValue clear_color{};
			VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

			vk::change_image_layout(*m_current_command_buffer, target_image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, range);
			vkCmdClearColorImage(*m_current_command_buffer, target_image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &clear_color, 1, &range);
			vk::change_image_layout(*m_current_command_buffer, target_image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, target_layout, range);
		}
	}

	// Will have to block until rendering is completed
	vk::fence resize_fence(*m_device);

	// Flush the command buffer
	if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[13]++; close_and_submit_command_buffer(&resize_fence);
	vk::wait_for_fence(&resize_fence);

	m_current_command_buffer->reset();
	m_current_command_buffer->begin();

	swapchain_unavailable = false;
	should_reinitialize_swapchain = false;
	m_vsync_mode = g_cfg.video.vsync;

	if (m_zerofg_handoff_reinit)
	{
		// The window is free of this renderer's swapchain: ZeroFG's presenter takes it.
		m_zerofg_handoff_reinit = false;

		if (m_swapchain->is_offscreen())
		{
			VKZeroFG::MainSurfaceReleasedByA();
		}
	}

	return true;
}

// Put one generated image on screen.
//
// A self-contained acquire/blit/present that deliberately does NOT touch m_current_frame: that
// context belongs to the real frame still being assembled, and borrowing its image index or
// semaphores would present the same swapchain image twice.
//
// Best-effort throughout. A generated frame is an extra, so every failure path here simply
// returns and lets the real frame present normally -- dropping an interpolated frame is invisible,
// while stalling or presenting a torn one is not.
vk::command_buffer_chunk* VKGSRender::present_generated_frame(VkImage src, bool hold_present)
{
	if (src == VK_NULL_HANDLE || swapchain_unavailable || m_swapchain->is_headless())
	{
		return nullptr;
	}

	// A turned swapchain takes only frames captured from its own turned images (flip(), the turn).
	// A frame generated at game resolution would be blitted in unturned: drop it. That can only be
	// one left over from before the swapchain turned.
	if (m_swapchain->get_pre_rotation() && vk::frame_gen::generated_at_game_resolution())
	{
		return nullptr;
	}

	// One present semaphore per swapchain image, rotated. There is no acquire semaphore any
	// more -- the acquire is waited for on the CPU with a fence, for the reason below.
	if (m_framegen_present_sems.size() < m_swapchain->get_swap_image_count())
	{
		VkSemaphoreCreateInfo sem_info = {};
		sem_info.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;

		while (m_framegen_present_sems.size() < m_swapchain->get_swap_image_count())
		{
			VkSemaphore present = VK_NULL_HANDLE;

			if (vkCreateSemaphore(*m_device, &sem_info, nullptr, &present) != VK_SUCCESS)
			{
				rsx_log.error("Could not create frame generation present semaphores.");
				return nullptr;
			}

			m_framegen_present_sems.push_back(present);
		}
	}

	const u32 sem_slot = m_framegen_sem_index++ % ::size32(m_framegen_present_sems);
	const VkSemaphore present_sem = m_framegen_present_sems[sem_slot];

	u32 image = umax;

	// Acquire with a FENCE and block on it, rather than chaining a semaphore into the submit.
	//
	// Something must establish that the presentation engine has finished with this image before
	// the blit writes it; passing VK_NULL_HANDLE and blitting immediately is a use-before-ready,
	// which showed on Adreno as smearing during motion that no interpolation setting changed.
	// A semaphore looks like the cheaper way to say that, and it is what this did -- but frame
	// generation exists to present MORE frames than the game renders, so one flip performs two
	// or more acquires, and Turnip segfaults inside vkQueueSubmit when it is asked to wait on a
	// semaphore that came from a second vkAcquireNextImageKHR in the same frame. Stock Qualcomm
	// tolerates it. That is the crash reported as "the emulator closes with LSFG on", and it
	// disappears with frame generation off because the second acquire goes with it.
	//
	// A fence carries the same guarantee at the cost of a short CPU wait, which is the trade
	// ARMSX2 made for the same driver.
	//
	// Zero timeout still: if no image is free the display is keeping up, and waiting for one would
	// make frame generation cost latency instead of adding smoothness.
	if (m_framegen_acquire_fence == VK_NULL_HANDLE)
	{
		VkFenceCreateInfo fence_info{};
		fence_info.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;

		if (vkCreateFence(*m_device, &fence_info, nullptr, &m_framegen_acquire_fence) != VK_SUCCESS)
		{
			return nullptr;
		}
	}
	else
	{
		// Legal on an unsignalled fence, which is what an acquire that failed below leaves behind.
		vkResetFences(*m_device, 1, &m_framegen_acquire_fence);
	}

	if (m_swapchain->acquire_next_swapchain_image(VK_NULL_HANDLE, 0ull, &image, m_framegen_acquire_fence) != VK_SUCCESS ||
		image == umax)
	{
		return nullptr;
	}

	// The acquire returned SUCCESS against a zero timeout, so an image was already free and this
	// resolves immediately in practice.
	//
	// Bounded anyway. "Resolves immediately in practice" holds only while the device is healthy:
	// on a lost device the fence is never signalled and UINT64_MAX parks the RSX thread inside
	// flip() forever, with no log line and no way out -- the app is simply frozen. That is the one
	// failure shape with no diagnostic at all, so it is worth a timeout even though the wait is
	// expected to be instant.
	if (const VkResult wait_result = vkWaitForFences(*m_device, 1, &m_framegen_acquire_fence, VK_TRUE, 1000000000ull);
		wait_result != VK_SUCCESS)
	{
		// Drop this generated frame rather than presenting from an image whose acquire never
		// completed. The caller treats nullptr as "no generated frame this flip" and carries on.
		rsx_log.error("Frame generation: acquire fence did not signal within 1s (%s). Skipping this frame.",
			wait_result == VK_TIMEOUT ? "timeout" : "error");
		return nullptr;
	}

	auto* cmd = m_primary_cb_list.next();
	cmd->reset();
	cmd->begin();

	VkImage target = m_swapchain->get_image(image);

	const VkImageSubresourceRange range = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };

	vk::change_image_layout(*cmd, target, VK_IMAGE_LAYOUT_UNDEFINED,
		VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, range);

	// The generated image was written by the passes on this same queue, submitted before this, so
	// it is complete by the time this runs. The opposite direction -- the next generation
	// overwriting it while this blit is still reading it -- is guarded by the caller, which waits
	// for this command buffer before the next generation.
	if (vk::frame_gen::generated_at_game_resolution())
	{
		// Captured from the game image (vk::frame_gen::capture_game_frame): put it on screen the
		// way flip() put the real frame, then draw the overlays on it afresh, so a generated frame
		// looks exactly like a real one except for the interpolated game image itself.
		const areai& area = m_framegen_present_area;

		// The acquired image is undefined, so whatever the blit leaves uncovered is cleared to
		// black, on the same test flip() uses for the real frame.
		if (area.x1 || area.y1 || u32(area.x2) < m_swapchain->get_width() || u32(area.y2) < m_swapchain->get_height())
		{
			VkClearColorValue clear_black {};
			vkCmdClearColorImage(*cmd, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &clear_black, 1, &range);

			vk::insert_image_memory_barrier(*cmd, target,
				VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
				VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, range);
		}

		const u32 gen_w = vk::frame_gen::generated_width();
		const u32 gen_h = vk::frame_gen::generated_height();

		VkImageBlit region = {};
		region.srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
		region.dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
		region.srcOffsets[1] = { s32(gen_w), s32(gen_h), 1 };
		region.dstOffsets[0] = { area.x1, area.y1, 0 };
		region.dstOffsets[1] = { area.x2, area.y2, 1 };

		// The output pass the real frame went through, run on the generated frame the same way,
		// so a shader's scanlines and mask sit still on the screen instead of being interpolated.
		vk::viewable_image* upscale_src = nullptr;
		if (m_framegen_upscaled && m_upscaler)
		{
			if (!m_framegen_upscale_src || m_framegen_upscale_src->width() != gen_w ||
				m_framegen_upscale_src->height() != gen_h)
			{
				if (m_framegen_upscale_src)
				{
					vk::get_resource_manager()->dispose(m_framegen_upscale_src);
				}

				auto image = std::make_unique<vk::viewable_image>(*m_device,
					m_device->get_memory_mapping().device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
					VK_IMAGE_TYPE_2D, VK_FORMAT_R8G8B8A8_UNORM, gen_w, gen_h, 1, 1, 1, VK_SAMPLE_COUNT_1_BIT,
					VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_TILING_OPTIMAL,
					VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
					vk::VK_IMAGE_CREATE_ALLOW_NULL_RPCS3, VMM_ALLOCATION_POOL_SWAPCHAIN, RSX_FORMAT_CLASS_COLOR);

				if (image->value != VK_NULL_HANDLE)
				{
					m_framegen_upscale_src = std::move(image);
				}
			}

			if (m_framegen_upscale_src)
			{
				upscale_src = m_framegen_upscale_src.get();
				upscale_src->change_layout(*cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);

				VkImageCopy copy = {};
				copy.srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
				copy.dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
				copy.extent = { gen_w, gen_h, 1 };
				vkCmdCopyImage(*cmd, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
					upscale_src->value, upscale_src->current_layout, 1, &copy);
			}
		}

		if (upscale_src)
		{
			m_upscaler->set_present_format(m_swapchain->get_surface_format());
			m_upscaler->scale_output(*cmd, upscale_src, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region,
				UPSCALE_AND_COMMIT | UPSCALE_DEFAULT_VIEW);
		}
		else
		{
			vkCmdBlitImage(*cmd, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
				target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region, m_framegen_filter);
		}

		const auto overlay_manager = RSX(m_ctx)->overlay_manager();
		if (overlay_manager && overlay_manager->has_visible())
		{
			vk::change_image_layout(*cmd, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
				VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, range);

			const auto key = vk::get_renderpass_key(m_swapchain->get_surface_format());
			const VkRenderPass single_target_pass = vk::get_renderpass(*m_device, key);
			ensure(single_target_pass != VK_NULL_HANDLE);

			auto* fbo = vk::get_framebuffer(*m_device, m_swapchain_dims.width, m_swapchain_dims.height, VK_FALSE,
				single_target_pass, m_swapchain->get_surface_format(), target);
			fbo->add_ref();

			{
				// As flip()'s render_overlays: lock to avoid modification during the run-update chain.
				auto ui_renderer = vk::get_overlay_pass<vk::ui_overlay_renderer>();
				std::lock_guard lock(*overlay_manager);

				const areau display_area = { 0, 0, static_cast<u32>(m_swapchain_dims.width), static_cast<u32>(m_swapchain_dims.height) };

				// advance = false: the same overlays the real frame drew, without stepping them. The
				// performance overlay counts a frame per step, so stepping here made its FPS read
				// the generated rate instead of the game's.
				for (const auto& view : overlay_manager->get_views())
				{
					const areau render_area = view->use_window_space ? display_area : areau(m_framegen_overlay_area);
					ui_renderer->run(*cmd, render_area, fbo, single_target_pass, m_texture_upload_buffer_ring_info, *view.get(), false);
				}
			}

			fbo->release();

			vk::change_image_layout(*cmd, target, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
				VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, range);
		}
		else
		{
			vk::change_image_layout(*cmd, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
				VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, range);
		}
	}
	else
	{
		// Captured from the finished screen: already composited, so a straight copy.
		VkImageBlit region = {};
		region.srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
		region.dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
		// A turned swapchain's images, and the frames captured from them, have the window's axes swapped.
		const bool turned = m_swapchain->get_pre_rotation() != 0;
		const s32 copy_w = s32(turned ? m_swapchain->get_image_width() : m_swapchain_dims.width);
		const s32 copy_h = s32(turned ? m_swapchain->get_image_height() : m_swapchain_dims.height);
		region.srcOffsets[1] = { copy_w, copy_h, 1 };
		region.dstOffsets[1] = { copy_w, copy_h, 1 };

		vkCmdBlitImage(*cmd, src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
			// NEAREST: source and destination are the same size, so linear filtering buys nothing and
			// costs a filtered sampling pass instead of the fast copy path.
			target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region, VK_FILTER_NEAREST);

		vk::change_image_layout(*cmd, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
			VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, range);
	}

	// present_after_generated polls this buffer from right after the flip, long before it is done
	arm_completion_marker(cmd);

	cmd->end();

	// The overlays drawn above uploaded into the renderer's flushable heaps. Where those are
	// shadowed in host memory nothing reaches the GPU until they are synced, which
	// close_and_submit_command_buffer does ahead of every real submission and a plain submit()
	// does not. Same sync, same order: its own command buffer, submitted first on this queue.
	if (vk::test_status_interrupt(vk::heap_dirty))
	{
		if (const auto dirty_list = m_flushable_data_heaps.filter(FN(x->is_dirty()));
			!dirty_list.empty())
		{
			auto heap_cb = m_secondary_cb_list.next();
			heap_cb->begin();

			for (auto& heap : dirty_list)
			{
				heap->sync(*heap_cb);
			}

			heap_cb->end();

			vk::queue_submit_t heap_submit{ m_device->get_graphics_queue(), nullptr };
			heap_cb->submit(heap_submit, VK_FALSE);
		}

		vk::clear_status_interrupt(vk::heap_dirty);
	}

	// No semaphores either side. The source was written by the passes on this queue earlier, and
	// the present below has nothing to wait on because this command buffer is the only writer of
	// this swapchain image.
	vk::queue_submit_t submit_info{};
	submit_info.queue = m_device->get_graphics_queue();

	// Nothing to wait on: the acquire fence was already waited for on the CPU above. Still signal
	// the present, or the present races the blit.
	submit_info.signal_semaphores[submit_info.signal_semaphores_count++] = present_sem;

	cmd->submit(submit_info);

	// Flush before presenting, as the real present path does at its own present.
	//
	// submit() goes through queue_submit, which DEFERS to the offloader thread when multithreaded
	// RSX is on. Presenting immediately then waits on a semaphore whose signal operation has not
	// been submitted yet -- forbidden, and it hangs the present without ever returning the
	// acquired image.
	cmd->flush();

	if (hold_present && m_held_generated_count < std::size(m_held_generated_presents))
	{
		// Goes out from present_after_generated, in order, ahead of the real frame it leads into.
		m_held_generated_presents[m_held_generated_count++] = { present_sem, image };
		return cmd;
	}

	m_swapchain->present(present_sem, image);
	return cmd;
}

void VKGSRender::present_after_generated(bool wait)
{
	vk::frame_context_t* const ctx = m_present_after_generated;

	if (!ctx)
	{
		return;
	}

	const u64 now = get_system_time();

	if (wait)
	{
		for (u32 i = 0; i < ctx->framegen_cb_count; ++i)
		{
			// A buffer the ring has reset since was waited for by that reset.
			if (ctx->framegen_cbs[i]->reset_id == m_present_after_generated_ids[i])
			{
				ctx->framegen_cbs[i]->wait(FRAME_PRESENT_TIMEOUT);
			}
		}

		m_held_presents_forced++;
		m_held_presents_forced_us += get_system_time() - now;
	}
	else
	{
		// Polled from the RSX thread's idle and wait loops, which can come round every few
		// microseconds; one fence query per 100us is plenty for a present. Never from inside a
		// flush, which is the one state the local task refuses to run in either.
		if (now - m_present_after_generated_poll < 100 || (m_queue_status & flush_queue_state::flushing))
		{
			return;
		}

		m_present_after_generated_poll = now;

		for (u32 i = 0; i < ctx->framegen_cb_count; ++i)
		{
			if (ctx->framegen_cbs[i]->reset_id == m_present_after_generated_ids[i] &&
				!ctx->framegen_cbs[i]->poke())
			{
				return;
			}
		}

		m_held_presents_polled++;
	}

	m_present_after_generated = nullptr;

	// Same order the unheld path presents in: the generated frames, then the real frame they lead
	// into. The blits behind all of them are finished, so none of these presents waits.
	if (m_held_generated_count)
	{
		if (!swapchain_unavailable)
		{
			vk::acquire_global_submit_lock();

			for (u32 i = 0; i < m_held_generated_count; ++i)
			{
				m_swapchain->present(m_held_generated_presents[i].semaphore, m_held_generated_presents[i].image);
			}

			vk::release_global_submit_lock();
		}

		m_held_generated_count = 0;
	}

	present(ctx, true);

	if (!m_held_presents_window)
	{
		m_held_presents_window = now;
	}
	else if (now - m_held_presents_window >= 10'000'000)
	{
		rsx_log.notice("Frame generation: %u real frames went out as soon as their generated frames finished, %u at the next flip (%.1f ms waited there), in the last %.0f s.",
			m_held_presents_polled, m_held_presents_forced, m_held_presents_forced_us / 1000.,
			(now - m_held_presents_window) / 1'000'000.);

		m_held_presents_window = now;
		m_held_presents_polled = m_held_presents_forced = 0;
		m_held_presents_forced_us = 0;
	}
}

void VKGSRender::on_fifo_idle()
{
	if (m_present_after_generated)
	{
		present_after_generated(false);
	}
}

void VKGSRender::present(vk::frame_context_t *ctx, bool lock_queue)
{
	// Both of these are torn down by frame_context_cleanup, and frame generation's deferred
	// present is the one caller that can hold a context across the throttle that reclaims them.
	// The reclaim itself is prevented in advance_queued_frames, but a present owed by a context
	// that has already been recycled must not take the RSX thread down with it -- dropping the
	// present costs one frame on screen, and says so.
	if (ctx->present_image == umax || !ctx->swap_command_buffer)
	{
		rsx_log.error("Present requested for a frame context that was already retired; dropping it.");
		return;
	}

	// Partial CS flush
	ctx->swap_command_buffer->flush();

	if (!swapchain_unavailable)
	{
		// A present frame generation held back goes out mid-frame, while the offloader may be
		// submitting the next frame's work to this same queue, so it takes the lock the queue's
		// other users take. Only after the flush above: that can wait on the offloader, and the
		// offloader on this lock.
		if (lock_queue) vk::acquire_global_submit_lock();
		VkResult present_result;
		{
			// Its own bucket: it was charged to whatever method called flip, and on some drivers
			// the window system holds the RSX thread here until GPU work finishes.
			RSX_PROF_SCOPE(queue_present);
			present_result = m_swapchain->present(ctx->present_wait_semaphore, ctx->present_image);
		}
		if (lock_queue) vk::release_global_submit_lock();

		switch (VkResult error = present_result)
		{
		case VK_SUCCESS:
			m_suboptimal_present_count = 0;
			break;
		case VK_SUBOPTIMAL_KHR:
#ifndef ANDROID
			should_reinitialize_swapchain = true;
#else
			// Android used to drop this signal entirely, which left no way back from a swapchain
			// the surface has outgrown.
			//
			// SUBOPTIMAL is what the driver reports when the swapchain no longer suits the surface
			// -- most often because its preTransform (forced to IDENTITY when the surface supports
			// it, see swapchain.cpp) disagrees with a currentTransform that has since rotated.
			// Opening a game the moment the app starts is how that happens: the swapchain is built
			// while the surface is still portrait and the landscape surface arrives a second later.
			// With this ignored, the only remaining recovery was VK_ERROR_OUT_OF_DATE_KHR, which is
			// what a MANUAL orientation change produces -- hence a black picture that the user could
			// only fix by rotating the device.
			//
			// It was ignored for a reason, though: some Android drivers report SUBOPTIMAL as a
			// standing condition, and rebuilding the swapchain on every frame that reports it would
			// be far worse than the problem. So act on it only once it has persisted, and only once
			// per surface size -- a rebuild that does not clear the condition must not be retried
			// forever.
			// Turning the device from one landscape to the other keeps the size, so nothing else
			// rebuilds for it, and a swapchain pre-rotated for the old turn leaves the compositor
			// turning every frame again. Rebuild for the new turn at once. Asked only while
			// pre-rotation is allowed; a turn it does not apply (270, see swapchain.cpp) was what the
			// surface asked for at build time too, so it does not read as a change.
			if (m_swapchain_prerotation && m_swapchain->surface_rotation_changed())
			{
				rsx_log.notice("Swapchain: the surface turned; rebuilding the swapchain for its new rotation.");
				m_suboptimal_present_count = 0;
				should_reinitialize_swapchain = true;
				break;
			}

			if (++m_suboptimal_present_count > 8 && m_suboptimal_handled_at != m_swapchain_dims.width)
			{
				m_suboptimal_handled_at = m_swapchain_dims.width;
				m_suboptimal_present_count = 0;
				should_reinitialize_swapchain = true;

				rsx_log.warning("Swapchain reported SUBOPTIMAL persistently at %ux%u; rebuilding.",
					m_swapchain_dims.width, m_swapchain_dims.height);
			}
#endif
			break;
		case VK_ERROR_OUT_OF_DATE_KHR:
			swapchain_unavailable = true;
			break;
		case VK_ERROR_SURFACE_LOST_KHR:
			// See the acquire path: the window went away, so the surface has to be
			// rebuilt before the swapchain can be.
			swapchain_unavailable = true;
			m_surface_lost = true;
			break;
		case VK_ERROR_DEVICE_LOST:
			// Terminal. Not something a new swapchain can fix.
			//
			// This used to fall into the default below and be treated as a 3rd-party-injector
			// problem worth recovering from, so a lost device was answered by building a swapchain
			// on it. Every call after the loss is undefined, so what actually followed was a burst
			// of "CB chain has run out of free entries!" and then a fatal DEVICE_LOST from
			// wait_for_event ten milliseconds later -- at a site with no connection to the present
			// that really lost the device. That misattribution sent a long investigation after the
			// command buffer chain, which was only ever a symptom of driving a dead device.
			//
			// Reported here instead, where the loss is actually observed. The acquire path already
			// does this by falling through to die_with_error; this makes present agree with it.
			//
			// die_with_error no longer kills the RSX thread: it marks the device lost and either
			// lets the core replace the renderer or, when that is not allowed, latches a clean stop.
			// The frame is abandoned either way.
			vk::die_with_error(error);
			break;
		default:
			// Other errors not part of rpcs3. This can be caused by 3rd party injectors with bad code, of which we have no control over.
			// Let the application attempt to recover instead of crashing outright.
			rsx_log.error("VkPresent returned unexpected error code %lld. Will attempt to recreate the swapchain. Please disable 3rd party injector tools.", static_cast<s64>(error));
			swapchain_unavailable = true;
			break;
		}
	}

	// Presentation image released; reset value
	ctx->present_image = -1;
}

void VKGSRender::advance_queued_frames()
{
	// Reclaiming finished frames happens in the throttle below, not here. This call pokes the
	// oldest frame's fence, and a poke blocks on this driver, so running it before the frame's
	// own bookkeeping just moved the same GPU sync a few lines earlier.

	// Run video memory balancer
	m_device->rebalance_memory_type_usage();
	vk::vmm_check_memory_usage();
#ifdef __APPLE__
	enforce_texture_cache_quota();
#endif

	if (const auto resources = res())
	{
		// Surface storage is double buffered and should be safe to tag on frame boundary
		resources->surface_cache.trim(*m_current_command_buffer, vk::vmm_determine_memory_load_severity());

		// Texture cache is also double buffered to prevent use-after-free
		resources->texture_cache.on_frame_end();
	}
	m_samplers_dirty.store(true);

	vk::remove_unused_framebuffers();

	if (const auto resources = res())
	{
		resources->vertex_cache->purge();
	}
	m_current_frame->tag_frame_end();

	// With the RSX Profiler on, every 5 s: the GPU memory this renderer holds by pool. Next to the
	// process RSS in the Performance Sensor lines, it says whether memory that keeps growing is ours
	// (these grow too) or the driver's (these stay flat).
	if (rsx::prof::enabled())
	{
		static u64 s_next_vmm_log = 0;
		if (const u64 now = get_system_time(); now >= s_next_vmm_log)
		{
			s_next_vmm_log = now + 5'000'000;
			constexpr double mb = 1024. * 1024.;
			rsx_log.notice("[vmm] GPU memory held: surfaces %.0f MB, textures %.0f MB, system %.0f MB, scratch %.0f MB, swapchain %.0f MB; %llu allocations, %llu samplers",
				vk::vmm_get_application_pool_usage(VMM_ALLOCATION_POOL_SURFACE_CACHE) / mb,
				vk::vmm_get_application_pool_usage(VMM_ALLOCATION_POOL_TEXTURE_CACHE) / mb,
				vk::vmm_get_application_pool_usage(VMM_ALLOCATION_POOL_SYSTEM) / mb,
				vk::vmm_get_application_pool_usage(VMM_ALLOCATION_POOL_SCRATCH) / mb,
				vk::vmm_get_application_pool_usage(VMM_ALLOCATION_POOL_SWAPCHAIN) / mb,
				vk::vmm_get_allocation_count(),
				vk::vmm_get_application_pool_usage(VMM_ALLOCATION_POOL_SAMPLER));
		}
	}

	// Throttle here rather than by accident.
	//
	// The queue used to stay at one entry because the poll above blocked until the oldest
	// frame had finished, so the pipeline was bounded by never actually having one. Now that
	// the poll returns honestly, frames accumulate until the GPU retires them, and the
	// rotation below would eventually hand out a context that is still in flight.
	//
	// Wait only when the pipeline is genuinely full, which is the one moment a wait is worth
	// what it costs. It is charged to swap_wait, so what used to hide in a status query is
	// now visible as the frame pacing it always was.
	//
	// One below the context count, not equal to it. The queue and the rotation below advance
	// in the same order, so the frame this retires is the one the rotation is about to hand
	// out. Allowing the full count would hand out a context that is still in flight and push
	// every frame down the single aux context borrow path, which has room for one such frame
	// and an ensure() waiting for the second.
	// Pipelining costs memory: a second frame in flight means a second frame's resources are
	// alive before anything retires them. That is worth it at rest and not worth a fatal
	// VK_ERROR_OUT_OF_DEVICE_MEMORY, which on this GPU means system memory, shared with
	// everything else on a handheld. Under pressure, fall back to the single frame this used
	// to run with: slower, and slower is recoverable.
#ifdef __APPLE__
	// VMA pressure only: iOS headroom pressure already evicts caches every flip
	const u32 depth_limit = (vk::vmm_determine_memory_load_severity(false) > rsx::problem_severity::low)
#else
	const u32 depth_limit = (vk::vmm_determine_memory_load_severity() > rsx::problem_severity::low)
#endif
		? 2u
		: std::max(m_max_async_frames, 2u);

	const u32 max_frames_in_flight = depth_limit - 1u;

	while (m_queued_frames.size() >= max_frames_in_flight)
	{
		auto frame = m_queued_frames.front();

		// A frame frame generation is holding back has NOT been presented yet, and it still owns
		// the swapchain image it acquired. Reclaiming its context here tears down the two things
		// the outstanding present needs -- present_image and swap_command_buffer -- so the present
		// that comes due next frame dereferences a command buffer that is gone, and the acquired
		// image is never handed back to the swapchain either.
		//
		// That is the crash from turning frame generation on mid-game: the deferral begins, this
		// throttle reclaims the deferred context on the very next frame (max_frames_in_flight is
		// only 1 once the memory-pressure path drops depth_limit to 2), and the following
		// queue_swap_request presents it. Flush the deferral instead -- presenting a frame slightly
		// early costs one interpolated frame's ordering, which is invisible; the alternative is a
		// dead RSX thread.
		if (frame == m_deferred_present_frame)
		{
			present(m_deferred_present_frame);
			m_deferred_present_frame = nullptr;
		}

		if (!frame->swap_command_buffer)
		{
			m_queued_frames.pop_front();
			continue;
		}

		frame_context_cleanup(frame);
	}

	m_queued_frames.push_back(m_current_frame);
	ensure(m_queued_frames.size() <= m_max_async_frames);

	m_current_queue_index = (m_current_queue_index + 1) % m_max_async_frames;
	m_current_frame = &m_frame_context_storage[m_current_queue_index];
	m_current_frame->flags |= frame_context_state::dirty;

	vk::advance_frame_counter();
}

void VKGSRender::queue_swap_request()
{
	ensure(!m_current_frame->swap_command_buffer);
	m_current_frame->swap_command_buffer = m_current_command_buffer;

	const u32 framegen_frames = vk::frame_gen::generated_frame_count();

	if (!framegen_frames)
	{
		// Forget the recorded blits rather than leave them to be waited on if the setting comes back
		// on: the command buffers come from a ring and will have been reused by then, so the wait
		// would be for unrelated work.
		m_framegen_blit_cb_count = 0;
	}

	// Does this swapchain have room to run frame generation a frame behind?
	//
	// The pipelined path holds the real frame back by one present so the generated image can go out
	// ahead of it, which means one more image in flight than normal presentation needs: the one
	// being composited into, the one held back, and one for the generated frame. Below that,
	// present_generated_frame's zero-timeout acquire would fail every frame and frame generation
	// would compute images nothing ever puts on screen -- worse than the serialised path it
	// replaces, and silently so. So fall back rather than degrade.
	// Pipelining is OFF, and this is the switch rather than a revert.
	//
	// Holding the real frame back by one present conflicts with how frame contexts are recycled.
	// They are a fixed array, and the throttle in advance_queued_frames retires the deferred one
	// before the present it still owes -- first as a null swap_command_buffer dereference on the
	// RSX thread, then, once present() was taught to drop a retired context, as a lockup: the
	// dropped present never hands its acquired swapchain image back and acquire eventually starves.
	// Presenting the deferred frame before the throttle can reclaim it closed one of those paths,
	// but "already retired" still fired twice on device, so at least one more reclaim path exists
	// and has not been found.
	//
	// Everything else the pipelined work brought stays live and is worth keeping: the AHB teardown
	// ordering (release_shared_images used to free the input buffers while framegen's context still
	// held them imported -- a use-after-free on any resize with frame generation on), the leaked
	// g_shared_out[2] when dropping x4 to x2, and the recorded-vs-committed capture split.
	//
	// Flip this to true to resume that work; the serialised path below is what shipped working.
	constexpr bool k_framegen_pipelining_enabled = false;

	const bool pipelined = k_framegen_pipelining_enabled && framegen_frames != 0 &&
		!m_swapchain->is_headless() && m_swapchain->get_swap_image_count() >= 4;

	if (pipelined != m_framegen_pipelined)
	{
		m_framegen_pipelined = pipelined;

		if (framegen_frames)
		{
			rsx_log.notice("Frame generation: %s (swapchain has %u images)",
				pipelined ? "pipelined a frame behind" : "serialised, swapchain too shallow to pipeline",
				m_swapchain->get_swap_image_count());
		}
	}

	// Every generation reuses the same output images, and the blits that read the previous set were
	// submitted a frame ago. This is the cheapest place to make that reuse safe: the work is a frame
	// old, so in the steady state the fence is already signalled and this costs a fence poll.
	auto retire_generated_blits = [this]()
	{
		for (u32 i = 0; i < m_framegen_blit_cb_count; ++i)
		{
			m_framegen_blit_cb[i]->wait(FRAME_PRESENT_TIMEOUT);
		}

		m_framegen_blit_cb_count = 0;
	};

	u32 generated = 0;

	if (m_framegen_pipelined)
	{
		// Generate BEFORE this frame is submitted, from the pair of captures that have already
		// retired.
		//
		// This is the whole point of running a frame behind. framegen reads the shared images on its
		// own VkDevice with no semaphore joining it to ours, so it can only be given captures whose
		// submission has completed -- and the way that used to be arranged was to submit this frame
		// and then block on it, which put a full frame of GPU work on the critical path before
		// framegen had even started. Here the newest usable capture is the one from the previous
		// frame, which the game has had a whole frame to finish, so the wait below is normally
		// already satisfied. Waiting for that one covers the other half of the pair as well: it was
		// submitted to the same queue a frame earlier, and this renderer already treats work on the
		// graphics queue as retiring in submission order -- frame_context_cleanup walks the queued
		// frames oldest-first on exactly that basis.
		//
		// It also has to happen before the submit rather than after: this frame's command buffer
		// carries a capture that overwrites one of the two images framegen is about to read, and
		// with only two of them there is no slot that is not being read. See VKFrameGen.cpp for why
		// a third one cannot exist.
		if (m_deferred_present_frame && m_deferred_present_frame->swap_command_buffer)
		{
			m_deferred_present_frame->swap_command_buffer->wait(FRAME_PRESENT_TIMEOUT);
		}

		retire_generated_blits();
		generated = vk::frame_gen::generate(*m_device);
	}

	if (m_swapchain->is_headless())
	{
		m_swapchain->end_frame(*m_current_command_buffer, m_current_frame->present_image);
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[14]++; close_and_submit_command_buffer();
	}
	else if (m_swapchain->is_offscreen())
	{
		// ZeroFG owns the window. Nothing was acquired from a presentation engine, so there is no
		// semaphore to wait on or signal; the frame's own fence is all that retires it.
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[14]++; close_and_submit_command_buffer();
	}
	else
	{
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[15]++; close_and_submit_command_buffer(nullptr,
			m_current_frame->acquire_signal_semaphore,
			m_current_frame->present_wait_semaphore,
			VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT);
	}

	// The capture recorded during flip() is only now a write that has happened.
	//
	// Nothing may interpolate from it before this point. The capture becomes readable when the
	// command buffer carrying it is submitted, and queue submission order -- not a cross-device
	// handshake -- is what orders the interpolation after it. (See the notes below: the passes run
	// on OUR device and OUR graphics queue, and with Multithreaded RSX the submit above has only
	// handed this frame to the offloader thread so far.)
	vk::frame_gen::commit_capture();

	if (m_zerofg_captured)
	{
		// ZeroFG copies the frame out of the staging image with a submit of its own, on this queue,
		// "after the frame". With multithreaded RSX this frame's submit may still sit with the offloader,
		// so wait for it to reach the queue first (present() does the same before it presents). ZeroFG
		// takes the lock the queue's other users take around its submits only: publishing may wait for
		// ZeroFG's buffers (its Source backpressure), which must hold this thread alone, not every
		// thread that submits.
		m_zerofg_captured = false;
		m_current_frame->swap_command_buffer->flush();
		VKZeroFG::PublishCapturedFrame();
	}

	if (framegen_frames && !m_framegen_pipelined)
	{
		// The CPU wait that used to be here is GONE, and this is the single biggest thing frame
		// generation was paying.
		//
		// It waited on this frame's own submission -- a full frame of GPU work, on the critical
		// path, every frame -- because frame generation read the captured image on a SECOND
		// VkDevice with no semaphore joining the two, so nothing else could prove the capture
		// had landed. Measured on an Adreno 740 it took 60fps content to 25, and because the
		// cost was a stall rather than arithmetic, halving the shader cost with fp16 moved it
		// not at all.
		//
		// The passes run on OUR device and OUR graphics queue now, and generate() submits to
		// that same queue. Vulkan orders submissions on a queue, so the interpolation cannot
		// begin before the frame it reads has finished -- the guarantee the wait was buying is
		// now free.
		//
		// That needs this frame's command buffer on the queue first, and with Multithreaded RSX the
		// submit above has only handed it to the offloader thread, while generate() calls
		// vkQueueSubmit itself, on this thread. Its passes could then reach the queue first and read
		// the image before this frame was drawn into it. So generate() waits for this command buffer
		// to reach the queue right before its own submit, once its passes are recorded, and then
		// submits under the global submit lock, like every other thread that submits to this queue.
		// The capture is in this command buffer or in one handed over ahead of it, and the offloader
		// submits in order, so this one covers it. Without Multithreaded RSX it went out inline, and
		// flush() returns at once.
		//
		// The wait is not a new one: present() below, or the flush after the first generated frame's
		// blit, waits for the offloader to get past this command buffer anyway; it only moves ahead
		// of the passes' submit. Nor does it depend on this thread: close_and_submit_command_buffer
		// drained the offloader's copy jobs before handing the buffer over (dma_manager::sync; when
		// it could not, it submitted inline), so what is left for the offloader is vkQueueSubmit
		// under the global submit lock, which is only ever held around queue and device calls.
		retire_generated_blits();

		const auto wait_for_frame_submit = [cb = m_current_frame->swap_command_buffer]()
		{
			cb->flush();
		};

		generated = vk::frame_gen::generate(*m_device, wait_for_frame_submit);
	}

	// Present the generated frames before the real one.
	//
	// This is what makes frame generation visible rather than merely computed: each generated
	// image gets its own acquire, blit and present, so the display sees more frames than the game
	// drew. Before the real frame because the interpolated image sits BETWEEN the previous frame
	// and this one -- presenting it afterwards would run time backwards.
	//
	// Which real frame that is differs by path, and it is the reason the pipelined one holds a frame
	// back at all: it interpolates the pair ending at the PREVIOUS frame, so the frame the generated
	// image leads into is the previous one, not this one. Presenting this frame here and the
	// generated image before it would show the interpolation after the frame it was interpolated
	// towards, which is time running backwards by half a frame, every frame.
	//
	// Everything is gated on generate() having succeeded, and any failure inside it disables the
	// feature for the session rather than retrying per frame. If nothing was generated this is a
	// single integer test and presentation is untouched.
	// Counts what actually reaches the screen. Every theory about this judder so far has been
	// wrong and not one of them was measured: asked = what the pacer planned, shown = what
	// present_generated_frame accepted, dropped = the acquire found nothing free. The gap spread
	// separates "not enough frames" from "the right number at the wrong times".
	static u64 s_fg_window = 0;
	static u32 s_fg_asked = 0, s_fg_shown = 0, s_fg_dropped = 0;
	static u64 s_fg_last = 0, s_fg_min = ~0ull, s_fg_max = 0, s_fg_sum = 0;
	static u32 s_fg_gaps = 0;

	s_fg_asked += generated;

	// This frame's generated presents belong to it: frame_context_cleanup waits for them before it
	// reclaims what they drew their overlays from.
	m_current_frame->framegen_cb_count = 0;

	// Hold every present of this flip after the first generated one, real frame included, until
	// the GPU has finished the generated frames.
	//
	// Android lets a producer have two buffers queued and makes the third queueBuffer wait for the
	// one before it to finish rendering ("Throttling EGL Production" in BufferQueueProducer, which
	// the Vulkan swapchain connects through as well). A generated frame and the real frame it leads
	// into are queued back to back, and the generated one is only finished once this frame's whole
	// GPU frame and the interpolation behind it are. So the real frame's present sat in that wait,
	// on the RSX thread, every frame: profiled on the Odin 3 in Web of Shadows it was 40% of the
	// RSX thread's time, and with the RSX parked the game could not feed it the next frame. That
	// is the wait removed further down ("The CPU wait that used to be here is GONE"), back through
	// the window system instead of through our own fence.
	//
	// Held, the RSX thread goes straight on with the next frame, and the presents go out from its
	// idle and wait loops the moment the blits are done (present_after_generated). Nothing reaches
	// the screen later than before: the display could not show the frame before the GPU finished
	// it anyway. ARMSX3_FG_PRESENT_WAIT=1 presents straight away, as before.
	static const bool s_hold_presents = []
	{
		const char* env = std::getenv("ARMSX3_FG_PRESENT_WAIT");
		const bool hold = !(env && env[0] == '1');
		rsx_log.notice("Frame generation: %s", hold
			? "the real frame is presented once its generated frames finish on the GPU, without the RSX thread waiting for them."
			: "the real frame is presented straight away and the RSX thread waits for the GPU (ARMSX3_FG_PRESENT_WAIT=1).");
		return hold;
	}();

	const bool hold_presents = s_hold_presents && !m_framegen_pipelined;

	// The previous flip's held frames go out ahead of this flip's. present_frame has done this
	// already; repeated so the order cannot depend on it.
	present_after_generated(true);

	for (u32 i = 0; i < generated; ++i)
	{
		// The first one that goes out queues behind the previous real frame, which is long finished,
		// so it is presented now. Every later one queues behind a frame of this flip.
		auto* cb = present_generated_frame(vk::frame_gen::generated_image(i),
			hold_presents && m_current_frame->framegen_cb_count > 0);

		if (cb) { s_fg_shown++; } else { s_fg_dropped++; }

		// Null when the acquire found no free swapchain image, which is a dropped generated frame
		// and nothing more. Only a blit that actually happened has to be waited for.
		if (cb && m_framegen_blit_cb_count < std::size(m_framegen_blit_cb))
		{
			m_framegen_blit_cb[m_framegen_blit_cb_count++] = cb;
		}

		if (cb && m_current_frame->framegen_cb_count < std::size(m_current_frame->framegen_cbs))
		{
			m_current_frame->framegen_cbs[m_current_frame->framegen_cb_count++] = cb;
		}
	}

	if (framegen_frames)
	{
		const u64 now = get_system_time();

		if (s_fg_last)
		{
			const u64 gap = now - s_fg_last;
			s_fg_min = std::min(s_fg_min, gap);
			s_fg_max = std::max(s_fg_max, gap);
			s_fg_sum += gap;
			s_fg_gaps++;
		}

		s_fg_last = now;

		if (now - s_fg_window > 1'000'000)
		{
			if (s_fg_window && s_fg_gaps)
			{
				rsx_log.notice("FRAMEGEN present: asked=%u shown=%u dropped=%u | real-frame gap us:"
					" min=%u avg=%u max=%u",
					s_fg_asked, s_fg_shown, s_fg_dropped, static_cast<u32>(s_fg_min),
					static_cast<u32>(s_fg_sum / s_fg_gaps), static_cast<u32>(s_fg_max));
			}

			s_fg_window = now;
			s_fg_asked = s_fg_shown = s_fg_dropped = 0;
			s_fg_min = ~0ull; s_fg_max = 0; s_fg_sum = 0; s_fg_gaps = 0;
		}
	}


	if (m_framegen_pipelined)
	{
		// Hand this frame's present to the next call and put the held-back one on screen now.
		vk::frame_context_t* const to_present = m_deferred_present_frame;
		m_deferred_present_frame = m_current_frame;

		if (to_present)
		{
			present(to_present);
		}
	}
	else
	{
		// A frame held back by the pipelined path has to go out before this one, or it is stranded
		// holding an acquired swapchain image that is never presented.
		if (m_deferred_present_frame)
		{
			present(m_deferred_present_frame);
			m_deferred_present_frame = nullptr;
		}

		if (hold_presents && m_current_frame->framegen_cb_count)
		{
			// Held: see above the generated presents. Kept in its context, which nothing reclaims
			// without presenting it first (frame_context_cleanup), and the next flip presents it
			// before anything of its own at the latest.
			m_present_after_generated = m_current_frame;

			for (u32 i = 0; i < m_current_frame->framegen_cb_count; ++i)
			{
				m_present_after_generated_ids[i] = m_current_frame->framegen_cbs[i]->reset_id;
			}

			m_present_after_generated_poll = 0;
		}
		else
		{
			// Set up a present request for this frame as well
			present(m_current_frame);
		}
	}

	// Grab next cb in line and make it usable
	m_current_command_buffer = m_primary_cb_list.next();
	m_current_command_buffer->reset();
	m_current_command_buffer->begin();

	// Open the frame region here, on the path every frame actually takes.
	//
	// It was only opened at device init and in flush_command_queue, and this title triggers
	// flush_command_queue about zero times a frame, so the region opened once at boot, closed
	// on the first submit and never reopened. Everything downstream depends on it: the slot's
	// query range is reset when this region opens, the ring only advances once a slot has a
	// completed region in it, and collection refuses a slot that was never reset. So the timer
	// reported nothing at all for the whole session while looking perfectly healthy.
	vk::get_gpu_timer().begin(*m_current_command_buffer, vk::gpu_timer::region::frame);

	// Restart CPU pass numbering HERE, where the GPU timer's slot actually rotates, so an
	// ordinal names the same pass on both sides. It used to reset in tick_frame, which runs
	// from on_frame_end -- before flip -- while flip's own overlay and calibration passes went
	// on incrementing it and were dropped GPU-side. The CPU ordinal therefore ran ahead by the
	// number of present-path passes and the two by-pass tables described different passes.
	//
	// This site rather than next_frame(): queue_swap_request has one call site, so the mid-frame
	// flush_command_queue reopen cannot falsely restart numbering, and flip's passes land after
	// the reset where they belong rather than taking ordinals 0..k-1.
	rsx::prof::g_pass_ordinal = umax;

	// Set up new pointers for the next frame
	advance_queued_frames();
}

void VKGSRender::frame_context_cleanup(vk::frame_context_t *ctx)
{
	ensure(ctx->swap_command_buffer);

	// A frame still held for frame generation goes out before anything of it is reclaimed. Here
	// rather than at the callers because every reclaim path comes through here, including the one
	// the pipelined attempt above never found: check_present_status, from a hard sync mid-frame.
	if (ctx == m_present_after_generated) [[unlikely]]
	{
		present_after_generated(true);
	}

	if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_frame_cleanups++;

	// Perform hard swap here
	{
		// Split from the reclaim below because the two mean opposite things: time here is the
		// RSX thread blocked on the GPU, time below is the RSX thread doing CPU work. Both
		// were unscoped and landed in whatever called this.
		RSX_PROF_SCOPE(swap_wait);

		if (ctx->swap_command_buffer->wait(FRAME_PRESENT_TIMEOUT) != VK_SUCCESS)
		{
			// Lost surface/device, release swapchain
			swapchain_unavailable = true;
		}

		// And the frame's generated presents, which read its overlay uploads and descriptors: the
		// reclaim below would otherwise free them while the GPU is still drawing from them. They
		// were submitted straight after the frame, so this is normally already satisfied. A buffer
		// the ring has since reused is either not pending or later work, and waiting on either is
		// still correct.
		for (u32 i = 0; i < ctx->framegen_cb_count; ++i)
		{
			ctx->framegen_cbs[i]->wait(FRAME_PRESENT_TIMEOUT);
		}

		ctx->framegen_cb_count = 0;
	}

	// Resource cleanup.
	{
		RSX_PROF_SCOPE(res_trim);

		const auto overlay_manager = RSX(m_ctx)->overlay_manager();
		if (overlay_manager && overlay_manager->has_dirty())
		{
			auto ui_renderer = vk::get_overlay_pass<vk::ui_overlay_renderer>();
			overlay_manager->lock_shared();

			std::vector<u32> uids_to_dispose;
			uids_to_dispose.reserve(overlay_manager->get_dirty().size());

			for (const auto& view : overlay_manager->get_dirty())
			{
				ui_renderer->remove_temp_resources(view->uid);
				uids_to_dispose.push_back(view->uid);
			}

			overlay_manager->unlock_shared();
			overlay_manager->dispose(uids_to_dispose);
		}

		vk::get_resource_manager()->trim();

		vk::reset_global_resources();

		if (ctx->last_frame_sync_time > m_last_heap_sync_time)
		{
			m_last_heap_sync_time = ctx->last_frame_sync_time;

			// Heap cleanup; deallocates memory consumed by the frame if it is still held
			vk::data_heap_manager::restore_snapshot(ctx->heap_snapshot, ctx->heap_snapshot_id);
		}
	}

	ctx->swap_command_buffer = nullptr;

	// Remove from queued list
	while (!m_queued_frames.empty())
	{
		auto frame = m_queued_frames.front();
		m_queued_frames.pop_front();

		if (frame == ctx)
		{
			break;
		}
	}

	vk::advance_completed_frame_counter();
}

vk::viewable_image* VKGSRender::get_present_source(/* inout */ vk::present_surface_info* info, const rsx::avconf& avconfig)
{
	vk::viewable_image* image_to_flip = nullptr;

	// @FIXME: This entire function needs to be rewritten to go through the texture cache's "upload_texture" routine.
	// That method is not a 1:1 replacement due to handling of insets that is done differently here.

	// Check the surface store first
	const auto format_bpp = rsx::get_format_block_size_in_bytes(info->format);
	const auto overlap_info = res()->surface_cache.get_merged_texture_memory_region(*m_current_command_buffer,
		info->address, info->width, info->height, info->pitch, format_bpp, rsx::surface_access::transfer_read);

	if (m_frame_dump.take_final) [[unlikely]]
	{
		// Frame dump: what the image shown is assembled from, since a wrong piece here is its own bug.
		fmt::append(m_frame_dump.index, "The final image is display buffer 0x%x, %ux%u, pitch %u, format %d, from %u surface(s):\n",
			info->address, info->width, info->height, info->pitch, static_cast<int>(info->format), static_cast<u32>(overlap_info.size()));

		for (const auto& section : overlap_info)
		{
			const auto rtt = vk::as_rtt(section.surface);
			fmt::append(m_frame_dump.index, "  surface 0x%x, %ux%u%s%s%s, from [%u,%u %ux%u] to [%u,%u %ux%u]\n",
				rtt->base_addr, rtt->get_surface_width<rsx::surface_metrics::samples>(), rtt->get_surface_height<rsx::surface_metrics::samples>(),
				section.is_depth ? ", depth" : "", section.is_clipped ? ", clipped" : "", section.is_reloaded ? ", reloaded" : "",
				section.src_area.x, section.src_area.y, section.src_area.width, section.src_area.height,
				section.dst_area.x, section.dst_area.y, section.dst_area.width, section.dst_area.height);
		}
	}

	if (!overlap_info.empty())
	{
		const auto& section = overlap_info.back();
		auto surface = vk::as_rtt(section.surface);
		bool viable = false;

		if (section.base_address >= info->address)
		{
			const auto surface_width = surface->get_surface_width<rsx::surface_metrics::samples>();
			const auto surface_height = surface->get_surface_height<rsx::surface_metrics::samples>();

			if (section.base_address == info->address)
			{
				// Check for fit or crop
				viable = (surface_width >= info->width && surface_height >= info->height);
			}
			else
			{
				// Check for borders and letterboxing
				const u32 inset_offset = section.base_address - info->address;
				const u32 inset_y = inset_offset / info->pitch;
				const u32 inset_x = (inset_offset % info->pitch) / format_bpp;

				const u32 full_width = surface_width + inset_x + inset_x;
				const u32 full_height = surface_height + inset_y + inset_y;

				viable = (full_width == info->width && full_height == info->height);
			}

			if (viable)
			{
				image_to_flip = section.surface->get_surface(rsx::surface_access::transfer_read);

				std::tie(info->width, info->height) = rsx::apply_resolution_scale<true>(
					RSX(m_ctx)->resolution_scaling_config,
					std::min(surface_width, info->width),
					std::min(surface_height, info->height));
			}
		}
	}
	else if (auto surface = res()->texture_cache.find_texture_from_dimensions<true>(info->address, info->format);
			 surface && surface->get_width() >= info->width && surface->get_height() >= info->height)
	{
		// Hack - this should be the first location to check for output
		// The render might have been done offscreen or in software and a blit used to display
		image_to_flip = dynamic_cast<vk::viewable_image*>(surface->get_raw_texture());
	}

	// The correct output format is determined by the AV configuration set in CellVideoOutConfigure by the game.
	// 99.9% of the time, this will match the backbuffer fbo format used in rendering/compositing the output.
	// But in some cases, let's just say some devs are creative.
	const auto expected_format = RSX_display_format_to_vk_format(avconfig.format);

	if (!image_to_flip) [[ unlikely ]]
	{
		// Read from cell
		const auto range = utils::address_range32::start_length(info->address, info->pitch * info->height);
		const u32  lookup_mask = rsx::texture_upload_context::blit_engine_dst | rsx::texture_upload_context::framebuffer_storage;
		const auto overlap = res()->texture_cache.find_texture_from_range<true>(range, 0, lookup_mask);

		for (const auto & section : overlap)
		{
			if (!section->is_synchronized())
			{
				section->copy_texture(*m_current_command_buffer, true);
			}
		}

		if (m_current_command_buffer->flags & vk::command_buffer::cb_has_dma_transfer)
		{
			// Submit for processing to lower hard fault penalty
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[16]++; flush_command_queue();
		}

		res()->texture_cache.invalidate_range(*m_current_command_buffer, range, rsx::invalidation_cause::read);
		image_to_flip = res()->texture_cache.upload_image_simple(*m_current_command_buffer, expected_format, info->address, info->width, info->height, info->pitch);
	}
	else if (image_to_flip->format() != expected_format)
	{
		// Devs are being creative. Force-cast this to the proper pixel layout.
		auto dst_img = res()->texture_cache.create_temporary_subresource_storage(
			RSX_FORMAT_CLASS_COLOR, expected_format, info->width, info->height, 1, 1, 1,
			VK_IMAGE_TYPE_2D, 0, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);

		if (dst_img)
		{
			const areai src_rect = { 0, 0, static_cast<int>(info->width), static_cast<int>(info->height) };
			const areai dst_rect = src_rect;

			dst_img->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);

			if (vk::formats_are_bitcast_compatible(dst_img.get(), image_to_flip))
			{
				vk::copy_image(*m_current_command_buffer, image_to_flip, dst_img.get(), src_rect, dst_rect);
			}
			else
			{
				vk::copy_image_typeless(*m_current_command_buffer, image_to_flip, dst_img.get(), src_rect, dst_rect);
			}

			image_to_flip = dst_img.get();
			res()->texture_cache.dispose_reusable_image(dst_img);
		}
	}

	return image_to_flip;
}

bool VKGSRender::present_frame(const rsx::display_flip_info_t& info)
{
	if (m_device->is_lost())
	{
		// A lost device presents nothing. The core replaces the renderer.
		return false;
	}

	// The previous frame, if frame generation is still holding it, goes out before this one starts.
	// Normally its blits finished long ago and it went out from the idle loop; waiting here means
	// the GPU is a whole frame behind, which is the wait the game should feel.
	present_after_generated(true);

	// Serviced before the swapchain checks below, so it also runs while the surface is gone
	// (the app was just sent to the background and the frame will not be presented).
	if (g_flush_pipeline_cache_requested.exchange(false)) [[unlikely]]
	{
		m_device->flush_pipeline_cache();
		g_pipeline_cache_flush_generation++;
	}

	if (!info.emu_flip)
	{
		// Native UI flips are requested from the local task. Submit outstanding work first.
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[8]++; flush_command_queue(true);
	}

#ifdef __APPLE__
	if (m_async_skipped_draws)
	{
		rsx_log.notice("vk: %u of %u draws skipped waiting for an async pipeline (tiny fragment program %u, first write to a target %u)",
			m_async_skipped_draws, info.stats.draw_calls, m_async_skipped_tiny, m_async_skipped_first_write);
		m_async_skipped_draws = 0;
		m_async_skipped_tiny = 0;
		m_async_skipped_first_write = 0;
	}

	if (const u32 jobs = vk::g_pipe_compile_stats.jobs.exchange(0); m_program_misses || jobs)
	{
		const u64 job_us = vk::g_pipe_compile_stats.total_us.exchange(0);
		const u64 job_max_us = vk::g_pipe_compile_stats.max_us.exchange(0);
		const u32 job_max_qos = vk::g_pipe_compile_stats.max_qos.exchange(0);

		rsx_log.notice("vk: frame compile time: RSX thread %llu ms in %u missed program loads (max %llu ms), %u built inline (%u tiny, %llu ms, max %llu ms); workers %u pipelines in %llu ms (max %llu ms at QoS 0x%x)",
			m_program_miss_us / 1000, m_program_misses, m_program_miss_max_us / 1000,
			m_program_inline, m_program_inline_tiny, m_program_inline_us / 1000, m_program_inline_max_us / 1000,
			jobs, job_us / 1000, job_max_us / 1000, job_max_qos);

		m_program_misses = 0;
		m_program_miss_us = 0;
		m_program_miss_max_us = 0;
		m_program_inline = 0;
		m_program_inline_tiny = 0;
		m_program_inline_us = 0;
		m_program_inline_max_us = 0;
	}

#endif
	// Frame dumps (VKFrameDump.cpp) start, wait and finish on flips.
	frame_dump_on_flip(info);

	// GPU timing is driven from the flip, the only place that corresponds to a real
	// presented frame. collect() is non-blocking: anything the GPU has not finished is
	// left for a later call rather than waited on.
	if (g_cfg.video.rsx_profiler)
	{
		auto& timer = vk::get_gpu_timer();
		timer.next_frame();
		timer.collect();

		// A collector that harvests nothing prints nothing, which reads exactly like a GPU
		// doing nothing. Say so periodically instead, with enough state to tell which of the
		// collection preconditions is the one not being met.
		if (timer.collected_frames() < 300 && timer.flips() && (timer.flips() % 300) == 0)
		{
			rsx_log.warning("[gpu_timer] no report yet: %s", timer.debug_state());
		}

		if (timer.collected_frames() >= 300)
		{
			const auto ms = timer.per_frame_ms();
			const auto counts = timer.event_counts();
			std::string report = fmt::format("GPU profile over %u frames", timer.collected_frames());

			for (u32 i = 0; i < vk::gpu_timer::region_count; i++)
			{
				if (ms[i] <= 0.0) continue;
				// Worst single frame alongside the mean. A mean of 14ms is equally consistent
				// with a steady 14 and with 250 cheap frames plus 44 expensive ones; only the
				// second is a churn, and only this column separates them.
				fmt::append(report, "\n\t%-14s %7.3f ms/frame  %5.1f events/frame  worst %7.3f ms",
					vk::gpu_timer::name_of(static_cast<vk::gpu_timer::region>(i)), ms[i],
					static_cast<double>(counts[i]) / static_cast<double>(timer.collected_frames()),
					timer.worst_ms(static_cast<vk::gpu_timer::region>(i)));
			}

			// Per-pass, so the draw total stops being a single number that only says "inside
			// render passes". One pass carrying most of it is a target; thirty even ones mean
			// the pass and draw count is the wall.
			if (const auto passes = timer.draw_pass_costs(); !passes.empty())
			{
				std::string list;
				for (u32 i = 0; i < passes.size() && i < 8; i++)
				{
					fmt::append(list, "\n\t  pass #%-3u %7.3f ms/frame  seen %llu",
						passes[i].ordinal, passes[i].ms_per_frame, passes[i].samples);
				}

				fmt::append(report, "\n\tdraw by pass (%u distinct)%s", ::size32(passes), list);
			}

			if (const u64 dropped = timer.dropped_events())
			{
				// Untimed events mean the regions below are an underestimate, so say so
				// rather than let the numbers read as complete.
				fmt::append(report, "\n\t%llu events went untimed (per-frame cap reached)", dropped);
			}

			// The texture cache's own view of the same frames. Readbacks per frame have
			// stayed near seven under load despite the eager copy, and these separate the
			// possible reasons: speculations are copies made before the guest asked, misses
			// are sections faulted on regardless, and unavoidable hard faults are the ones
			// upstream considers unpredictable because they are flush_always.
			if (const auto resources = res())
			{
				fmt::append(report, "\n\ttexture cache   %u flushes, %u misses, %u speculations, %u hard faults (this frame)",
					resources->texture_cache.get_num_flush_requests(),
					resources->texture_cache.get_num_cache_misses(),
					resources->texture_cache.get_num_cache_speculative_writes(),
					resources->texture_cache.get_num_unavoidable_hard_faults());
			}

			rsx_log.success("%s", report);
			timer.reset();
		}
	}

	// ZeroFG (Main Surface Authority): who holds the window this flip. May ask for a rebuild below.
	zerofg_update_authority();

	// Check swapchain condition/status
	if (!m_swapchain->supports_automatic_wm_reports())
	{
		if (m_swapchain_dims.width != m_frame->client_width() + 0u ||
			m_swapchain_dims.height != m_frame->client_height() + 0u)
		{
			swapchain_unavailable = true;
		}
	}

	// A replacement window is not a resize, and the size check above cannot see one.
	//
	// Opening a game the instant the app starts swaps the SurfaceView under a swapchain that has
	// already been built, at identical dimensions -- so nothing above fired and the renderer went
	// on presenting into a window that was no longer composited. That is the black screen that
	// "fixed itself" on rotation: rotating changes the size, which is the trigger that did exist.
	if (m_display_epoch != m_frame->display_epoch())
	{
		swapchain_unavailable = true;

		// ARMSX3: and the SURFACE is rebuilt on the new window, not only the swapchain. When the old
		// window is destroyed first, presenting on it fails and the lost-surface path does that; but
		// when it stays alive, nothing failed and the swapchain was rebuilt on the old surface, so the
		// game went on drawing into the window it was meant to leave. TV mode handing the game to a
		// TV mid-play is that case (the handheld's window stays): the frames went to the handheld,
		// under its black cover, and the TV stayed black with the game running (Odin 3, 12-17).
		m_surface_lost = true;
	}

	if (m_vsync_mode != g_cfg.video.vsync)
	{
		swapchain_unavailable = true;
	}

	// Frame generation needs FIFO so each generated frame gets a vblank of its own (swapchain.cpp),
	// and that is decided only when the swapchain is built. Its setting reaches the core after the
	// first swapchain exists, and can be switched in-game, so it ran in MAILBOX: the real frame
	// presented right after each generated one replaced it, and measured on the Odin 3 only 51 of
	// 60 refreshes showed a new frame. Rebuild on a change, as for VSync.
	if (m_swapchain_framegen != lsfg_wanted())
	{
		swapchain_unavailable = true;
	}

	// Pre-rotation is decided when the swapchain is built too (swapchain.cpp): rebuild on a change.
	if (m_swapchain_prerotation != !g_cfg.video.disable_swapchain_prerotation)
	{
		swapchain_unavailable = true;
	}

	if (swapchain_unavailable || should_reinitialize_swapchain)
	{
		// Reinitializing the swapchain is a failable operation. However, not all failures are fatal (e.g minimized window).
		// In the worst case, we can have the driver refuse to create the swapchain while we already deleted the previous one.
		// In such scenarios, we have to retry a few times before giving up as we cannot proceed without a swapchain.
		for (int i = 0; i < 10; ++i)
		{
			if (reinitialize_swapchain() || m_current_frame)
			{
				// If m_current_frame exists, then the initialization failure is non-fatal. Proceed as usual.
				break;
			}

			if (Emu.IsStopped())
			{
				m_frame->flip(m_context);
				return false;
			}

			std::this_thread::sleep_for(100ms);
		}
	}

	m_profiler.start();

	ensure(m_current_frame, "Invalid swapchain setup. Resizing the game window failed.");

	if (m_current_frame == &m_aux_frame_context)
	{
		m_current_frame = &m_frame_context_storage[m_current_queue_index];
		if (m_current_frame->swap_command_buffer)
		{
			// Its possible this flip request is triggered by overlays and the flip queue is in undefined state
			frame_context_cleanup(m_current_frame);
		}

		// Swap aux storage and current frame; aux storage should always be ready for use at all times
		m_current_frame->grab_resources(m_aux_frame_context);
	}
	else if (m_current_frame->swap_command_buffer)
	{
		if (info.stats.draw_calls > 0)
		{
			// This can be 'legal' if the window was being resized and no polling happened because of swapchain_unavailable flag
			rsx_log.error("Possible data corruption on frame context storage detected");
		}

		// There were no draws and back-to-back flips happened
		frame_context_cleanup(m_current_frame);
	}

	if (info.skip_frame || swapchain_unavailable)
	{
		if (!info.skip_frame)
		{
			ensure(swapchain_unavailable);

			// Perform a mini-flip here without invoking present code
			m_current_frame->swap_command_buffer = m_current_command_buffer;
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[17]++; flush_command_queue(true);
			vk::advance_frame_counter();
			frame_context_cleanup(m_current_frame);
		}

		m_frame->flip(m_context);
		return false;
	}

	const auto& display_buffer = m_ctx->display_buffers[info.buffer];
	u32 buffer_width = display_buffer.width;
	u32 buffer_height = display_buffer.height;
	u32 buffer_pitch = display_buffer.pitch;

	u32 av_format;
	const auto& avconfig = g_fxo->get<rsx::avconf>();

	if (!buffer_width)
	{
		buffer_width = avconfig.resolution_x;
		buffer_height = avconfig.resolution_y;
	}

	if (avconfig.state)
	{
		av_format = avconfig.get_compatible_gcm_format();
		if (!buffer_pitch)
			buffer_pitch = buffer_width * avconfig.get_bpp();

		const size2u video_frame_size = avconfig.video_frame_size();
		buffer_width = std::min(buffer_width, video_frame_size.width);
		buffer_height = std::min(buffer_height, video_frame_size.height);
	}
	else
	{
		av_format = CELL_GCM_TEXTURE_A8R8G8B8;
		if (!buffer_pitch)
			buffer_pitch = buffer_width * 4;
	}

	// Scan memory for required data. This is done early to optimize waiting for the driver image acquire below.
	vk::viewable_image* image_to_flip = nullptr;
	vk::viewable_image* image_to_flip2 = nullptr;
	// ARMSX3 Cardboard VR: the game drew both eyes of a stereo pair into the one image_to_flip.
	bool stereo_single_image = false;

	if (res() && info.buffer < m_ctx->display_buffers_count && buffer_width && buffer_height)
	{
		vk::present_surface_info present_info
		{
			.address = rsx::get_address(m_ctx, display_buffer.offset, CELL_GCM_LOCATION_LOCAL),
			.format = av_format,
			.width = buffer_width,
			.height = buffer_height,
			.pitch = buffer_pitch,
			.eye = 0
		};
		image_to_flip = get_present_source(&present_info, avconfig);

		if (m_frame_dump.take_final) [[unlikely]]
		{
			m_frame_dump.take_final = false;

			if (image_to_flip)
			{
				// Recorded into this frame's commands and written after the frame is submitted. A GPU
				// wait here, between choosing the present source and presenting it, can let a temporary
				// source go while the flip still uses it: the first version of this crashed the RSX
				// thread on its next draw with an invalid layout.
				frame_dump_record({ image_to_flip }, "final", "final image", fmt::format("the image this flip shows (%ux%u)", image_to_flip->width(), image_to_flip->height()));
			}
			else
			{
				m_frame_dump.index += "This flip had no image to show.\n";
			}
		}

		if (avconfig.stereo_enabled) [[unlikely]]
		{
			const auto [unused, min_expected_height] = rsx::apply_resolution_scale<true>(RSX(m_ctx)->resolution_scaling_config, RSX_SURFACE_DIMENSION_IGNORED, buffer_height + 30);
			if (image_to_flip->height() < min_expected_height)
			{
				// Get image for second eye
				const u32 image_offset = (buffer_height + 30) * buffer_pitch + display_buffer.offset;
				present_info.width = buffer_width;
				present_info.height = buffer_height;
				present_info.address = rsx::get_address(m_ctx, image_offset, CELL_GCM_LOCATION_LOCAL);
				present_info.eye = 1;

				image_to_flip2 = get_present_source(&present_info, avconfig);
			}
			else
			{
				// Account for possible insets
				const auto [unused2, scaled_buffer_height] = rsx::apply_resolution_scale<true>(RSX(m_ctx)->resolution_scaling_config, RSX_SURFACE_DIMENSION_IGNORED, buffer_height);
				buffer_height = std::min<u32>(image_to_flip->height() - min_expected_height, scaled_buffer_height);
				stereo_single_image = true;
			}
		}

		buffer_width = present_info.width;
		buffer_height = present_info.height;
	}

	if (info.emu_flip)
	{
		RSX(m_ctx)->display_ctrl().evaluate_cpu_usage_reduction_limits();
	}

	// Send the frame's rendering to the GPU before the swapchain image is acquired.
	//
	// The submit that carries the present copy waits on the acquire semaphore, and a semaphore wait
	// holds every command of its submit at the stages it names, not just the ones that touch the
	// swapchain image. Nothing flushed this title's frame earlier, so all of its draws went out in
	// that one submit and waited for the display to give an image back. On MaliSX2's job manager
	// (arch 7 and 9) a wait that includes the transfer stage holds both the vertex/tiler and the
	// fragment jobs (malisx2 src/vk/mali_jm_queue.c), so the GPU could not start a frame before the
	// display released an image and frames stopped overlapping: Pinball on a G57 spent 14 ms of each
	// flip blocked and ran at 39 fps where the system driver ran at 60. Submitted here, the draws run
	// while we acquire, and only the present copy waits. One extra submit a frame.
	//
	// MaliSX2 only until it is measured elsewhere. ARMSX3_SPLIT_PRESENT=1 turns it on for every
	// driver, =0 turns it off.
	static const int s_split_present = []
	{
		const char* env = std::getenv("ARMSX3_SPLIT_PRESENT");
		return env && (env[0] == '0' || env[0] == '1') ? env[0] - '0' : -1;
	}();

	if ((s_split_present == 1 || (s_split_present == -1 && m_device->get_malisx2())) &&
		!m_swapchain->is_headless() && !m_swapchain->is_offscreen())
	{
		flush_command_queue();
	}

	// Prepare surface for new frame. Set no timeout here so that we wait for the next image if need be
	ensure(m_current_frame->present_image == umax);
	ensure(m_current_frame->swap_command_buffer == nullptr);

	u64 timeout = m_swapchain->get_swap_image_count() <= 2? 0ull: 100000000ull;
	// Braced so the scope covers the acquire and nothing else. Declared at function
	// scope it lived until flip() returned, so the bucket was silently charging the
	// whole present path -- overlays, blit, submit -- as swapchain wait.
	{
	rsx::prof::scope acquire_scope{rsx::prof::bucket::present_wait};
	// Bounds THIS flip's acquire loop. m_consecutive_swapchain_rebuild_failures only counts
	// rebuilds that FAIL, and the OUT_OF_DATE arm resets it to 0 and continues whenever a rebuild
	// SUCCEEDS -- so a swapchain that rebuilds cleanly and then immediately reports out-of-date
	// again spins here forever inside one flip(). Measured: 30939 identical acquire warnings in a
	// single capture, which is also enough log volume to stall the emulator on its own.
	u32 acquire_attempts = 0;
	while (VkResult status = m_swapchain->acquire_next_swapchain_image(m_current_frame->acquire_signal_semaphore, timeout, &m_current_frame->present_image))
	{
		switch (status)
		{
		case VK_TIMEOUT:
		case VK_NOT_READY:
		{
			// In some cases, after a fullscreen switch, the driver only allows N-1 images to be acquirable, where N = number of available swap images.
			// This means that any acquired images have to be released
			// before acquireNextImage can return successfully. This is despite the driver reporting 2 swap chain images available
			// This makes fullscreen performance slower than windowed performance as throughput is lowered due to losing one presentable image
			// Found on AMD Crimson 17.7.2


			// Whatever returned from status, this is now a spin
			timeout = 0ull;
			check_present_status();
			continue;
		}
		case VK_SUBOPTIMAL_KHR:
			should_reinitialize_swapchain = true;
			break;
		case VK_ERROR_OUT_OF_DATE_KHR:
		{
			// Bounded, and the rebuild's result is not ignored.
			//
			// This used to warn, call reinitialize_swapchain() without looking at what it
			// returned, and `continue` -- an unbounded retry inside one flip(). Measured on the
			// Odin 3 after a GPU hang: acquire returned OUT_OF_DATE forever and this spun,
			// emitting thousands of identical warnings within a single millisecond, with the RSX
			// thread pinned. The device was gone, so no rebuild was ever going to succeed.
			//
			// VK_ERROR_SURFACE_LOST_KHR immediately below already had the right shape: check the
			// rebuild, and drop the frame rather than spin. This matches it.
			if (++acquire_attempts > 8)
			{
				rsx_log.error("vkAcquireNextImageKHR kept returning VK_ERROR_OUT_OF_DATE_KHR across %u rebuilds in one flip. Dropping the frame.", acquire_attempts);
				swapchain_unavailable = true;
				m_frame->flip(m_context);
				return false;
			}

			rsx_log.warning("vkAcquireNextImageKHR failed with VK_ERROR_OUT_OF_DATE_KHR. Flip request ignored until surface is recreated.");
			swapchain_unavailable = true;

			if (!reinitialize_swapchain())
			{
				// A swapchain that cannot be rebuilt is not a transient resize. Give it a few
				// flips in case the window is genuinely mid-change, then treat it as terminal --
				// otherwise the game runs on with no picture and no way out, which is the same
				// frozen-app-with-audio this whole path exists to avoid.
				if (++m_consecutive_swapchain_rebuild_failures >= 8)
				{
					rsx::request_device_lost_shutdown("the swapchain could not be rebuilt");
				}

				// Drop this frame; the next flip retries. Never spin here.
				m_frame->flip(m_context);
				return false;
			}

			m_consecutive_swapchain_rebuild_failures = 0;
			ensure(m_current_frame, "Could not reinitialize swapchain after VK_ERROR_OUT_OF_DATE_KHR signal!");
			continue;
		}
		case VK_ERROR_SURFACE_LOST_KHR:
		{
			// Recoverable, and on Android routine: the ANativeWindow is destroyed
			// every time the app leaves the foreground, taking the VkSurfaceKHR
			// with it. This fell through to die_with_error below, which killed the
			// RSX thread outright -- the picture never came back and the game ran
			// on with sound only until it was force-closed.
			rsx_log.warning("vkAcquireNextImageKHR failed with VK_ERROR_SURFACE_LOST. Rebuilding the surface.");
			swapchain_unavailable = true;
			m_surface_lost = true;

			if (!reinitialize_swapchain())
			{
				// Still no usable window. Drop this frame rather than spinning in
				// the acquire loop; the next flip retries.
				m_frame->flip(m_context);
				return false;
			}
			continue;
		}
		default:
			if (vk::die_with_error(status))
				return false;
		}

		if (should_reinitialize_swapchain)
		{
			// Image is valid, new swapchain will be generated later
			break;
		}
	}
	}

	// Confirm that the driver did not silently fail
	ensure(m_current_frame->present_image != umax);

	// Calculate output dimensions. Done after swapchain acquisition in case it was recreated.
	areai aspect_ratio;
	// Vertical Stretch (below) keeps the picture's top edge where the render position moved it.
	bool stretch_from_top = false;
	if (!g_cfg.video.stretch_to_display_area)
	{
		const auto fitted = avconfig.aspect_convert_region({ buffer_width, buffer_height }, m_swapchain_dims);
		const auto converted = rsx::apply_render_position(fitted, m_swapchain_dims);
		aspect_ratio = static_cast<areai>(converted);
		stretch_from_top = converted.y1 != fitted.y1;
	}
	else
	{
		aspect_ratio = { 0, 0, s32(m_swapchain_dims.width), s32(m_swapchain_dims.height) };
	}

	// Cardboard VR: the picture twice, one in each half of the screen, for a phone in a VR headset
	// (the ARMSX2 community asked for PPSSPP's mode). Each picture is fitted to its half exactly as
	// the whole picture is fitted to the window, scaled to the chosen size, then moved apart or
	// together across the space beside it and up or down. Only with a game image: the screens
	// drawn without one (the compile banner, a cleared frame) stay as they are.
	const u32 cardboard = g_cardboard_vr.load();
	const bool cardboard_on = (cardboard & 0x8000'0000u) && image_to_flip && m_swapchain_dims.width >= 2;
	areai cardboard_eye[2]{};

	if (cardboard_on)
	{
		const s32 half = s32(m_swapchain_dims.width) / 2;
		const s32 height = s32(m_swapchain_dims.height);
		const s32 size = s32(cardboard & 0xff);
		const s32 spacing = s32((cardboard >> 8) & 0xff) - 128;
		const s32 vertical = s32((cardboard >> 16) & 0xff) - 128;

		areai fit = { 0, 0, half, height };

		if (!g_cfg.video.stretch_to_display_area)
		{
			fit = static_cast<areai>(avconfig.aspect_convert_region({ buffer_width, buffer_height }, { u32(half), u32(height) }));
		}

		const s32 w = std::max(1, fit.width() * size / 100);
		const s32 h = std::max(1, fit.height() * size / 100);
		const s32 room_x = std::max(0, half - w) / 2;
		const s32 room_y = std::max(0, height - h) / 2;
		const s32 shift_x = room_x * spacing / 100;
		const s32 y = room_y - room_y * vertical / 100;

		cardboard_eye[0] = { room_x - shift_x, y, room_x - shift_x + w, y + h };
		cardboard_eye[1] = { half + room_x + shift_x, y, half + room_x + shift_x + w, y + h };
	}

	// Blit contents to screen..
	VkImage target_image = m_swapchain->get_image(m_current_frame->present_image);
	const auto present_layout = m_swapchain->get_optimal_present_layout();

	const VkImageSubresourceRange subresource_range = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };

	// The contents of a just-acquired presentable image are UNDEFINED by spec, and declaring
	// PRESENT_SRC_KHR here only asked the driver to preserve pixels we are about to overwrite.
	// It is also what forced every swapchain image to be transitioned into PRESENT_SRC_KHR
	// before it had ever been acquired; that pre-init is now headless-only.
	//
	// This makes full coverage of the target load-bearing, so the clear-to-black branch below
	// no longer tests the top-left inset alone -- it tests coverage explicitly, because
	// x1 == 0 && y1 == 0 does NOT imply the blit fills the surface. Read the comment there
	// before changing either.
	//
	// The native/headless swapchain is not acquired from a presentation engine and end_frame()
	// DMAs out of its images, so it keeps the tracked layout it has always used.
	VkImageLayout target_layout = m_swapchain->is_headless()
		? present_layout
		: VK_IMAGE_LAYOUT_UNDEFINED;

	// Pre-rotation (swapchain_WSI::init). A turned swapchain's images are the window turned on its
	// side. Everything below assembles the frame exactly as it always has, in the window's own
	// shape, but into m_prerotation_frame; the frame is turned into the swapchain image as the last
	// pass before the present. So no writer below (clear, blit, upscalers, calibration, overlays,
	// frame dump) changes at all. Frame generation is the one thing that moves: see the turn.
	const u32 pre_rotation = m_swapchain->is_headless() ? 0u : m_swapchain->get_pre_rotation();
	const VkImage swapchain_image = target_image;

	if (pre_rotation)
	{
		// The size every framebuffer and region below is cut to.
		const u32 frame_w = m_swapchain_dims.width;
		const u32 frame_h = m_swapchain_dims.height;
		const VkFormat frame_format = m_swapchain->get_surface_format();

		if (m_prerotation_frame &&
			(m_prerotation_frame->width() != frame_w || m_prerotation_frame->height() != frame_h || m_prerotation_frame->format() != frame_format))
		{
			vk::remove_framebuffers_with_image(m_prerotation_frame->value);
			vk::get_resource_manager()->dispose(m_prerotation_frame);
		}

		if (!m_prerotation_frame)
		{
			m_prerotation_frame = std::make_unique<vk::viewable_image>(*m_device, m_device->get_memory_mapping().device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
				VK_IMAGE_TYPE_2D, frame_format, frame_w, frame_h, 1, 1, 1, VK_SAMPLE_COUNT_1_BIT,
				VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_TILING_OPTIMAL,
				VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
				0, VMM_ALLOCATION_POOL_SYSTEM);
		}

		target_image = m_prerotation_frame->value;

		// The last flip's turn read this image (fragment shader) and its frame dump may have copied
		// it (transfer). The first write below starts from UNDEFINED, which waits for nothing, so
		// order it after those reads here.
		vk::insert_global_memory_barrier(*m_current_command_buffer,
			VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
			VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
			VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT,
			VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT);
	}

	VkRenderPass single_target_pass = VK_NULL_HANDLE;
	vk::framebuffer_holder* direct_fbo = nullptr;
	rsx::simple_array<vk::viewable_image*> calibration_src;

	const auto overlay_manager = RSX(m_ctx)->overlay_manager();
	const bool has_overlay = (overlay_manager && overlay_manager->has_visible());
#ifdef __APPLE__
	// Frames the GPU finished since the last flip go to the recorder first, so it does not ask for one it already has.
	recording_readback_drain();
#endif
	const bool user_asked_for_screenshot = g_user_asked_for_screenshot.exchange(false);
	// Remote play takes the recording hook too, but reads frames back on its own path (below).
	const u32 remote_play_max_size = g_remote_play_max_size.load();
	const bool remote_play_capture = remote_play_max_size && g_recording_mode != recording_mode::stopped && m_frame->can_consume_frame();
	const bool user_is_recording = !remote_play_max_size && (g_recording_mode != recording_mode::stopped && m_frame->can_consume_frame());
	const bool need_media_capture = user_asked_for_screenshot || user_is_recording;

#ifdef __APPLE__
	const auto render_overlays = [&](vk::framebuffer_holder* fbo, const areau& area, bool advance = true)
#else
	const auto render_overlays = [&](vk::framebuffer_holder* fbo, const areau& area)
#endif
	{
		if (!has_overlay) return;

		// Lock to avoid modification during run-update chain
		auto ui_renderer = vk::get_overlay_pass<vk::ui_overlay_renderer>();
		std::lock_guard lock(*overlay_manager);

		const areau display_area = {0, 0, static_cast<u32>(m_swapchain_dims.width), static_cast<u32>(m_swapchain_dims.height)};
		for (const auto& view : overlay_manager->get_views())
		{
			const areau render_area = view->use_window_space ? display_area : area;
#ifdef __APPLE__
			ui_renderer->run(*m_current_command_buffer, render_area, fbo, single_target_pass, m_texture_upload_buffer_ring_info, *view.get(), advance);
#else
			ui_renderer->run(*m_current_command_buffer, render_area, fbo, single_target_pass, m_texture_upload_buffer_ring_info, *view.get());
#endif
		}
	};

	// As render_overlays, once per eye. The second eye draws without stepping the overlays
	// (advance = false), so the performance overlay still counts each frame once.
	const auto render_overlays_cardboard = [&](vk::framebuffer_holder* fbo)
	{
		if (!has_overlay) return;

		auto ui_renderer = vk::get_overlay_pass<vk::ui_overlay_renderer>();
		std::lock_guard lock(*overlay_manager);

		const areau display_area = {0, 0, static_cast<u32>(m_swapchain_dims.width), static_cast<u32>(m_swapchain_dims.height)};
		for (const auto& view : overlay_manager->get_views())
		{
			if (view->use_window_space)
			{
				ui_renderer->run(*m_current_command_buffer, display_area, fbo, single_target_pass, m_texture_upload_buffer_ring_info, *view.get());
				continue;
			}

			ui_renderer->run(*m_current_command_buffer, areau(cardboard_eye[0]), fbo, single_target_pass, m_texture_upload_buffer_ring_info, *view.get());
			ui_renderer->run(*m_current_command_buffer, areau(cardboard_eye[1]), fbo, single_target_pass, m_texture_upload_buffer_ring_info, *view.get(), false);
		}
	};

	if (image_to_flip && remote_play_capture)
	{
		remote_capture_record(image_to_flip, buffer_width, buffer_height, remote_play_max_size);
	}
	else if (!remote_play_max_size && (m_remote_capture_marker || m_remote_capture_y || m_remote_capture_rgba))
	{
		remote_capture_release(false);
	}

	// WARNING: We have to do this here. We cannot touch the acquired image on the CB and then do a hard sync on it before it is submitted to the presentation engine.
	// That introduces a WRITE_AFTER_PRESENT (from the previous present) when we later try to present on a different CB
#ifdef __APPLE__
	// A recorded frame goes to a readback slot, and is dropped when none is free; a screenshot still waits for the GPU.
	recording_readback_slot* readback_slot = nullptr;
	if (image_to_flip && user_is_recording && !user_asked_for_screenshot)
	{
		readback_slot = recording_readback_acquire(usz{buffer_height} * buffer_width * 4);
	}

	if (image_to_flip && need_media_capture && (user_asked_for_screenshot || readback_slot))
#else
	if (image_to_flip && need_media_capture)
#endif
	{
		const usz sshot_size = buffer_height * buffer_width * 4;

#ifdef __APPLE__
		std::unique_ptr<vk::buffer> sshot_owned;
		if (!readback_slot)
		{
			sshot_owned = std::make_unique<vk::buffer>(*m_device, utils::align(sshot_size, 0x100000), m_device->get_memory_mapping().host_visible_coherent,
				VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VMM_ALLOCATION_POOL_UNDEFINED);
		}
		vk::buffer& sshot_vkbuf = readback_slot ? *readback_slot->buffer : *sshot_owned;
#else
		vk::buffer sshot_vkbuf(*m_device, utils::align(sshot_size, 0x100000), m_device->get_memory_mapping().host_visible_coherent,
			VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VMM_ALLOCATION_POOL_UNDEFINED);
#endif

		VkBufferImageCopy copy_info{};
		copy_info.bufferOffset = 0;
		copy_info.bufferRowLength = 0;
		copy_info.bufferImageHeight = 0;
		copy_info.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
		copy_info.imageSubresource.baseArrayLayer = 0;
		copy_info.imageSubresource.layerCount = 1;
		copy_info.imageSubresource.mipLevel = 0;
		copy_info.imageOffset.x = 0;
		copy_info.imageOffset.y = 0;
		copy_info.imageOffset.z = 0;
		copy_info.imageExtent.width = buffer_width;
		copy_info.imageExtent.height = buffer_height;
		copy_info.imageExtent.depth = 1;

		vk::image* image_to_copy = image_to_flip;

		if (g_cfg.video.record_with_overlays && has_overlay)
		{
			// The overlays are drawn into a copy of the game's frame, so the render pass has to be
			// in that copy's format, not the swapchain's. The two only agree by luck: a PS3 frame is
			// usually B8G8R8A8 while Android swapchains are R8G8B8A8, and the validation layer
			// flagged the framebuffer (VUID-VkFramebufferCreateInfo-pAttachments-00880).
			// single_target_pass is set again, for the swapchain, before the present path uses it.
			const auto key = vk::get_renderpass_key(image_to_flip->format());
			single_target_pass = vk::get_renderpass(*m_device, key);
			ensure(single_target_pass != VK_NULL_HANDLE);

			if (m_overlay_recording_img)
			{
				// Validate
				if (m_overlay_recording_img->format() != image_to_flip->format() ||
					m_overlay_recording_img->width() != image_to_flip->width() ||
					m_overlay_recording_img->height() != image_to_flip->height())
				{
					// Dispose correctly
					vk::remove_framebuffers_with_image(m_overlay_recording_img.get());
					vk::get_resource_manager()->dispose(m_overlay_recording_img);
				}
			}

			if (!m_overlay_recording_img)
			{
				m_overlay_recording_img = std::make_unique<vk::image>(*m_device, m_device->get_memory_mapping().device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
					VK_IMAGE_TYPE_2D, image_to_flip->format(), image_to_flip->width(), image_to_flip->height(), 1, 1, 1, VK_SAMPLE_COUNT_1_BIT,
					VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_TILING_OPTIMAL, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
					0, VMM_ALLOCATION_POOL_SYSTEM);
			}

			m_overlay_recording_img->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
			image_to_flip->push_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);

			const areai rect = areai(0, 0, buffer_width, buffer_height);
			vk::copy_image(*m_current_command_buffer, image_to_flip, m_overlay_recording_img.get(), rect, rect);

			image_to_flip->pop_layout(*m_current_command_buffer);
			m_overlay_recording_img->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

			vk::framebuffer_holder* sshot_fbo = vk::get_framebuffer(*m_device, buffer_width, buffer_height, VK_FALSE, single_target_pass, std::to_array<const vk::image*>({ m_overlay_recording_img.get() }));
			sshot_fbo->add_ref();
#ifdef __APPLE__
			// The screen's draw later in this flip steps the overlays; stepping them here too doubled the performance overlay's FPS.
			render_overlays(sshot_fbo, areau(rect), false);
#else
			render_overlays(sshot_fbo, areau(rect));
#endif
			sshot_fbo->release();

			image_to_copy = m_overlay_recording_img.get();
		}

		image_to_copy->push_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
		vk::copy_image_to_buffer(*m_current_command_buffer, image_to_copy, &sshot_vkbuf, copy_info);
		image_to_copy->pop_layout(*m_current_command_buffer);

#ifdef __APPLE__
		if (readback_slot)
		{
			recording_readback_queue(*readback_slot, buffer_width, buffer_height, image_to_copy->format() == VK_FORMAT_B8G8R8A8_UNORM);
		}
		else
		{
#endif
		// We need to disable the driver manager temporarily as this next section is out of sequence.
		// We're not supposed to be halting the GPU here and we certainly do not want to run driver management as we will end up deleting temp resources too early.
		auto& driver_manager = g_fxo->get<vk::driver_manager_thread>();
		driver_manager.set_enabled(false);

#if defined(__APPLE__) || defined(__ANDROID__)
		// Keep the disposed present source alive past this hard sync, as VKGSRender does before its async flush
		vk::get_resource_manager()->push_down_current_scope();
#endif
		if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[18]++; flush_command_queue(true);
		const auto src = sshot_vkbuf.map(0, sshot_size);
		std::vector<u8> sshot_frame(sshot_size);
		memcpy(sshot_frame.data(), src, sshot_size);
		sshot_vkbuf.unmap();

		// Restore the driver manager state to keep things from crashing...
		driver_manager.set_enabled(true);
#ifdef __APPLE__
		// The disabled manager dropped this sync's completions; without them a recording never frees what it disposes.
		driver_manager.notify_completed(vk::last_completed_event_id());
#endif

		const bool is_bgra = image_to_copy->format() == VK_FORMAT_B8G8R8A8_UNORM;
		if (user_asked_for_screenshot)
		{
			m_frame->take_screenshot(std::move(sshot_frame), buffer_width, buffer_height, is_bgra);
		}
		else
		{
			m_frame->present_frame(std::move(sshot_frame), buffer_width * 4, buffer_width, buffer_height, is_bgra);
		}
#ifdef __APPLE__
		}
#endif
	}

	// Vertical Stretch (Emu/RSX/vertical_stretch.h): the picture taller or shorter than the fit makes
	// it. Everything below draws it into the stretched rect; RPCS3's overlays (performance overlay,
	// dialogs, trophies) keep the fitted one, so their text keeps its shape. Not in Cardboard VR, which
	// lays out its own two pictures, nor in stereo 3D, whose pair the calibration pass composes from
	// whole images. The screenshot, recording and remote play above take the picture as the game drew it.
	const areai overlay_area = aspect_ratio;
	const u32 vertical_stretch = std::clamp<u32>(g_vertical_stretch.load(), 10, 300);

	if (vertical_stretch != 100 && image_to_flip && !cardboard_on && !avconfig.stereo_enabled)
	{
		const auto stretch = rsx::stretch_vertically(aspect_ratio, vertical_stretch, stretch_from_top,
			s32(m_swapchain_dims.height), buffer_height);

		if (stretch.cut_y1 || stretch.cut_y2)
		{
			// Past the window's top or bottom: the rows still on it go into an image of their own, which
			// every output path below takes whole, as it takes the game's image. A blit has to land inside
			// the window, the calibration and FSR passes read their source from its corner, and frame
			// generation takes (0, 0, width, height) of it. y1 is the window's top here, and the picture's.
			const u32 rows = buffer_height - stretch.cut_y1 - stretch.cut_y2;
			const VkFormat format = image_to_flip->format();

			if (m_vertical_stretch_rows &&
				(m_vertical_stretch_rows->width() != buffer_width || m_vertical_stretch_rows->height() != rows || m_vertical_stretch_rows->format() != format))
			{
				vk::remove_framebuffers_with_image(m_vertical_stretch_rows->value);
				vk::get_resource_manager()->dispose(m_vertical_stretch_rows);
			}

			if (!m_vertical_stretch_rows)
			{
				m_vertical_stretch_rows = std::make_unique<vk::viewable_image>(*m_device, m_device->get_memory_mapping().device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
					VK_IMAGE_TYPE_2D, format, buffer_width, rows, 1, 1, 1, VK_SAMPLE_COUNT_1_BIT,
					VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_TILING_OPTIMAL,
					VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
					0, VMM_ALLOCATION_POOL_SYSTEM);
			}

			// The last flip read this image (a blit, a shader, a compute upscaler or frame generation's
			// copy) and the copy below overwrites it, so order the copy after those reads.
			vk::insert_global_memory_barrier(*m_current_command_buffer,
				VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT,
				VK_ACCESS_TRANSFER_WRITE_BIT);

			m_vertical_stretch_rows->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
			vk::copy_image(*m_current_command_buffer, image_to_flip, m_vertical_stretch_rows.get(),
				areai{ 0, s32(stretch.cut_y1), s32(buffer_width), s32(stretch.cut_y1 + rows) },
				areai{ 0, 0, s32(buffer_width), s32(rows) });

			image_to_flip = m_vertical_stretch_rows.get();
			buffer_height = rows;
		}

		aspect_ratio = stretch.visible;
	}

	// ZeroFG takes the game's own image, at the game's size, on the plain output path: no calibration
	// pass, no stereo or Cardboard, and a blit upscaler (bilinear or nearest), which its Post repeats
	// when it scales the frame into the same area. Generating from the upscaled screen instead cost
	// the ratio of the two sizes (a 1280x720 game on a 2560x1200 window: 3.3x the pixels) for no
	// detail the game drew. RPCS3's overlays go apart then (zerofg_overlay_layer below). The other
	// output paths keep handing it the finished screen. Pre-rotation does not matter here: the game's
	// image and the layer are upright, and ZeroFG's presenter turns its own output.
	const output_scaling_mode zerofg_scaling = g_cfg.video.output_scaling.get();
	// SGSR too: the Post runs the same shaders, compiled from the same sources, on every output, Real and generated.
	u32 zerofg_upscaler = 0;
#ifdef __ANDROID__
	if (zerofg_scaling == output_scaling_mode::sgsr)
		zerofg_upscaler = 1;
	else if (zerofg_scaling == output_scaling_mode::sgsr_edge)
		zerofg_upscaler = 2;
#endif
	VKZeroFG::GameFrame::OutputPath zerofg_output_path;
	zerofg_output_path.gamma = avconfig.gamma;
	zerofg_output_path.full_rgb = g_cfg.video.full_rgb_range_output.get();
	zerofg_output_path.stereo = avconfig.stereo_enabled;
	zerofg_output_path.cardboard = cardboard_on;
	zerofg_output_path.has_game_image = image_to_flip != nullptr;
	zerofg_output_path.scaler = static_cast<u32>(zerofg_scaling);
	zerofg_output_path.scaler_supported = zerofg_scaling == output_scaling_mode::bilinear ||
		zerofg_scaling == output_scaling_mode::nearest || zerofg_upscaler != 0;
	// The game's gamma and the limited RGB range stay on the game's image in mono: the Post repeats the renderer's
	// video-out calibration (VideoOutCalibrationPass.glsl) on every output. That pass samples linearly and skips SGSR
	// (FSR alone runs before it, and FSR is not a scaler the Post has), so a calibrated frame goes to the Post as
	// linear and without the upscaler, the way the renderer would have drawn it.
	const bool zerofg_calibrated = !zerofg_output_path.full_rgb || !rsx::fcmp(zerofg_output_path.gamma, 1.f);
	if (zerofg_calibrated)
		zerofg_upscaler = 0;
	const bool zerofg_game_path = !zerofg_output_path.cardboard && !zerofg_output_path.stereo &&
		zerofg_output_path.scaler_supported;
	const bool zerofg_game_frame = zerofg_output_path.has_game_image && zerofg_game_path;
	// The game's picture size on that path, also for a present without a game image (a boot screen,
	// handed over finished): the output resolution at the resolution scale, which the game's image
	// will have. ZeroFG never generates past it (GameFrame::game_width).
	u32 zerofg_game_w = 0;
	u32 zerofg_game_h = 0;
	const u32 zerofg_game_scale = zerofg_game_path ? static_cast<u32>(g_cfg.video.resolution_scale_percent) : 0;
	if (zerofg_game_path)
	{
		if (image_to_flip)
			std::tie(zerofg_game_w, zerofg_game_h) = std::make_tuple(buffer_width, buffer_height);
		else
			std::tie(zerofg_game_w, zerofg_game_h) = rsx::apply_resolution_scale<true>(
				RSX(m_ctx)->resolution_scaling_config, static_cast<u16>(buffer_width), static_cast<u16>(buffer_height));
	}
	// ... and while its presenter owns the window, this renderer's offscreen image reaches no screen:
	// nothing is cleared, scaled or drawn into it then (a frame dump still gets it whole).
	const bool zerofg_screen_unused = zerofg_game_frame && m_swapchain->is_offscreen() && VKZeroFG::OwnsOutput() &&
		VKZeroFG::WantsFrames() && !m_frame_dump.take_screen;

	// Coverage, not just inset.
	//
	// target_layout is now UNDEFINED on the WSI path, so any pixel the blit does not write is
	// genuine driver garbage rather than the previous frame -- and on a UBWC-capable tiler an
	// UNDEFINED transition can reset compression metadata for the whole image, so the leftover
	// strip is noise, not stale pixels. x1/y1 alone do not prove full coverage:
	// convert_aspect_ratio_impl (rsx_utils.cpp) computes width = output.width * ratio with a
	// truncating cast and then x1 = (output.width - width) / 2 with INTEGER division, so a
	// one-pixel shortfall lands entirely on x2/y2 with x1/y1 still 0. 1366x768 at 16:9 yields
	// exactly (0,0,1365,768). aspect_convert_region reproduces the same shape for any
	// non-integral stretch, and returns a degenerate areau{}, which this also catches.
	//
	// Compared against the swapchain's real extent rather than m_swapchain_dims, because
	// vkCmdClearColorImage clears the whole VkImage regardless, and this also covers the transient
	// window where m_swapchain_dims lags the actual image size (Android rotation, a WSI
	// currentExtent override). Exact-fit and stretch_to_display_area cases are unaffected, so the
	// extra clear costs nothing in the normal path.
	if (!zerofg_screen_unused && (!image_to_flip || cardboard_on || aspect_ratio.x1 || aspect_ratio.y1 ||
		u32(aspect_ratio.x2) < m_swapchain->get_width() ||
		u32(aspect_ratio.y2) < m_swapchain->get_height()))
	{
		// Clear the window background to black
		VkClearColorValue clear_black {};
		vk::change_image_layout(*m_current_command_buffer, target_image, target_layout, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, subresource_range);

		// Assign BEFORE the WAW barrier below, not after it.
		//
		// The barrier orders the clear against the writes that follow, both of them in
		// TRANSFER_DST_OPTIMAL. It was passing target_layout, which at this point still held
		// present_layout -- so it declared a PRESENT_SRC_KHR -> PRESENT_SRC_KHR transition on an
		// image the line above had already moved to TRANSFER_DST_OPTIMAL. That is an oldLayout
		// that does not match the image's real layout, and on any driver that honours the
		// declaration it is a full-surface re-tile/decompress on every letterboxed frame.
		target_layout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;

		vkCmdClearColorImage(*m_current_command_buffer, target_image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &clear_black, 1, &subresource_range);

		// Prevent WAW on transfer writes
		vk::insert_image_memory_barrier(
			*m_current_command_buffer,
			target_image,
			target_layout,
			target_layout,
			VK_PIPELINE_STAGE_TRANSFER_BIT,
			VK_PIPELINE_STAGE_TRANSFER_BIT,
			VK_ACCESS_TRANSFER_WRITE_BIT,
			VK_ACCESS_TRANSFER_WRITE_BIT,
			subresource_range
		);
	}

	const output_scaling_mode output_scaling = g_cfg.video.output_scaling.get();

	if (!m_upscaler || m_output_scaling != output_scaling)
	{
		m_output_scaling = output_scaling;

		// Hand the outgoing upscaler to the GC instead of letting the assignment below delete it.
		//
		// This runs on the flip path, so it fires the moment the setting changes -- with the frame
		// that was just submitted still in flight. Destroying it here destroys pipelines, samplers
		// and descriptor sets that command buffers on the GPU still reference, which is undefined
		// and surfaces as a fault inside the driver rather than in our code: switching output
		// scaling to SGSR mid-game crashed at 0xe1 inside vulkan.ad08xx.so, one frame after the
		// switch. The GC already exists for exactly this and releases the pointer, so the branches
		// below still assign into an empty unique_ptr.
		if (m_upscaler)
		{
			vk::get_resource_manager()->dispose(m_upscaler);
		}

		if (m_output_scaling == output_scaling_mode::nearest)
		{
			m_upscaler = std::make_unique<vk::nearest_upscale_pass>();
		}
		else if (m_output_scaling == output_scaling_mode::fsr)
		{
			m_upscaler = std::make_unique<vk::fsr_upscale_pass>();
		}
#if defined(__ANDROID__) || (defined(__APPLE__) && TARGET_OS_IPHONE)
		else if (m_output_scaling == output_scaling_mode::shader)
		{
			m_upscaler = std::make_unique<vk::librashader_upscale_pass>();
		}
#endif
#ifdef __ANDROID__
		else if (m_output_scaling == output_scaling_mode::sgsr)
		{
			m_upscaler = std::make_unique<vk::sgsr_upscale_pass>(false);
		}
		else if (m_output_scaling == output_scaling_mode::sgsr_edge)
		{
			m_upscaler = std::make_unique<vk::sgsr_upscale_pass>(true);
		}
#endif
		else
		{
			m_upscaler = std::make_unique<vk::bilinear_upscale_pass>();
		}
	}

	if (cardboard_on)
	{
		// Each eye through the calibration pass: it samples its source, so the same picture can be
		// drawn twice, and it applies gamma and the RGB range the same way the single picture gets
		// them. A game drawing in stereo 3D gives each eye its own view (left, right) instead of
		// the side-by-side or anaglyph composition the 3D modes make of the pair: from its two
		// images, or from the two parts of its one image when it drew the pair into one.
		//
		// FSR scales the picture to the eye's size first, as for the whole picture on the
		// calibration path; not for a pair in one image, which it would scale as one picture. The
		// other upscalers (SGSR, RetroArch shaders) are not run in this mode: the pass filters the
		// picture to each eye's size bilinearly.
		const bool use_full_rgb_range_output = g_cfg.video.full_rgb_range_output.get();
		const bool stereo_pair = avconfig.stereo_enabled && image_to_flip2;
		const bool stereo_one_image = avconfig.stereo_enabled && stereo_single_image;
		vk::viewable_image* eye_source[2] = { image_to_flip, stereo_pair ? image_to_flip2 : image_to_flip };

		if (m_output_scaling == output_scaling_mode::fsr && !stereo_one_image)
		{
			VkImageBlit request = {};
			request.srcSubresource = { image_to_flip->aspect(), 0, 0, 1 };
			request.dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
			request.srcOffsets[0] = { 0, 0, 0 };
			request.srcOffsets[1] = { s32(buffer_width), s32(buffer_height), 1 };
			request.dstOffsets[0] = { 0, 0, 0 };
			request.dstOffsets[1] = { cardboard_eye[0].width(), cardboard_eye[0].height(), 1 };

			eye_source[0] = m_upscaler->scale_output(*m_current_command_buffer, image_to_flip, VK_NULL_HANDLE, VK_IMAGE_LAYOUT_UNDEFINED, request, UPSCALE_LEFT_VIEW);
			eye_source[1] = stereo_pair
				? m_upscaler->scale_output(*m_current_command_buffer, image_to_flip2, VK_NULL_HANDLE, VK_IMAGE_LAYOUT_UNDEFINED, request, UPSCALE_RIGHT_VIEW)
				: eye_source[0];
		}

		vk::change_image_layout(*m_current_command_buffer, target_image, target_layout, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, subresource_range);
		target_layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;

		const auto key = vk::get_renderpass_key(m_swapchain->get_surface_format());
		single_target_pass = vk::get_renderpass(*m_device, key);
		ensure(single_target_pass != VK_NULL_HANDLE);

		direct_fbo = vk::get_framebuffer(*m_device, m_swapchain_dims.width, m_swapchain_dims.height, VK_FALSE, single_target_pass, m_swapchain->get_surface_format(), target_image);
		direct_fbo->add_ref();

		for (u32 eye = 0; eye < 2; ++eye)
		{
			rsx::simple_array<vk::viewable_image*> eye_src;
			eye_src.push_back(eye_source[eye]);

			vk::get_overlay_pass<vk::video_out_calibration_pass>()->run(
				*m_current_command_buffer, areau(cardboard_eye[eye]), direct_fbo, eye_src,
				avconfig.gamma, !use_full_rgb_range_output, false, single_target_pass,
				stereo_one_image ? s32(eye) : -1);
		}

		direct_fbo->release();
	}
	else if (image_to_flip && !zerofg_screen_unused)
	{
		const bool use_full_rgb_range_output = g_cfg.video.full_rgb_range_output.get();

		if (!use_full_rgb_range_output || !rsx::fcmp(avconfig.gamma, 1.f) || avconfig.stereo_enabled) [[unlikely]]
		{
			if (image_to_flip) calibration_src.push_back(image_to_flip);
			if (image_to_flip2) calibration_src.push_back(image_to_flip2);

			if (m_output_scaling == output_scaling_mode::fsr && !avconfig.stereo_enabled) // 3D will be implemented later
			{
				// Run upscaling pass before the rest of the output effects pipeline
				// This can be done with all upscalers but we already get bilinear upscaling for free if we just out the filters directly
				VkImageBlit request = {};
				request.srcSubresource = { image_to_flip->aspect(), 0, 0, 1 };
				request.dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
				request.srcOffsets[0] = { 0, 0, 0 };
				request.srcOffsets[1] = { s32(buffer_width), s32(buffer_height), 1 };
				request.dstOffsets[0] = { 0, 0, 0 };
				request.dstOffsets[1] = { aspect_ratio.width(), aspect_ratio.height(), 1 };

				for (unsigned i = 0; i < calibration_src.size(); ++i)
				{
					const rsx::flags32_t mode = (i == 0) ? UPSCALE_LEFT_VIEW : UPSCALE_RIGHT_VIEW;
					calibration_src[i] = m_upscaler->scale_output(*m_current_command_buffer, image_to_flip, VK_NULL_HANDLE, VK_IMAGE_LAYOUT_UNDEFINED, request, mode);
				}
			}

			vk::change_image_layout(*m_current_command_buffer, target_image, target_layout, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, subresource_range);
			target_layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;

			const auto key = vk::get_renderpass_key(m_swapchain->get_surface_format());
			single_target_pass = vk::get_renderpass(*m_device, key);
			ensure(single_target_pass != VK_NULL_HANDLE);

			direct_fbo = vk::get_framebuffer(*m_device, m_swapchain_dims.width, m_swapchain_dims.height, VK_FALSE, single_target_pass, m_swapchain->get_surface_format(), target_image);
			direct_fbo->add_ref();

			vk::get_overlay_pass<vk::video_out_calibration_pass>()->run(
				*m_current_command_buffer, areau(aspect_ratio), direct_fbo, calibration_src,
				avconfig.gamma, !use_full_rgb_range_output, avconfig.stereo_enabled, single_target_pass);

			direct_fbo->release();
		}
		else
		{
			// Do raw transfer here as there is no image object associated with textures owned by the driver (TODO)
			VkImageBlit rgn = {};
			rgn.srcSubresource = { image_to_flip->aspect(), 0, 0, 1 };
			rgn.dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
			rgn.srcOffsets[0] = { 0, 0, 0 };
			rgn.srcOffsets[1] = { s32(buffer_width), s32(buffer_height), 1 };
			rgn.dstOffsets[0] = { aspect_ratio.x1, aspect_ratio.y1, 0 };
			rgn.dstOffsets[1] = { aspect_ratio.x2, aspect_ratio.y2, 1 };

			if (target_layout != VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
			{
				vk::change_image_layout(*m_current_command_buffer, target_image, target_layout, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, subresource_range);
				target_layout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
			}

			// target_image is the swapchain image, so the swapchain owns its format. Passes that
			// render into it rather than blitting need the real one; see upscaler::set_present_format.
			m_upscaler->set_present_format(m_swapchain->get_surface_format());
			m_upscaler->scale_output(*m_current_command_buffer, image_to_flip, target_image, target_layout, rgn, UPSCALE_AND_COMMIT | UPSCALE_DEFAULT_VIEW);

			// Flush a pass that RENDERS into the swapchain image, before anything waits on it.
			//
			// Same hazard the frame generator hit: queue_submit defers to the offloader thread when
			// multithreaded RSX is on, so work recorded here has not been submitted when the present
			// path goes on to wait for it. The blit upscalers survive that because vkCmdBlitImage
			// leaves nothing for the present to synchronise against; a chain that renders its own
			// passes does, and the wait never completes -- the RSX ends up spinning in
			// fence::wait_flush for a submit that is still sitting in the offloader queue.
			//
			// Reported as RetroArch shaders hanging the emulator, with the game then refusing to
			// restart because the RSX thread could not be joined.
			if (m_upscaler->is_rendering_pass() && g_cfg.video.multithreaded_rsx)
			{
				m_current_command_buffer->flush();
			}
		}
	}

	if (g_cfg.video.debug_overlay || has_overlay)
	{
		// The unused screen gets no overlays: they go on ZeroFG's layer, which steps them then.
		if (!zerofg_screen_unused)
		{
			if (target_layout != VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
			{
				// Change the image layout whilst setting up a dependency on waiting for the blit op to finish before we start writing
				VkImageMemoryBarrier barrier = {};
				barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
				barrier.newLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
				barrier.oldLayout = target_layout;
				barrier.image = target_image;
				barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
				barrier.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT;
				barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
				barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
				barrier.subresourceRange = subresource_range;
				vkCmdPipelineBarrier(*m_current_command_buffer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_DEPENDENCY_BY_REGION_BIT, 0, nullptr, 0, nullptr, 1, &barrier);

				target_layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
			}

			if (!direct_fbo)
			{
				const auto key = vk::get_renderpass_key(m_swapchain->get_surface_format());
				single_target_pass = vk::get_renderpass(*m_device, key);
				ensure(single_target_pass != VK_NULL_HANDLE);

				direct_fbo = vk::get_framebuffer(*m_device, m_swapchain_dims.width, m_swapchain_dims.height, VK_FALSE, single_target_pass, m_swapchain->get_surface_format(), target_image);
			}

			direct_fbo->add_ref();

			if (cardboard_on)
			{
				render_overlays_cardboard(direct_fbo);
			}
			else
			{
				render_overlays(direct_fbo, areau(overlay_area));
			}

			direct_fbo->release();
		}

		if (g_cfg.video.debug_overlay && res())
		{
			const auto num_dirty_textures = res()->texture_cache.get_unreleased_textures_count();
			const auto texture_memory_size = res()->texture_cache.get_texture_memory_in_use() / (1024 * 1024);
			const auto tmp_texture_memory_size = res()->texture_cache.get_temporary_memory_in_use() / (1024 * 1024);
			const auto num_flushes = res()->texture_cache.get_num_flush_requests();
			const auto num_mispredict = res()->texture_cache.get_num_cache_mispredictions();
			const auto num_speculate = res()->texture_cache.get_num_cache_speculative_writes();
			const auto num_misses = res()->texture_cache.get_num_cache_misses();
			const auto num_unavoidable = res()->texture_cache.get_num_unavoidable_hard_faults();
			const auto cache_miss_ratio = static_cast<u32>(ceil(res()->texture_cache.get_cache_miss_ratio() * 100));
			const auto num_texture_upload = res()->texture_cache.get_texture_upload_calls_this_frame();
			const auto num_texture_upload_miss = res()->texture_cache.get_texture_upload_misses_this_frame();
			const auto texture_upload_miss_ratio = res()->texture_cache.get_texture_upload_miss_percentage();
			const auto texture_copies_ellided = res()->texture_cache.get_texture_copies_ellided_this_frame();
			const auto vertex_cache_hit_count = (info.stats.vertex_cache_request_count - info.stats.vertex_cache_miss_count);
			const auto vertex_cache_hit_ratio = info.stats.vertex_cache_request_count
				? (vertex_cache_hit_count * 100) / info.stats.vertex_cache_request_count
				: 0;
			const auto program_cache_lookups = info.stats.program_cache_lookups_total;
			const auto program_cache_ellided = info.stats.program_cache_lookups_ellided;
			const auto program_cache_ellision_rate = program_cache_lookups
				? (program_cache_ellided * 100) / program_cache_lookups
				: 0;

			rsx::overlays::set_debug_overlay_text(fmt::format(
				"Internal Resolution:      %s\n"
				"RSX Load:                 %3d%%\n"
				"draw calls: %17d\n"
				"submits: %20d\n"
				"draw call setup: %12dus\n"
				"vertex upload time: %9dus\n"
				"texture upload time: %8dus\n"
				"draw call execution: %8dus\n"
				"submit and flip: %12dus\n"
				"Unreleased textures: %8d\n"
				"Texture cache memory: %7dM\n"
				"Temporary texture memory: %3dM\n"
				"Flush requests: %13d  = %2d (%3d%%) hard faults, %2d unavoidable, %2d misprediction(s), %2d speculation(s)\n"
				"Texture uploads: %12u (%u from CPU - %02u%%, %u copies avoided)\n"
				"Vertex cache hits: %10u/%u (%u%%)\n"
				"Program cache lookup ellision: %u/%u (%u%%)",
				info.stats.framebuffer_stats.to_string(RSX(m_ctx)->resolution_scaling_config, !m_config.supports_hw_msaa),
				RSX(m_ctx)->get_load(), info.stats.draw_calls, info.stats.submit_count, info.stats.setup_time, info.stats.vertex_upload_time,
				info.stats.textures_upload_time, info.stats.draw_exec_time, info.stats.flip_time,
				num_dirty_textures, texture_memory_size, tmp_texture_memory_size,
				num_flushes, num_misses, cache_miss_ratio, num_unavoidable, num_mispredict, num_speculate,
				num_texture_upload, num_texture_upload_miss, texture_upload_miss_ratio, texture_copies_ellided,
				vertex_cache_hit_count, info.stats.vertex_cache_request_count, vertex_cache_hit_ratio,
				program_cache_ellided, program_cache_lookups, program_cache_ellision_rate)
			);
		}
	}

	// Hand the finished frame to frame generation.
	//
	// HERE, after the overlays and before the image becomes PRESENT_SRC, so what framegen
	// interpolates is exactly what the user sees. It used to capture image_to_flip -- the game
	// image, upstream of the output pipeline and of every overlay -- and since generated frames are
	// presented straight from framegen's output, the performance overlay ended up on real frames
	// only. Presenting generated/real/generated/real then blinked it at half the display rate.
	//
	// This is also the one place that covers every configuration: presentation splits into a
	// calibration pass and a raw blit depending on scaling mode and stereo, and both converge here.
	//
	// Still gated on image_to_flip, which is what the old site got for free by sitting inside that
	// branch. Without the gate this also captures frames the GAME did not draw -- the PPU/SPU
	// compilation screen is the obvious one, being overlay on a cleared background -- and
	// interpolating a progress dialog produced exactly the flicker that moving the capture was
	// meant to remove.
	//
	// A swapchain image is not usable as a pass input, so this copies it into a plain device-local
	// VkImage on our own device (vk::frame_gen::shared_image). There is no second device and no
	// AHardwareBuffer. Returns false and costs nothing when the feature is off, which is the default.
	//
	// EXCEPT on the plain path -- no calibration pass and a blit upscaler, which is the default.
	// There a generated frame can be put on screen exactly as the real one was: the same scaled
	// blit into the same area, then the overlays drawn on top of it rather than interpolated. So
	// the passes run on the game image at the game's own size instead of the screen's, which costs
	// less by the ratio of the two (720p on a 1080p screen: 2.25x fewer pixels to generate). Every
	// other output mode renders through passes a generated frame would need a run of its own of,
	// so those keep capturing the finished screen.
	// ZeroFG takes the game's own image on the same plain path (zerofg_game_frame), with RPCS3's
	// overlays (performance overlay, dialogs, trophies) on a layer of their own its Post lays over
	// every output, Real and generated, sharp and never interpolated. On the other paths it takes this
	// image, the finished screen with the overlays on it. Either way the Post puts the frame back where
	// this present drew it.
	//
	// NOT only once it owns the window. ZeroFG counts the game's frames (NoteSourceFrame) and qualifies
	// their cadence while this renderer still presents on a real swapchain; only then does it accept
	// frames, take the window and have this renderer go offscreen. Gating this on is_offscreen() waited
	// for a handoff that needs these very calls, and ZeroFG never armed.
	{
		VKZeroFG::NoteSourceFrame();

		if (VKZeroFG::WantsFrames() && zerofg_game_frame)
		{
			VKZeroFG::GameFrame zerofg_frame;

			if (has_overlay)
			{
				// The overlays over black (P, top half) and over white (W, bottom half): P is their colour
				// weighted by their coverage and W - P what they leave of the picture under them, all the
				// Post needs (P + frame * (W - P)) through ZeroFG's 10-bit handoff, whose alpha has two
				// bits. Stepped here only when the screen above did not draw them.
				const u32 layer_w = m_swapchain_dims.width;
				const u32 layer_h = m_swapchain_dims.height;
				constexpr VkFormat layer_format = VK_FORMAT_R8G8B8A8_UNORM;

				if (m_zerofg_overlay_layer && (m_zerofg_overlay_layer->width() != layer_w || m_zerofg_overlay_layer->height() != layer_h * 2))
				{
					vk::remove_framebuffers_with_image(m_zerofg_overlay_layer.get());
					vk::get_resource_manager()->dispose(m_zerofg_overlay_layer);
				}

				if (!m_zerofg_overlay_layer)
				{
					m_zerofg_overlay_layer = std::make_unique<vk::image>(*m_device, m_device->get_memory_mapping().device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
						VK_IMAGE_TYPE_2D, layer_format, layer_w, layer_h * 2, 1, 1, 1, VK_SAMPLE_COUNT_1_BIT,
						VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_TILING_OPTIMAL, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
						0, VMM_ALLOCATION_POOL_SYSTEM);
				}

				vk::image* const layer = m_zerofg_overlay_layer.get();

				// All of it black, then the bottom half white inside the render pass the overlays draw in.
				layer->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
				const VkClearColorValue black {};
				const VkImageSubresourceRange whole = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
				vkCmdClearColorImage(*m_current_command_buffer, layer->value, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &whole);
				layer->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

				const VkRenderPass layer_pass = vk::get_renderpass(*m_device, vk::get_renderpass_key(layer_format));
				ensure(layer_pass != VK_NULL_HANDLE);
				vk::framebuffer_holder* layer_fbo = vk::get_framebuffer(*m_device, layer_w, layer_h * 2, VK_FALSE, layer_pass, std::to_array<const vk::image*>({ layer }));
				layer_fbo->add_ref();

				vk::get_overlay_pass<vk::attachment_clear_pass>()->run(*m_current_command_buffer, layer_fbo,
					VkRect2D{ { 0, s32(layer_h) }, { layer_w, layer_h } }, 0xF0, color4f(1.f, 1.f, 1.f, 1.f), layer_pass);

				{
					auto ui_renderer = vk::get_overlay_pass<vk::ui_overlay_renderer>();
					std::lock_guard lock(*overlay_manager);

					const areau game_area = areau(overlay_area);
					for (const auto& view : overlay_manager->get_views())
					{
						for (u32 plane = 0; plane < 2; ++plane)
						{
							const u32 top = plane * layer_h;
							const areau area = view->use_window_space ? areau{ 0, top, layer_w, top + layer_h }
								: areau{ game_area.x1, game_area.y1 + top, game_area.x2, game_area.y2 + top };
							ui_renderer->run(*m_current_command_buffer, area, layer_fbo, layer_pass, m_texture_upload_buffer_ring_info,
								*view.get(), plane == 1 && zerofg_screen_unused);
						}
					}
				}

				layer_fbo->release();
				layer->change_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);

				zerofg_frame.overlay = layer->value;
				zerofg_frame.overlay_width = layer_w;
				zerofg_frame.overlay_height = layer_h;
			}

			// The game's picture, the part the blit above takes, and where it draws it.
			image_to_flip->push_layout(*m_current_command_buffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
			zerofg_frame.image = image_to_flip->value;
			zerofg_frame.src[2] = static_cast<s32>(buffer_width);
			zerofg_frame.src[3] = static_cast<s32>(buffer_height);
			zerofg_frame.draw[0] = static_cast<float>(aspect_ratio.x1);
			zerofg_frame.draw[1] = static_cast<float>(aspect_ratio.y1);
			zerofg_frame.draw[2] = static_cast<float>(aspect_ratio.x2);
			zerofg_frame.draw[3] = static_cast<float>(aspect_ratio.y2);
			zerofg_frame.linear = zerofg_calibrated || zerofg_scaling != output_scaling_mode::nearest;
			zerofg_frame.upscaler = zerofg_upscaler;
			// As sgsr_pass.cpp: Qualcomm's edge_sharpness is 0..2, one percent of the slider worth 0.01.
			zerofg_frame.upscaler_sharpness = g_cfg.video.sgsr_sharpening_intensity * 0.01f;
			zerofg_frame.game_width = zerofg_game_w;
			zerofg_frame.game_height = zerofg_game_h;
			zerofg_frame.resolution_scale = zerofg_game_scale;
			zerofg_frame.output_path = zerofg_output_path;
			zerofg_frame.output_width = m_swapchain_dims.width;
			zerofg_frame.output_height = m_swapchain_dims.height;
			VKZeroFG::CaptureGameFrame(*m_current_command_buffer, zerofg_frame);
			image_to_flip->pop_layout(*m_current_command_buffer);
			m_zerofg_captured = true;
		}
		// A real swapchain's image can be read only if it was made with TRANSFER_SRC (swapchain.cpp).
		else if (VKZeroFG::WantsFrames() && (m_swapchain->is_offscreen() || vk::g_swapchain_transfer_src))
		{
			vk::change_image_layout(*m_current_command_buffer, target_image, target_layout, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, subresource_range);
			target_layout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;

			const s32 screen_w = static_cast<s32>(m_swapchain_dims.width);
			const s32 screen_h = static_cast<s32>(m_swapchain_dims.height);

			VKZeroFG::GameFrame zerofg_frame;
			zerofg_frame.image = target_image;
			zerofg_frame.src[2] = screen_w;
			zerofg_frame.src[3] = screen_h;
			zerofg_frame.draw[2] = static_cast<float>(screen_w);
			zerofg_frame.draw[3] = static_cast<float>(screen_h);
			zerofg_frame.linear = true;
			zerofg_frame.game_width = zerofg_game_w;
			zerofg_frame.game_height = zerofg_game_h;
			zerofg_frame.resolution_scale = zerofg_game_scale;
			zerofg_frame.output_path = zerofg_output_path;
			zerofg_frame.output_width = m_swapchain_dims.width;
			zerofg_frame.output_height = m_swapchain_dims.height;
			VKZeroFG::CaptureGameFrame(*m_current_command_buffer, zerofg_frame);
			m_zerofg_captured = true;
		}
	}

	// Generation runs on the game's picture whenever the real frame reaches the screen through
	// m_upscaler alone: then a generated frame can take the same road. That includes the output
	// passes (RetroArch shaders, FSR, SGSR), which run on every frame, real and generated, AFTER
	// generation. Capturing the finished screen instead generated from the shaded picture: a CRT
	// preset's scanlines and mask moved with the motion and tore on fast camera turns, and every
	// pass ran at the screen's size rather than the game's.
	const bool framegen_plain_output = image_to_flip && !pre_rotation && !avconfig.stereo_enabled && !cardboard_on &&
		g_cfg.video.full_rgb_range_output.get() && rsx::fcmp(avconfig.gamma, 1.f) && m_upscaler;

	if (framegen_plain_output)
	{
		if (vk::frame_gen::capture_game_frame(*m_current_command_buffer, *m_device, image_to_flip,
			buffer_width, buffer_height, m_swapchain_dims.width, m_swapchain_dims.height))
		{
			m_framegen_present_area = aspect_ratio;
			m_framegen_overlay_area = overlay_area;
			m_framegen_filter = (m_output_scaling == output_scaling_mode::nearest) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR;
			m_framegen_upscaled = m_output_scaling != output_scaling_mode::bilinear &&
				m_output_scaling != output_scaling_mode::nearest;
		}
	}
	else if (image_to_flip && !pre_rotation)
	{
		vk::frame_gen::capture_presented_frame(*m_current_command_buffer, *m_device,
			// present_layout, NOT target_layout.
			//
			// generate() records into its own command buffer, submitted AFTER this frame's --
			// and the transition just below moves the image to present_layout before then. Handing
			// it target_layout meant its barrier declared an oldLayout the image was no longer in,
			// and restored that same wrong layout afterwards, so the frame was presented outside
			// PRESENT_SRC_KHR. Both are spec violations, and on a driver that really re-tiles
			// between the two they corrupt the presented image.
			target_image, present_layout, m_swapchain_dims.width, m_swapchain_dims.height,
			buffer_width, buffer_height);
	}

	// Frame dump: copy out the swapchain image as it will be presented, to tell a frame that was
	// rendered wrong from one that only reached the screen wrong. It joins the final image's copy,
	// and both are written once this frame's commands have finished.
	vk::command_buffer_chunk* dump_cb = nullptr;

	if (m_frame_dump.take_screen) [[unlikely]]
	{
		m_frame_dump.take_screen = false;

		if (!m_frame_dump.stop_reason.empty())
		{
			// A limit was reached: frame_dump_finish says which, and nothing more is written.
		}
		else if (m_swapchain->is_headless() || !vk::g_swapchain_transfer_src)
		{
			// Reading a WSI image needs TRANSFER_SRC, which the swapchain only asks for when frame
			// generation is on or ARMSX3_DUMP_PASSES was set at boot.
			m_frame_dump.index += "The screen buffer was not saved: this swapchain cannot be read back.\n";
		}
		else
		{
			frame_dump_copy copy;
			copy.width = m_swapchain->get_width();
			copy.height = m_swapchain->get_height();
			copy.format = m_swapchain->get_surface_format();
			copy.bpp = vk::get_format_texel_width(copy.format);
			copy.size = u64{copy.width} * copy.height * copy.bpp;
			copy.why = "screen";
			copy.desc = "the swapchain image, as it is handed to the display";
			copy.draws = umax;
			copy.name = fmt::format("%03u_screen_%ux%u.png", m_frame_dump.images + static_cast<u32>(m_frame_dump_pending.size()), copy.width, copy.height);
			copy.buf = std::make_unique<vk::buffer>(*m_device, copy.size,
				m_device->get_memory_mapping().host_visible_coherent, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT,
				VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VMM_ALLOCATION_POOL_SYSTEM);

			vk::change_image_layout(*m_current_command_buffer, target_image, target_layout, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, subresource_range);
			target_layout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;

			VkBufferImageCopy region{};
			region.imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
			region.imageExtent = { copy.width, copy.height, 1 };
			vkCmdCopyImageToBuffer(*m_current_command_buffer, target_image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, copy.buf->value, 1, &region);

			m_frame_dump_pending.push_back(std::move(copy));
		}

		if (!m_frame_dump_pending.empty())
		{
			vk::insert_global_memory_barrier(*m_current_command_buffer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
				VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
		}

		dump_cb = m_current_command_buffer;
	}

	if (pre_rotation)
	{
		// The turn: the assembled frame into the swapchain image, turned to the panel.
		vk::change_image_layout(*m_current_command_buffer, target_image, target_layout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, subresource_range);
		m_prerotation_frame->current_layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;

		// Acquired images are undefined, and the turn writes every pixel of this one.
		vk::change_image_layout(*m_current_command_buffer, swapchain_image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, subresource_range);

		const auto turn_key = vk::get_renderpass_key(m_swapchain->get_surface_format());
		const VkRenderPass turn_pass = vk::get_renderpass(*m_device, turn_key);
		ensure(turn_pass != VK_NULL_HANDLE);

		auto* turn_fbo = vk::get_framebuffer(*m_device, m_swapchain->get_image_width(), m_swapchain->get_image_height(), VK_FALSE,
			turn_pass, m_swapchain->get_surface_format(), swapchain_image);
		turn_fbo->add_ref();

		switch (pre_rotation)
		{
		case 1:
			vk::get_overlay_pass<vk::present_rotation_pass_90>()->run(*m_current_command_buffer, turn_fbo, m_prerotation_frame.get(), turn_pass);
			break;
		case 2:
			vk::get_overlay_pass<vk::present_rotation_pass_180>()->run(*m_current_command_buffer, turn_fbo, m_prerotation_frame.get(), turn_pass);
			break;
		default:
			vk::get_overlay_pass<vk::present_rotation_pass_270>()->run(*m_current_command_buffer, turn_fbo, m_prerotation_frame.get(), turn_pass);
			break;
		}

		turn_fbo->release();

		target_image = swapchain_image;
		target_layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;

		// Frame generation captures the TURNED image: it interpolates turned frames, and
		// present_generated_frame copies them straight into the swapchain, which then needs no
		// turning of its own. Its plain path draws into the swapchain unturned, so it is off while
		// the swapchain is turned (framegen_plain_output). present_layout for the reason given at
		// the unturned capture above.
		if (image_to_flip)
		{
			vk::frame_gen::capture_presented_frame(*m_current_command_buffer, *m_device,
				swapchain_image, present_layout, m_swapchain->get_image_width(), m_swapchain->get_image_height(),
				buffer_width, buffer_height);
		}
	}

	if (target_layout != present_layout)
	{
		vk::change_image_layout(*m_current_command_buffer, target_image, target_layout, present_layout, subresource_range);
	}

	queue_swap_request();

	if (dump_cb) [[unlikely]]
	{
		// The copies ride in this frame's own command buffers, so wait for the last one to land.
		if (!m_frame_dump_pending.empty())
		{
			dump_cb->wait(FRAME_PRESENT_TIMEOUT);
			frame_dump_write_pending();
		}

		frame_dump_finish();
	}

	m_ctx->stats.flip_time = m_profiler.duration();

	m_frame->flip(m_context);
	return true;
}

void VKGSRender::post_present()
{
	// Data sync
	const rsx::surface_scaling_config_t active_res_scaling_config =
	{
		.scale_percent = static_cast<u16>(g_cfg.video.resolution_scale_percent),
		.min_scalable_dimension = static_cast<u16>(g_cfg.video.min_scalable_dimension),
	};

	if (res() && active_res_scaling_config != res()->surface_cache.scaling_config())
	{
		// First, try to reclaim any memory since the res scale upgrade is so memory intensive
		if (const auto severity = vk::vmm_determine_memory_load_severity();
			severity > rsx::problem_severity::low && res()->surface_cache.handle_memory_pressure(*m_current_command_buffer, severity))
		{
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[19]++; flush_command_queue(true);
		}

		// Then apply the change
		res()->surface_cache.sync_scaling_config(*m_current_command_buffer, active_res_scaling_config);
		RSX(m_ctx)->resolution_scaling_config = active_res_scaling_config;

		// Finally reclaim any unused resources
		if (const auto severity = vk::vmm_determine_memory_load_severity();
			severity > rsx::problem_severity::low && res()->surface_cache.handle_memory_pressure(*m_current_command_buffer, severity))
		{
			if (rsx::prof::enabled()) [[unlikely]] rsx::prof::g_flush_sites[20]++; flush_command_queue(true);
		}
	}
#ifdef __APPLE__
	// Write the driver pipeline cache back during play, at most once a minute
	m_device->save_pipeline_cache(std::chrono::seconds(60));
#endif
}

namespace vk
{
	// ARMSX3 remote play: a capture pass's target. Its framebuffers go with it when the resource
	// manager finally destroys it, after the frames that drew into it have completed, the way render
	// targets do theirs, instead of while a pending frame may still use them.
	struct remote_capture_target : public image
	{
		using image::image;

		~remote_capture_target() override
		{
			vk::remove_framebuffers_with_image(this);
		}
	};

	// ARMSX3 remote play: the stream's frame, drawn from the game's. Three modes: the Y plane at the
	// stream's size, the interleaved UV plane at half that, or the whole frame as RGBA for the
	// hardware path. Each samples the game's frame with linear filtering, which is also the
	// downscale. Fragment passes rather than compute: a compute dispatch every frame is the
	// graphics->compute switch that hung Adreno 830 (see compute_task::run). YUV is BT.601 limited
	// range, as libyuv's ABGRToI420 that this replaced.
	struct remote_play_capture_pass : public overlay_pass
	{
		enum mode : s32
		{
			luma = 0,
			chroma = 1,
			rgba = 2,
		};

		struct
		{
			f32 scale_x = 1.f;
			f32 scale_y = 1.f;
			s32 mode = luma;
			s32 srgb = 0;
			f32 area_x = 0.f;
			f32 area_y = 0.f;
			f32 area_w = 1.f;
			f32 area_h = 1.f;
		} params;

		static constexpr u32 push_constants_size = 32;

		remote_play_capture_pass()
		{
			vs_src =
			#include "../Program/GLSLSnippets/GenericVSPassthrough.glsl"
			;

			fs_src = R"(
#version 440

layout(set=0, binding=0) uniform sampler2D fs0;

layout(location=0) in vec2 tc0;
layout(location=0) out vec4 ocol;

layout(push_constant) uniform static_data
{
	vec2 scale;
	int mode;
	int srgb;
	vec4 area;
};

void main()
{
	// Where this pixel falls in the game's picture, which sits in the stream's frame the way it
	// sits on a screen: the bars around it are black.
	vec2 pos = (tc0 - area.xy) / area.zw;
	if (any(lessThan(pos, vec2(0.0))) || any(greaterThan(pos, vec2(1.0))))
	{
		ocol = mode == 0 ? vec4(16.0 / 255.0) : mode == 1 ? vec4(128.0 / 255.0, 128.0 / 255.0, 0.0, 1.0) : vec4(0.0, 0.0, 0.0, 1.0);
		return;
	}

	vec3 c = texture(fs0, pos * scale).rgb;

	if (srgb != 0)
	{
		// The view decoded sRGB when sampling; the stream is made from the encoded values.
		c = mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));
	}

	if (mode == 0)
	{
		ocol = vec4((16.0 + dot(c, vec3(65.481, 128.553, 24.966))) / 255.0);
	}
	else if (mode == 1)
	{
		ocol = vec4(
			(128.0 + dot(c, vec3(-37.797, -74.203, 112.0))) / 255.0,
			(128.0 + dot(c, vec3(112.0, -93.786, -18.214))) / 255.0,
			0.0, 1.0);
	}
	else
	{
		ocol = vec4(c, 1.0);
	}
}
)";

			renderpass_config.set_depth_mask(false);
			renderpass_config.set_color_mask(0, true, true, true, true);
			renderpass_config.set_attachment_count(1);

			m_num_usable_samplers = 1;
			m_num_uniform_buffers = 0;
		}

		std::vector<vk::glsl::program_input> get_fragment_inputs() override
		{
			auto result = overlay_pass::get_fragment_inputs();
			result.push_back(vk::glsl::program_input::make(::glsl::glsl_fragment_program, "push_constants",
				vk::glsl::input_type_push_constant, 0, 0, glsl::push_constant_ref{ .size = push_constants_size }));
			return result;
		}

		void update_uniforms(vk::command_buffer& cmd, vk::glsl::program* program) override
		{
			static_assert(sizeof(params) == push_constants_size);
			vkCmdPushConstants(cmd, program->layout(), VK_SHADER_STAGE_FRAGMENT_BIT, 0, push_constants_size, &params);
		}

		// Draws over the whole of target: the picture in area (x, y, width, height, as fractions of
		// target), black around it. scale picks the part of src the game displays.
		void run(vk::command_buffer& cmd, vk::image* target, vk::image_view* src, f32 scale_x, f32 scale_y, const std::array<f32, 4>& area, mode what, bool srgb)
		{
			params.scale_x = scale_x;
			params.scale_y = scale_y;
			params.mode = what;
			params.srgb = srgb ? 1 : 0;
			params.area_x = area[0];
			params.area_y = area[1];
			params.area_w = area[2];
			params.area_h = area[3];

			target->change_layout(cmd, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

			const VkRenderPass render_pass = vk::get_renderpass(*vk::get_current_renderer(), vk::get_renderpass_key(target->format()));
			overlay_pass::run(cmd, areau{ 0, 0, target->width(), target->height() }, target, src, render_pass);

			if (vk::is_renderpass_open(cmd))
			{
				vk::end_renderpass(cmd);
			}

			target->change_layout(cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
		}
	};
}

void VKGSRender::remote_capture_record(vk::viewable_image* src, u32 width, u32 height, u32 max_size)
{
	g_remote_play_frames++;

	// The stream wants 8-bit colour; anything else (an HDR or 16-bit display buffer) is skipped
	// rather than converted, so a format nobody has tested cannot break the presenter.
	const VkFormat format = src->format();
	if (format != VK_FORMAT_B8G8R8A8_UNORM && format != VK_FORMAT_R8G8B8A8_UNORM &&
		format != VK_FORMAT_B8G8R8A8_SRGB && format != VK_FORMAT_R8G8B8A8_SRGB)
	{
		return;
	}

	width = std::min(width, src->width());
	height = std::min(height, src->height());
	if (width < 4 || height < 2)
	{
		return;
	}

	// A slot the app's side has finished with. When the GPU or the app still holds all of them,
	// drop this frame rather than wait.
	auto& ring = m_remote_capture_ring;
	usz index = ring.slots.size();
	for (usz i = 0; i < ring.slots.size(); i++)
	{
		if (ring.slots[i].state.load(std::memory_order_acquire) == remote_capture::slot_free)
		{
			index = i;
			break;
		}
	}

	if (index == ring.slots.size())
	{
		g_remote_play_skipped++;
		return;
	}

	auto& slot = ring.slots[index];

	// Every frame is the stream's full size, whatever size the game's own frame is. Games switch
	// buffer sizes between menus, videos and play, and a stream that followed them changed
	// resolution there: the encoder here and the decoder on the viewer both restart, a hitch at
	// every such scene change. The game's picture goes in as the screen would show it, aspect and
	// all, black around it. NV12 wants the width a multiple of 4 (two chroma samples per word) and
	// the height even; the hardware path keeps the same size.
	const u32 dst_width = std::max(4u, (max_size >> 16) & ~3u);
	const u32 dst_height = std::max(2u, (max_size & 0xffff) & ~1u);

	std::array<f32, 4> area = { 0.f, 0.f, 1.f, 1.f };
	if (!g_cfg.video.stretch_to_display_area)
	{
		const areau region = g_fxo->get<rsx::avconf>().aspect_convert_region({ width, height }, { dst_width, dst_height });
		if (region.width() && region.height())
		{
			area = { static_cast<f32>(region.x1) / dst_width, static_cast<f32>(region.y1) / dst_height,
				static_cast<f32>(region.width()) / dst_width, static_cast<f32>(region.height()) / dst_height };
		}
	}

	const auto make_target = [&](std::unique_ptr<vk::image>& target, VkFormat target_format, u32 target_width, u32 target_height)
	{
		if (target && (target->width() != target_width || target->height() != target_height))
		{
			vk::get_resource_manager()->dispose(target);
		}

		if (!target)
		{
			target = std::make_unique<vk::remote_capture_target>(*m_device, m_device->get_memory_mapping().device_local, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
				VK_IMAGE_TYPE_2D, target_format, target_width, target_height, 1, 1, 1, VK_SAMPLE_COUNT_1_BIT,
				VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_TILING_OPTIMAL,
				VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
				0, VMM_ALLOCATION_POOL_SYSTEM);
		}
	};

	// The slot's storage. A free slot is nobody's, so it can be replaced here, and a frame of either
	// kind can go into any slot.
	auto& hardware = m_remote_capture_hardware[index];
	auto& buffer = m_remote_capture_buffers[index];
	bool use_hardware = g_remote_play_hardware && !m_remote_capture_hardware_failed && m_device->get_external_memory_ahb_support();

	if (use_hardware && (!hardware || hardware->width != dst_width || hardware->height != dst_height))
	{
		if (hardware)
		{
			vk::get_resource_manager()->dispose(hardware);
		}

		hardware = remote_capture_create_hardware(dst_width, dst_height);

		std::lock_guard lock(remote_capture::g_mutex);

		if (hardware)
		{
			slot.hardware_buffer = hardware->buffer;
			slot.generation = ++remote_capture::g_generation;
		}
		else
		{
			// Frames go through the CPU from here on, for as long as this renderer lives.
			m_remote_capture_hardware_failed = true;
			use_hardware = false;
			slot.hardware_buffer = nullptr;
			rsx_log.warning("Remote play: no shareable frame buffers on this device, sending frames through the CPU.");
		}
	}

	const usz y_size = usz{dst_width} * dst_height;
	const usz nv12_size = y_size + y_size / 2;

	if (!use_hardware && (!buffer || buffer->size() < nv12_size))
	{
		if (buffer)
		{
			buffer->unmap();
			vk::get_resource_manager()->dispose(buffer);
		}

		buffer = std::make_unique<vk::buffer>(*m_device, utils::align(nv12_size, 0x10000), m_device->get_memory_mapping().host_visible_coherent,
			VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VMM_ALLOCATION_POOL_UNDEFINED);
		// All of it: a later, larger frame can still fit.
		slot.data = static_cast<const u8*>(buffer->map(0, buffer->size()));
	}

	// One u32 per slot, cleared once and kept mapped, so checking a slot costs a memory read.
	if (!m_remote_capture_marker)
	{
		m_remote_capture_marker = std::make_unique<vk::buffer>(*m_device, 0x100, m_device->get_memory_mapping().host_visible_coherent,
			VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VMM_ALLOCATION_POOL_UNDEFINED);
		auto markers = static_cast<u32*>(m_remote_capture_marker->map(0, sizeof(u32) * ring.slots.size()));
		std::memset(markers, 0, sizeof(u32) * ring.slots.size());
		ring.markers = markers;
	}

	if (!m_remote_capture_published)
	{
		std::lock_guard lock(remote_capture::g_mutex);
		remote_capture::g_ring = &ring;
		m_remote_capture_published = true;
	}

	auto& cmd = *m_current_command_buffer;
	auto* const pass = vk::get_overlay_pass<vk::remote_play_capture_pass>();
	const bool srgb = format == VK_FORMAT_B8G8R8A8_SRGB || format == VK_FORMAT_R8G8B8A8_SRGB;
	const f32 scale_x = static_cast<f32>(width) / src->width();
	const f32 scale_y = static_cast<f32>(height) / src->height();

	src->push_layout(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
	vk::image_view* const view = src->get_view(rsx::default_remap_vector.with_encoding(vk::VK_REMAP_IDENTITY));

	if (use_hardware)
	{
		make_target(m_remote_capture_rgba, VK_FORMAT_R8G8B8A8_UNORM, dst_width, dst_height);
		pass->run(cmd, m_remote_capture_rgba.get(), view, scale_x, scale_y, area, vk::remote_play_capture_pass::rgba, srgb);
		src->pop_layout(cmd);

		const VkImageSubresourceRange range = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };

		// Whatever the encoder last read from it is discarded, so no ownership transfer back is needed.
		VkImageMemoryBarrier acquire = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER };
		acquire.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
		acquire.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
		acquire.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
		acquire.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
		acquire.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
		acquire.image = hardware->image;
		acquire.subresourceRange = range;
		vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 1, &acquire);

		VkImageCopy copy = {};
		copy.srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
		copy.dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 };
		copy.extent = { dst_width, dst_height, 1 };
		vkCmdCopyImage(cmd, m_remote_capture_rgba->value, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, hardware->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);

		// Hand it to the encoder's side (GL, on the same GPU): released to the foreign queue family.
		// The second scope is TRANSFER, not BOTTOM_OF_PIPE, so the marker write below waits for the
		// release and its layout change to finish, and a landed marker means GL may read.
		VkImageMemoryBarrier release = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER };
		release.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
		release.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
		release.newLayout = VK_IMAGE_LAYOUT_GENERAL;
		release.srcQueueFamilyIndex = m_device->get_graphics_queue_family();
		release.dstQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT;
		release.image = hardware->image;
		release.subresourceRange = range;
		vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 1, &release);
	}
	else
	{
		make_target(m_remote_capture_y, VK_FORMAT_R8_UNORM, dst_width, dst_height);
		make_target(m_remote_capture_uv, VK_FORMAT_R8G8_UNORM, dst_width / 2, dst_height / 2);
		pass->run(cmd, m_remote_capture_y.get(), view, scale_x, scale_y, area, vk::remote_play_capture_pass::luma, srgb);
		pass->run(cmd, m_remote_capture_uv.get(), view, scale_x, scale_y, area, vk::remote_play_capture_pass::chroma, srgb);
		src->pop_layout(cmd);

		VkBufferImageCopy region{};
		region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
		region.imageSubresource.layerCount = 1;
		region.imageExtent = { dst_width, dst_height, 1 };
		vk::copy_image_to_buffer(cmd, m_remote_capture_y.get(), buffer.get(), region);

		region.bufferOffset = y_size;
		region.imageExtent = { dst_width / 2, dst_height / 2, 1 };
		vk::copy_image_to_buffer(cmd, m_remote_capture_uv.get(), buffer.get(), region);

		// The planes go out to the host, and the marker write waits for them, so a marker that shows
		// this slot's number means its frame is in.
		vk::insert_buffer_memory_barrier(cmd, buffer->value, 0, nv12_size,
			VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_HOST_BIT,
			VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
	}

	if (!++m_remote_capture_seq)
	{
		// 0 is what a cleared marker reads.
		++m_remote_capture_seq;
	}

	vkCmdFillBuffer(cmd, m_remote_capture_marker->value, index * sizeof(u32), sizeof(u32), m_remote_capture_seq);
	vk::insert_buffer_memory_barrier(cmd, m_remote_capture_marker->value, index * sizeof(u32), sizeof(u32),
		VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);

	slot.seq = m_remote_capture_seq;
	slot.width = dst_width;
	slot.height = dst_height;
	slot.hardware = use_hardware;
	slot.recorded_ns = static_cast<u64>(std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count());
	slot.state.store(remote_capture::slot_recorded, std::memory_order_release);

	// Wakes the app's thread, which then waits the few ms until the GPU has the frame done.
	remote_capture::g_recorded++;
	remote_capture::g_recorded.notify_one();
}

// An AHardwareBuffer the GPU can copy a frame into and the encoder's GL can read, imported as a
// Vulkan image with its own dedicated memory. Null when any step fails.
std::unique_ptr<VKGSRender::remote_capture_hardware> VKGSRender::remote_capture_create_hardware(u32 width, u32 height)
{
#ifdef __ANDROID__
	auto hardware = std::make_unique<remote_capture_hardware>();
	hardware->device = *m_device;

	AHardwareBuffer_Desc desc = {};
	desc.width = width;
	desc.height = height;
	desc.layers = 1;
	desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
	// CPU_READ_RARELY although the CPU never reads it: it keeps gralloc from picking a compressed
	// GPU layout. The writer can be Turnip while the reader is the system GLES driver, and a plain
	// linear buffer is the one layout both are sure to agree on.
	desc.usage = AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;

	if (AHardwareBuffer_allocate(&desc, &hardware->buffer) != 0 || !hardware->buffer)
	{
		hardware->buffer = nullptr;
		return {};
	}

	VkAndroidHardwareBufferFormatPropertiesANDROID format_properties = { .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID };
	VkAndroidHardwareBufferPropertiesANDROID properties = { .sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID, .pNext = &format_properties };

	if (!vkGetAndroidHardwareBufferPropertiesANDROID || vkGetAndroidHardwareBufferPropertiesANDROID(hardware->device, hardware->buffer, &properties) != VK_SUCCESS ||
		!properties.memoryTypeBits || format_properties.format != VK_FORMAT_R8G8B8A8_UNORM)
	{
		return {};
	}

	VkExternalMemoryImageCreateInfo external = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO };
	external.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

	VkImageCreateInfo image_info = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .pNext = &external };
	image_info.imageType = VK_IMAGE_TYPE_2D;
	image_info.format = VK_FORMAT_R8G8B8A8_UNORM;
	image_info.extent = { width, height, 1 };
	image_info.mipLevels = 1;
	image_info.arrayLayers = 1;
	image_info.samples = VK_SAMPLE_COUNT_1_BIT;
	image_info.tiling = VK_IMAGE_TILING_OPTIMAL;
	image_info.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
	image_info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
	image_info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

	if (vkCreateImage(hardware->device, &image_info, nullptr, &hardware->image) != VK_SUCCESS)
	{
		hardware->image = VK_NULL_HANDLE;
		return {};
	}

	VkImportAndroidHardwareBufferInfoANDROID import = { .sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID };
	import.buffer = hardware->buffer;

	VkMemoryDedicatedAllocateInfo dedicated = { .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO, .pNext = &import };
	dedicated.image = hardware->image;

	VkMemoryAllocateInfo allocate = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &dedicated };
	allocate.allocationSize = properties.allocationSize;
	allocate.memoryTypeIndex = static_cast<u32>(std::countr_zero(properties.memoryTypeBits));

	if (vkAllocateMemory(hardware->device, &allocate, nullptr, &hardware->memory) != VK_SUCCESS)
	{
		hardware->memory = VK_NULL_HANDLE;
		return {};
	}

	if (vkBindImageMemory(hardware->device, hardware->image, hardware->memory, 0) != VK_SUCCESS)
	{
		return {};
	}

	hardware->width = width;
	hardware->height = height;
	return hardware;
#else
	(void)width;
	(void)height;
	return {};
#endif
}

// The buffer itself lives on while the encoder's GL still holds an image of it.
VKGSRender::remote_capture_hardware::~remote_capture_hardware()
{
	if (image)
	{
		vkDestroyImage(device, image, nullptr);
	}

	if (memory)
	{
		vkFreeMemory(device, memory, nullptr);
	}

#ifdef __ANDROID__
	if (buffer)
	{
		AHardwareBuffer_release(buffer);
	}
#endif
}

// RSX thread. Everything remote play allocated goes once it stops. device_idle: the GPU has nothing
// in flight (the renderer is going away). Otherwise a slot the GPU may still be filling is waited for
// over the next flips, and the rest goes through the resource manager. A frame the encoder still
// holds needs no waiting: its buffer outlives the Vulkan image for as long as GL has it.
void VKGSRender::remote_capture_release(bool device_idle)
{
	auto& ring = m_remote_capture_ring;

	if (!device_idle && ring.markers)
	{
		for (usz i = 0; i < ring.slots.size(); i++)
		{
			const auto& slot = ring.slots[i];

			if (slot.state.load(std::memory_order_acquire) == remote_capture::slot_recorded && ring.markers[i] != slot.seq)
			{
				return;
			}
		}
	}

	{
		// The app's side reads slots under this lock, so once the ring is withdrawn nothing reads it.
		std::lock_guard lock(remote_capture::g_mutex);

		if (remote_capture::g_ring == &ring)
		{
			remote_capture::g_ring = nullptr;
		}
	}

	m_remote_capture_published = false;

	// Destroyed now when the device is idle, otherwise once the frames that used them complete.
	const auto discard = [device_idle](auto& resource)
	{
		if (!resource)
		{
			return;
		}

		if (device_idle)
		{
			resource.reset();
		}
		else
		{
			vk::get_resource_manager()->dispose(resource);
		}
	};

	for (usz i = 0; i < ring.slots.size(); i++)
	{
		auto& slot = ring.slots[i];
		slot.state.store(remote_capture::slot_free, std::memory_order_relaxed);
		slot.data = nullptr;
		slot.hardware_buffer = nullptr;
		slot.hardware = false;

		if (auto& buffer = m_remote_capture_buffers[i])
		{
			buffer->unmap();
		}

		discard(m_remote_capture_buffers[i]);
		discard(m_remote_capture_hardware[i]);
	}

	if (m_remote_capture_marker)
	{
		m_remote_capture_marker->unmap();
		ring.markers = nullptr;
	}

	discard(m_remote_capture_marker);
	discard(m_remote_capture_y);
	discard(m_remote_capture_uv);
	discard(m_remote_capture_rgba);
}

#ifdef __APPLE__
// A free slot whose buffer holds size bytes, or null when every slot still waits for the GPU or the recorder.
VKGSRender::recording_readback_slot* VKGSRender::recording_readback_acquire(usz size)
{
	recording_readback_slot* slot = nullptr;
	for (auto& candidate : m_recording_readback)
	{
		if (!candidate.seq)
		{
			slot = &candidate;
			break;
		}
	}

	if (!slot)
	{
		return nullptr;
	}

	if (!slot->buffer || slot->buffer->size() < size)
	{
		if (slot->buffer)
		{
			slot->buffer->unmap();
			vk::get_resource_manager()->dispose(slot->buffer);
		}

		slot->buffer = std::make_unique<vk::buffer>(*m_device, utils::align(size, 0x100000), m_device->get_memory_mapping().host_visible_coherent,
			VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VMM_ALLOCATION_POOL_UNDEFINED);
		slot->data = static_cast<const u8*>(slot->buffer->map(0, slot->buffer->size()));
	}

	if (!m_recording_readback_marker)
	{
		m_recording_readback_marker = std::make_unique<vk::buffer>(*m_device, 0x100, m_device->get_memory_mapping().host_visible_coherent,
			VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, VK_BUFFER_USAGE_TRANSFER_DST_BIT, 0, VMM_ALLOCATION_POOL_UNDEFINED);
		auto markers = static_cast<u32*>(m_recording_readback_marker->map(0, sizeof(u32) * m_recording_readback.size()));
		std::memset(markers, 0, sizeof(u32) * m_recording_readback.size());
		m_recording_readback_markers = markers;
	}

	return slot;
}

// Called once the frame's copy into the slot is recorded: the marker write after it tells the drain the frame is in.
void VKGSRender::recording_readback_queue(recording_readback_slot& slot, u32 width, u32 height, bool bgra)
{
	auto& cmd = *m_current_command_buffer;
	const usz index = &slot - m_recording_readback.data();
	const usz size = usz{width} * height * 4;

	vk::insert_buffer_memory_barrier(cmd, slot.buffer->value, 0, size,
		VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_HOST_BIT,
		VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);

	if (!++m_recording_readback_seq)
	{
		// 0 marks a free slot.
		++m_recording_readback_seq;
	}

	vkCmdFillBuffer(cmd, m_recording_readback_marker->value, index * sizeof(u32), sizeof(u32), m_recording_readback_seq);
	vk::insert_buffer_memory_barrier(cmd, m_recording_readback_marker->value, index * sizeof(u32), sizeof(u32),
		VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);

	slot.seq = m_recording_readback_seq;
	slot.width = width;
	slot.height = height;
	slot.bgra = bgra;
	slot.captured_us = get_system_time();
}

// RSX thread, every flip. Hands the recorder each finished frame, oldest first, timed from its capture, and frees the
// slots once recording has stopped.
void VKGSRender::recording_readback_drain()
{
	if (!m_recording_readback_markers)
	{
		return;
	}

	while (true)
	{
		recording_readback_slot* oldest = nullptr;
		for (auto& slot : m_recording_readback)
		{
			if (slot.seq && (!oldest || static_cast<s32>(slot.seq - oldest->seq) < 0))
			{
				oldest = &slot;
			}
		}

		if (!oldest)
		{
			break;
		}

		const usz index = oldest - m_recording_readback.data();
		if (atomic_storage<u32>::load(m_recording_readback_markers[index]) != oldest->seq)
		{
			// The queue completes in order, so nothing newer is in either.
			return;
		}

		std::atomic_thread_fence(std::memory_order_acquire);

		const usz size = usz{oldest->width} * oldest->height * 4;
		std::vector<u8> frame(oldest->data, oldest->data + size);
		oldest->seq = 0;
		g_fxo->get<utils::video_provider>().present_frame(std::move(frame), oldest->width * 4, oldest->width, oldest->height, oldest->bgra, oldest->captured_us);
	}

	if (g_recording_mode == recording_mode::stopped)
	{
		recording_readback_release(false);
	}
}

// device_idle: nothing is in flight, so the buffers go now rather than through the resource manager.
void VKGSRender::recording_readback_release(bool device_idle)
{
	const auto discard = [device_idle](std::unique_ptr<vk::buffer>& buffer)
	{
		if (!buffer)
		{
			return;
		}

		buffer->unmap();

		if (device_idle)
		{
			buffer.reset();
		}
		else
		{
			vk::get_resource_manager()->dispose(buffer);
		}
	};

	for (auto& slot : m_recording_readback)
	{
		discard(slot.buffer);
		slot = {};
	}

	discard(m_recording_readback_marker);
	m_recording_readback_markers = nullptr;
}
#endif
