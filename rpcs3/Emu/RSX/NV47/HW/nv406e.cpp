#include "stdafx.h"
#include "nv406e.h"
#include "nv47_sync.hpp"

#include "Emu/RSX/RSXThread.h"
#include "Emu/RSX/RSXParkedJump.h"
#include "Emu/RSX/RSXRr7Probe.h"
#include "Emu/RSX/rsx_profiler.h"
#include "util/sysinfo.hpp"

#include "Emu/system_config.h"
#include <chrono>
#include <thread>

#include "context_accessors.define.h"

namespace rsx
{
	namespace nv406e
	{
		// Address of a semaphore an acquire has given up on, and how many acquires have done so.
		// Read by semaphore_release below to answer the one question a timeout cannot answer on its
		// own: whether the awaited value is written by the guest, or by a FIFO command sitting AFTER
		// the acquire that is blocking -- in which case the wait is unsatisfiable by construction and
		// no timeout length would ever have helped.
		static atomic_t<u32> g_stuck_sema_addr{0};
		static atomic_t<u32> g_stuck_sema_count{0};
#if defined(__APPLE__) || defined(__ANDROID__)
		static atomic_t<u32> g_stuck_sema_logged{0};
#endif

		void set_reference(context* ctx, u32 /*reg*/, u32 arg)
		{
			RSX(ctx)->sync();

			// Write ref+get (get will be written again with the same value at command end)
			auto& dma = *vm::_ptr<RsxDmaControl>(RSX(ctx)->dma_address);
			//dma.get.store(RSX(ctx)->fifo_ctrl->get_pos() + 4);
			dma.ref.store(arg);
			rsx::rr7_probe::record(rsx::rr7_probe::kind::set_ref, arg);
		}

