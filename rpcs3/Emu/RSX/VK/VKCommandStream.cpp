#include "stdafx.h"
#include "VKCommandStream.h"
#include "VKResourceManager.h"
#include "vkutils/descriptors.h"
#include "vkutils/sync.h"

#include "Emu/IdManager.h"
#include "Emu/RSX/RSXOffload.h"
#include "Emu/RSX/RSXThread.h"
#ifdef __APPLE__
#include "Emu/System.h"
#endif
#include "Emu/system_config.h"

namespace vk
{
	// global submit guard to prevent race condition on queue submit
	shared_mutex g_submit_mutex;

	void acquire_global_submit_lock()
	{
		g_submit_mutex.lock();
	}

	void release_global_submit_lock()
	{
		g_submit_mutex.unlock();
	}

#ifdef __APPLE__
	bool (*g_gpu_work_refused)() = nullptr;

	// Every submit and present waits here, since paused-loop flushes and mid-frame submits never reach the frame's flip
	void wait_while_gpu_work_refused()
	{
		if (!g_gpu_work_refused || !g_gpu_work_refused())
		{
			return;
		}

		const u64 start = get_system_time();
		rsx_log.notice("GPU work held: the scene is inactive, and Metal refuses work from the background.");

		while (g_gpu_work_refused() && !Emu.IsStopped())
		{
			std::this_thread::sleep_for(std::chrono::milliseconds(10));
		}

		rsx_log.notice("GPU work released after %u ms.", (get_system_time() - start) / 1000);
	}

#endif
	FORCE_INLINE
	static void queue_submit_impl(const queue_submit_t& submit_info)
	{
		ensure(submit_info.pfence);
#ifdef __APPLE__
		wait_while_gpu_work_refused();
#endif
		acquire_global_submit_lock();
		VkSubmitInfo info
		{
			.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
			.pNext = nullptr,
			.waitSemaphoreCount = submit_info.wait_semaphores_count,
			.pWaitSemaphores = submit_info.wait_semaphores.data(),
			.pWaitDstStageMask = submit_info.wait_stages.data(),
			.commandBufferCount = 1,
			.pCommandBuffers = &submit_info.commands,
			.signalSemaphoreCount = submit_info.signal_semaphores_count,
			.pSignalSemaphores = submit_info.signal_semaphores.data()
		};

#if defined(__APPLE__) && !TARGET_OS_IPHONE
		const VkResult submit_result = _vkQueueSubmit(submit_info.queue, 1, &info, submit_info.pfence->handle);
#else
		const VkResult submit_result = vkQueueSubmit(submit_info.queue, 1, &info, submit_info.pfence->handle);
#endif
		release_global_submit_lock();

		// Observed, not acted on.
		//
		// This result was discarded outright, so a device that died during submission was invisible
		// here and surfaced later at whichever call happened to touch the device next -- four losses
		// on one device landed at four unrelated sites, none of which had anything to do with the
		// submit that actually failed.
		//
		// Deliberately does NOT change control flow: signal_flushed() below stays unconditional,
		// because a waiter that is never released is a silent hang, which is strictly worse than a
		// waiter released on a fence that will never signal. The point is to find out whether the
		// loss is observable HERE first, which every detection design assumes and nothing has
		// confirmed.
		if (submit_result != VK_SUCCESS) [[unlikely]]
		{
			rsx_log.error("vkQueueSubmit returned %s. This is the first site to observe it.",
				submit_result == VK_ERROR_DEVICE_LOST ? "VK_ERROR_DEVICE_LOST" : "an error");
#ifdef __APPLE__
			// Latch a lost device so a swapchain rebuild does not run on it
			if (submit_result == VK_ERROR_DEVICE_LOST)
			{
				rsx::request_device_lost_shutdown("submitting a command buffer");
			}
#endif
		}

		// Signal fence
		submit_info.pfence->signal_flushed();
	}

	void queue_submit(const queue_submit_t& submit_info, VkBool32 flush)
	{
		rsx::get_current_renderer()->get_stats().submit_count++;

		// Access to this method must be externally synchronized.
		// Offloader is guaranteed to never call this for async flushes.
		vk::descriptors::flush();

		// Defer only if there is something to defer to.
		//
		// backend_ctrl pushes onto the offloader's work queue and returns. If that thread is not
		// running, the packet is never processed, the fence is never signalled as flushed, and
		// anything waiting on it waits forever -- fence::wait_flush spins on exactly that, and it
		// is reached from command_buffer::begin(), so the RSX thread is lost with it. The emulator
		// then cannot be shut down either, because Emu.Kill() has to join that thread.
		//
		// Reported as RetroArch shaders locking the emulator with the game unable to restart:
		// Multithreaded RSX was on, no "RSX Offloader" thread existed, and the RSX thread sat at
		// 100% in wait_for_fence. Submitting inline is what the non-MTRSX path does anyway, so the
		// fallback is a slower frame rather than a different one.
		if (!flush && g_fxo->get<rsx::dma_manager>().can_offload())
		{
			auto packet = new queue_submit_t(submit_info);
			g_fxo->get<rsx::dma_manager>().backend_ctrl(rctrl_queue_submit, packet);
		}
		else
		{
			queue_submit_impl(submit_info);
		}
	}

	void queue_submit(const queue_submit_t* packet)
	{
		// Flush-only version used by asynchronous submit processing (MTRSX)
		queue_submit_impl(*packet);
	}

	void driver_manager_t::operator()()
	{
		while (thread_ctrl::state() != thread_state::aborting)
		{
			const auto wake_token = m_wake_event.observe();
			const auto last_eid = m_last_completed_eid.load();

			if (auto eid = m_eid_ctr.load(); eid != last_eid)
			{
				vk::get_resource_manager()->eid_completed(eid);

				m_last_completed_eid.store(eid);
				m_completed_signal++;
				m_completed_signal.notify_all();
			}

			thread_ctrl::wait_on(m_wake_event, wake_token);
		}
	}

	void driver_manager_t::notify_completed(u64 eid)
	{
		if (!m_enabled)
		{
			// Do not wake
			return;
		}

		m_eid_ctr.atomic_op([eid](u64& value)
		{
			value = std::max(value, eid);
		});

		m_wake_event++;
		m_wake_event.notify_one();
	}

	void driver_manager_t::drain()
	{
		const u64 target_eid = m_eid_ctr.load(); //<- Last request at time of calling

		// Now, we spam queue wake until our EID is reached
		while (true)
		{
			const u32 completion_token = m_completed_signal.observe();
			if (m_last_completed_eid.load() >= target_eid)
			{
				// Abort, watermark reached.
				break;
			}

			if (thread_ctrl::state() == thread_state::aborting)
			{
				// Abort, emulation state changed.
				break;
			}

			// Wake the worker thread.
			m_wake_event++;
			m_wake_event.notify_one();

			// Wait for worker thread.
			thread_ctrl::wait_on(m_completed_signal, completion_token);
		}
	}

	void driver_manager_t::set_enabled(bool state)
	{
		m_enabled.store(state);
	}
}