		void semaphore_acquire(context* ctx, u32 /*reg*/, u32 arg)
		{
			RSX(ctx)->sync_point_request.release(true);
			const u32 addr = get_address(ctx, REGS(ctx)->semaphore_offset_406e(), REGS(ctx)->semaphore_context_dma_406e());

			// Syncronization point, may be associated with memory changes without actually changing addresses
			ctx->graphics_state |= rsx::pipeline_state::fragment_program_needs_rehash;

			// Ensure atomic seq-cst memory ordering for FIFO GET update
			atomic_fence_seq_cst();

			const auto& sema = vm::_ref<RsxSemaphore>(addr);
			const auto& atomic_sema = vm::_ref<atomic_t<RsxSemaphore>>(addr);

			RSX(ctx)->last_sema_cmd = RSX(ctx)->fifo_ctrl->get_pos() - 4;
			RSX(ctx)->last_sema_addr = addr;

			if (sema == arg)
			{
				rsx::rr7_probe::record(rsx::rr7_probe::kind::acquire_pass, addr, arg);

				// Flip semaphore doesnt need wake-up delay
				if (addr != ctx->fw.label_addr + 0x10)
				{
					//RSX(ctx)->flush_fifo();
					RSX(ctx)->fifo_wake_delay(2);
				}

				return;
			}
			else
			{
				//RSX(ctx)->flush_fifo();
			}

			u64 start = get_system_time();
			u64 last_check_val = start;
			bool warned_slow = false;
			rsx::rr7_probe::record(rsx::rr7_probe::kind::acquire_wait, addr, arg);

			// Kept for the timeout log: lets a report distinguish a semaphore that
			// changed after we started waiting from one that never moved at all.
			const u32 first_observed = static_cast<u32>(sema);

			// The exclusive-load wait below faults on an unaligned address; the
			// release side ignores unaligned semaphores, so mirror that here and
			// fall back to a plain paced wait instead of the armed one.
			const bool aligned = (addr % 4) == 0;

			if (!aligned)
			{
				rsx_log.warning("NV406E semaphore acquire is using an unaligned semaphore; using unmonitored waits. (address=0x%x)", addr);
			}

			// The command after this acquire, where PUT points until the guest moves it. The
			// hardware's command fetcher runs ahead of the puller waiting here: it takes a JUMP there
			// as soon as PUT moves past, and the guest may write over the JUMP from then on. So this
			// wait notes a JUMP there while PUT points at it, and takes it once PUT moves past
			// (RSXParkedJump.h). Only when the acquire ends its packet, so that a command is next.
			const u32 next_cmd = RSX(ctx)->fifo_ctrl->get_pos() + 4;
			bool fetcher_pending = !RSX(ctx)->fifo_ctrl->get_remaining_args_count();
			be_t<u32> put_seen{};
			u32 early_jump = 0;

#if defined(ARCH_ARM64)
			u64 spin_budget = 0;
			// Whether wait_for_event() below has a bounded wake on this kernel.
			// Without it the tiered wait degrades to a timed sleep rather than
			// re-exposing the unpaced spin (or an unbounded park).
			const bool has_event_stream = utils::has_wfe_event_stream();
#endif

			while (true)
			{
				const RsxSemaphore observed = atomic_sema.observe();

				if (observed == arg)
				{
					break;
				}

				if (RSX(ctx)->test_stopped())
				{
					// The acquire runs again when a savestate is loaded. If it took its JUMP, the FIFO
					// goes back on it, unless the guest has written over it since: then it ends here.
					if (early_jump && !rsx::parked_jump::undo_early(RSX(ctx), next_cmd - 4, arg, early_jump))
					{
						break;
					}

					RSX(ctx)->state += cpu_flag::again;
					return;
				}

				if (ctx->fw.free_requested)
				{
					// lv2 waits for the context to be freed, which only happens once this method returns
					break;
				}

				if (fetcher_pending)
				{
					put_seen = RSX(ctx)->ctrl->put.load();

					if ((static_cast<u32>(put_seen) & ~3u) == next_cmd)
					{
						// Noted on every pass while PUT points at it, never after PUT moves: by then the
						// guest may have written over it
						if (const u32 at = RSX(ctx)->fifo_ctrl->translate_address(next_cmd); at != umax)
						{
							const u32 word = vm::read32(at);
							rsx::parked_jump::note(next_cmd, word, rsx::parked_jump::source::semaphore);
							rsx::rr7_probe::on_parked(next_cmd, word);
						}
					}
					else if (rsx::parked_jump::take_early(RSX(ctx), next_cmd, early_jump) != rsx::parked_jump::early::later)
					{
						fetcher_pending = false;
					}
				}

				if (const auto tdr = static_cast<u64>(g_cfg.video.driver_recovery_timeout))
				{
					const u64 current = get_system_time();

					if (current - last_check_val > 20'000)
					{
						// Suspicious amnount of time has passed
						// External pause such as debuggers' pause or operating system sleep may have taken place
						// Ignore it
						start += current - last_check_val;
					}

					last_check_val = current;

					// Giving up here is not a recovery, it is a desync.
					//
					// This label is a producer/consumer handshake with the guest: the producer writes
					// CC0=N when frame N is ready, the RSX acquires it, and a later FIFO command releases
					// the producer to prepare N+1. Proceeding as though satisfied writes that release,
					// moves on to await N+1, and the producer then delivers N to nobody -- from then on
					// the RSX is permanently one increment ahead, every acquire is a genuine deadlock,
					// and this timeout becomes the frame clock.
					//
					// This budget was once tdr * 10, on the theory that the first slip is a guest hitch
					// longer than the driver timeout and the writer merely needs longer. Measured on
					// device, that premise is false: in Soul Calibur V the observed value does not move
					// ONCE during the wait (first_observed == last_observed across the whole budget) and
					// only advances after the RSX gives up -- the producer is waiting on us. Extending the
					// wait cannot satisfy a value nobody is going to write while we hold here; it just
					// multiplies the stall, and took that title's frames from ~1s to ~5s.
					//
					// So the budget is the driver timeout again, as upstream has it. The warning below is
					// kept, and first/last observed with it, because that pair is what distinguishes a
					// slow writer from a deadlocked one -- and it is what falsified the extension.
					const u64 budget = tdr;

					if ((current - start) > tdr / 2 && !warned_slow)
					{
						warned_slow = true;
						rsx_log.warning("nv406e::semaphore_acquire is past the driver timeout, still waiting. semaphore_address=0x%X, awaited=0x%X, observed=0x%X", addr, arg, static_cast<u32>(observed));
					}

					if ((current - start) > budget)
					{
						// If longer than driver timeout force exit. first/last observed
						// let a report distinguish a value that changed during the wait
						// (first != last, or last != first-known-stuck) from one that
						// never moved; a transient hit of the awaited value between
						// observations remains invisible by nature.
						g_stuck_sema_addr = addr;
						g_stuck_sema_count++;

						// How long we actually waited, and the FIFO state at the moment we gave up.
						//
						// first/last observed distinguish a value that moved during the wait from one
						// that never moved. get vs internal says whether the RSX is parked holding
						// progress it never announced -- if they differ, a guest agent gating on "GET
						// has passed X" is waiting on something we consumed and did not publish. Both
						// pairs were what finally separated a slow producer from a deadlocked one.
						const auto* fc = RSX(ctx)->fifo_ctrl.get();

						rsx_log.error("nv406e::semaphore_acquire has timed out. semaphore_address=0x%X, awaited=0x%X, first_observed=0x%X, last_observed=0x%X, waited=%uus, %s",
							addr, arg, first_observed, static_cast<u32>(observed), static_cast<u32>(current - start),
							fc ? fc->debug_snapshot() : std::string("fifo: <none>"));
						break;
					}
				}

				if (RSX(ctx)->external_interrupt_lock ||
					(RSX(ctx)->state & (cpu_flag::dbg_global_pause + cpu_flag::exit)) == cpu_flag::dbg_global_pause)
				{
					RSX(ctx)->cpu_wait({});
					continue;
				}

				RSX(ctx)->renderer()->on_semaphore_acquire_wait();

				RSX_PROF_SCOPE(idle_sema);

#ifdef __APPLE__
				// A WFE park counts as running, so sleep and let the loop top re-read the semaphore
				std::this_thread::sleep_for(std::chrono::microseconds(50));
				continue;
#endif
#ifdef __ANDROID__
				// Same on Android once the wait has lasted 1 ms: in Arkham City rsx::thread spent 63% of its
				// samples parked here on WFE, which Android counts as a busy core. Shorter waits keep the
				// armed park below and its instant wake.
				if (get_system_time() - start >= 1000)
				{
					std::this_thread::sleep_for(std::chrono::microseconds(50));
					continue;
				}
#endif
#if defined(ARCH_ARM64)
				// The armed one-shot wait below does not park on every core: on Oryon
				// (Snapdragon 8 Elite class) WFE returns immediately while the exclusive
				// monitor is armed, so this loop ran at tens of millions of iterations per
				// second instead of waiting. Give the armed form a short window first - on
				// cores where it parks it keeps its instant wake-on-write, and where it
				// does not it acts as a brief spin that still catches short waits - then
				// interleave a paced wait: the event-stream park when the kernel provides
				// the stream, a timed sleep when it does not. The armed one-shot still
				// runs each iteration afterwards, so on cores where it parks, a store
				// wakes the second half of every post-budget iteration promptly; during
				// the paced half a store is only seen at the next tick, so post-budget
				// wake latency on such cores is bounded by (not free of) the pacing
				// period.
				if (++spin_budget > 500)
				{
					if (has_event_stream)
					{
						utils::wait_for_event();
					}
					else
					{
						// No event stream: neither WFE form has a wake this code can
						// bound, so pace with the scheduler instead of spinning or
						// parking blind. Also keeps the timeout and service polls
						// above running at a bounded cadence.
						std::this_thread::sleep_for(std::chrono::microseconds(100));
					}
				}

				if (!aligned)
				{
					// Exclusive loads fault on unaligned addresses; rely on the
					// pacing above plus the plain re-read at the loop top.
					utils::pause();
					continue;
				}
#endif
				// On x86 with waitpkg/mwaitx this waits on the address, bounded by
				// the timeout; without those extensions it degrades to a yield. On
				// ARM the timeout is ignored: the wait ends on a write to the armed
				// cache line or an event-stream tick on cores where the armed WFE
				// parks, and returns immediately on cores where it does not
				// (measured on Oryon), where the paced wait above sets the loop's
				// cadence instead.
				if (fetcher_pending)
				{
					// Until PUT moves past the command after this acquire, PUT's line: the move is
					// seen at once, and the JUMP taken before the guest can reuse its buffer. A
					// write to the semaphore meanwhile waits for the next wake, which costs nothing,
					// as nothing after the acquire can run before PUT moves on.
					utils::spin_on_cacheline_once(RSX(ctx)->ctrl->put, put_seen, 100);
				}
				else
				{
					utils::spin_on_cacheline_once(atomic_sema, observed, 100);
				}
			}

			rsx::rr7_probe::record(rsx::rr7_probe::kind::acquire_done, addr, static_cast<u32>(get_system_time() - start));

			if (early_jump)
			{
				// The run loop carries on at the JUMP's target
				rsx::parked_jump::finish_early(RSX(ctx), early_jump);
			}

			RSX(ctx)->fifo_wake_delay();
			RSX(ctx)->performance_counters.idle_time += (get_system_time() - start);
		}

		void semaphore_release(context* ctx, u32 reg, u32 arg)
		{
			const u32 offset = REGS(ctx)->semaphore_offset_406e();

			if (offset % 4)
			{
				rsx_log.warning("NV406E semaphore release is using unaligned semaphore, ignoring. (offset=0x%x)", offset);
				return;
			}

			const u32 ctxt = REGS(ctx)->semaphore_context_dma_406e();

			// By avoiding doing this on flip's semaphore release
			// We allow last gcm's registers reset to occur in case of a crash
			if (const bool is_flip_sema = (offset == 0x10 && ctxt == CELL_GCM_CONTEXT_DMA_SEMAPHORE_R);
				!is_flip_sema)
			{
				RSX(ctx)->sync_point_request.release(true);
			}

			const u32 addr = get_address(ctx, offset, ctxt);

			// TODO: Check if possible to write on reservations
			if (ctx->fw.label_addr >> 28 != addr >> 28)
			{
				rsx_log.error("NV406E semaphore unexpected address. Please report to the developers. (offset=0x%x, addr=0x%x)", offset, addr);
				RSX(ctx)->recover_fifo();
				return;
			}

			if (addr == RSX(ctx)->device_addr + 0x30 && !arg)
			{
				// HW flip synchronization related, 1 is not written without display queue command (TODO: make it behave as real hw)
				arg = 1;
			}

			if (const u32 stuck = g_stuck_sema_addr; stuck && addr == stuck)
#if defined(__APPLE__) || defined(__ANDROID__)
			// Once per timeout: the guest writes this label every frame, about 10 lines a second.
			if (const u32 n = g_stuck_sema_count; g_stuck_sema_logged.exchange(n) != n)
#endif
			{
				// The RSX is writing, from its own FIFO, the very label an acquire gave up waiting for.
				// That makes the handshake self-referential: the command that would satisfy the wait
				// cannot run until the wait ends, so the acquire is unsatisfiable rather than slow, and
				// the timeout is the only thing advancing the frame.
				rsx_log.success("nv406e::semaphore_release writes the label an acquire timed out on. semaphore_address=0x%X, value=0x%X, timeouts_so_far=%u", addr, arg, +g_stuck_sema_count);
			}

			rsx::rr7_probe::record(rsx::rr7_probe::kind::release_406e, addr, arg);
			util::write_gcm_label<false, true>(ctx, reg, addr, arg);
		}
	}
}
