#include "stdafx.h"

#include "Emu/System.h"
#include "RSXFIFO.h"
#include "RSXThread.h"
#include "RSXParkedJump.h"
#include "RSXRr7Probe.h"
#include <cstdlib>
#include "Capture/rsx_capture.h"
#include "Core/RSXReservationLock.hpp"
#include "Emu/Memory/vm_reservation.h"
#include "Emu/Cell/lv2/sys_rsx.h"
#include "util/sysinfo.hpp"
#include "NV47/HW/context.h"
#include "rsx_profiler.h"
#include "RSXReplay.h"

#include "util/asm.hpp"

#include <thread>
#ifdef __APPLE__
#include <TargetConditionals.h>
#endif

using spu_rdata_t = std::byte[128];

extern void mov_rdata(spu_rdata_t& _dst, const spu_rdata_t& _src);
extern bool cmp_rdata(const spu_rdata_t& _lhs, const spu_rdata_t& _rhs);

namespace rsx::parked_jump
{
	// See RSXParkedJump.h. The RSX thread is the only reader and writer.
	static u32 s_pos = umax;
	static u32 s_word = 0;
	static source s_from = source::empty_fifo;

	void note(u32 pos, u32 word, source from)
	{
		if ((word & RSX_METHOD_OLD_JUMP_CMD_MASK) != RSX_METHOD_OLD_JUMP_CMD &&
			(word & RSX_METHOD_NEW_JUMP_CMD_MASK) != RSX_METHOD_NEW_JUMP_CMD)
		{
			s_pos = umax;
			return;
		}

		s_pos = pos;
		s_word = word;
		s_from = from;
	}

	void clear()
	{
		s_pos = umax;
	}

	std::pair<u32, source> take(u32 pos)
	{
		if (pos != s_pos)
		{
			return {0, source::empty_fifo};
		}

		s_pos = umax;
		return {s_word, s_from};
	}

	// The target of a JUMP, or umax for any other word
	static u32 jump_target(u32 word)
	{
		if ((word & RSX_METHOD_OLD_JUMP_CMD_MASK) == RSX_METHOD_OLD_JUMP_CMD)
		{
			return word & RSX_METHOD_OLD_JUMP_OFFSET_MASK;
		}

		if ((word & RSX_METHOD_NEW_JUMP_CMD_MASK) == RSX_METHOD_NEW_JUMP_CMD)
		{
			return word & RSX_METHOD_NEW_JUMP_OFFSET_MASK;
		}

		return umax;
	}

	// Ridge Racer 7's serials
	static bool is_ridge_racer_7()
	{
		const std::string& id = Emu.GetTitleID();
		return id == "BCES00009" || id == "BLJS10001" || id == "BLUS30001" || id == "NPUB30457";
	}

	// How far from the start of a frame PUT can be for the JUMP to that frame to be what PUT moved past.
	// Ridge Racer 7's frames run to 800KB, and its two buffers are 4MB apart.
	static constexpr u32 frame_span = 0x100000;

	// PUT has moved past pos, where the RSX waited with PUT pointing at the JUMP noted there, and the
	// RSX reads now there. The hardware's command fetcher took what stood there when PUT moved: the
	// noted JUMP, returned, or now, for which 0 is returned.
	static u32 stood(u32 pos, u32 put, u32 now)
	{
		if (pos != s_pos)
		{
			return 0;
		}

		const u32 noted = s_word;

		if (now == noted)
		{
			return noted;
		}

		// Taking the noted JUMP over what the guest wrote there is for Ridge Racer 7 alone, the one game
		// shown to need it. Elsewhere the guest's rewrite runs, as it does upstream. Dead Nation
		// (NPUA80358) froze for good at a change of scene the moment the old JUMP was taken over its
		// rewrite (to 0x68828 from 0x4b73b4, 4.4MB apart), the RSX idle at PUT from then on. Asked each
		// time: a static would keep the first game's answer.
		if (!is_ridge_racer_7())
		{
			return 0;
		}

		// Not a command: the guest wrote data over the JUMP
		if ((now & RSX_METHOD_NON_METHOD_CMD_MASK) && jump_target(now) == umax &&
			(now & RSX_METHOD_CALL_CMD_MASK) != RSX_METHOD_CALL_CMD &&
			(now & RSX_METHOD_RETURN_MASK) != RSX_METHOD_RETURN_CMD)
		{
			return noted;
		}

		// A JUMP to the frame PUT is in: the guest wrote it there before it moved PUT
		if (const u32 to = jump_target(now); to != umax && put - to < frame_span)
		{
			return 0;
		}

		// PUT in the frame the noted JUMP leads to, and not just past pos, where the commands there now
		// would have led: the guest moved PUT past the JUMP, then wrote over it. Ridge Racer 7 writes
		// the frame after next over the buffer the RSX is leaving as soon as PUT is in the other one.
		//
		// Only for a JUMP to another buffer, a frame or more away from pos (Ridge Racer 7's are 4MB
		// apart). In a single ring the word at PUT while the RSX waited is whatever an earlier lap
		// left there, and the guest writes its next commands over it before it moves PUT past the
		// wrap. Super Robot Wars OG: The Moon Dwellers runs one 128KB ring with its start at 0x1000
		// and a subroutine at 0: a stale "JUMP to 0" taken there ran into the subroutine's RET
		// ("RET found without corresponding CALL"), and sometimes from there into data, ending in
		// "Dead FIFO commands queue state" and a frozen picture.
		const u32 target = jump_target(noted);
		const u32 apart = pos > target ? pos - target : target - pos;

		if (apart >= frame_span && put - target < frame_span && put - pos >= frame_span)
		{
			return noted;
		}

		// The guest's own rewrite, before it moved PUT
		return 0;
	}

	// Expected at changes of scene in Ridge Racer 7, so powers of two
	static void report_rewrite(u32 pos, u32 now, u32 put, u32 jump, bool waiting)
	{
		static u32 s_rewrites = 0;

		if (const u32 n = ++s_rewrites; (n & (n - 1)) == 0)
		{
			rsx_log.warning("FIFO: the guest wrote over the JUMP at 0x%x after moving PUT past it (to 0x%x), before the RSX saw PUT move. 0x%08x is there now. Took the JUMP that stood there (0x%08x, to 0x%x), as the hardware had, %s. (%u times)",
				pos, put, now, jump, jump_target(jump), waiting ? "while the semaphore acquire before it waited" : "after the wait", n);
		}
	}

	early take_early(rsx::thread* rsx, u32 next_cmd, u32& jump)
	{
		// Ridge Racer 7 alone, like the rewrite rule in stood(): it is the one game shown to need the
		// fetcher's run-ahead. Elsewhere the acquire waits and the run loop takes the JUMP after it,
		// as upstream does. Pro Evolution Soccer 2013 (BLUS31029) took it 6 to 9 times a session and
		// lost the GPU minutes later on two Turnip builds (Adreno 650, 12-12). Asked each time: a
		// static would keep the first game's answer.
		if (!is_ridge_racer_7())
		{
			return early::none;
		}

		auto& fifo = *rsx->fifo_ctrl;
		const u32 put = rsx->ctrl->put & ~3u;

		// Not before PUT is past it: until then the guest may still rewrite it
		if (put == next_cmd)
		{
			return early::later;
		}

		u32 word = 0;

		// What memory holds there, when the noted JUMP stands in for it
		u32 rewritten = 0;
		bool was_rewritten = false;

		// The copy fetched with the acquire, when the window around it already reached past (PUT
		// was beyond the JUMP at that refill): that is what the RSX would run after the wait. Read
		// that way it is a plain cache read, with no refill and no GET published.
		if (fifo.reported_get() >= next_cmd + 4)
		{
			word = fifo.fetch_u32(next_cmd).second;
		}
		else if (const u32 at = fifo.translate_address(next_cmd); at != umax)
		{
			word = vm::read32(at);

			// This wait may see PUT move only after the guest has written over the JUMP it noted there
			if (const u32 noted = stood(next_cmd, put, word); noted && noted != word)
			{
				rewritten = std::exchange(word, noted);
				was_rewritten = true;
			}
		}
		else
		{
			return early::none;
		}

		const u32 offs = jump_target(word);

		// Anything but a JUMP runs when the wait ends, as before. So does a jump to itself, the guest
		// parking the RSX, which the run loop watches for, and a jump to an address with no memory
		// behind it, which is the run loop's to report.
		if (offs == umax || offs == next_cmd || fifo.translate_address(offs) == umax)
		{
			return early::none;
		}

		// Nothing past the JUMP yet. Taken once there is, so the commands at the target can be
		// fetched with it: finish_early counts on them being held.
		if (put == offs)
		{
			return early::later;
		}

		if (was_rewritten)
		{
			report_rewrite(next_cmd, rewritten, put, word, true);
		}

		// Expected every frame in Ridge Racer 7, so powers of two
		static u32 s_taken = 0;

		if (const u32 n = ++s_taken; (n & (n - 1)) == 0)
		{
			rsx_log.notice("FIFO: took the JUMP at 0x%x (0x%08x, to 0x%x) while the semaphore acquire before it waited, as the hardware's command fetcher does once PUT is past it. (%u times)",
				next_cmd, word, offs, n);
		}

		clear();
		rsx->last_known_code_start = offs;

		// GET goes to the target, which is where the game looks to see which buffer is free
		fifo.set_get(offs);
		rsx->last_code_jump = next_cmd;

		// The atomic FIFO fetches the commands there now, as the pusher would, and GET moves past
		// what it fetched. The fetch follows the command stream from the target, which only holds
		// while the FIFO is positioned there.
		if (g_cfg.core.rsx_fifo_accuracy)
		{
			fifo.fetch_u32(offs);
		}

		jump = word;
		return early::taken;
	}

	void finish_early(rsx::thread* rsx, u32 jump)
	{
		auto& fifo = *rsx->fifo_ctrl;
		const u32 target = jump_target(jump);

		// Something else moved the FIFO since (lv2 setting GET and PUT): that stands
		if (fifo.get_pos() != target)
		{
			return;
		}

		// restore_state below leaves the next command entry one word early, so the atomic FIFO's
		// next refill could not follow the command stream from the target. It does not need one:
		// the commands there are held from take_early. Fetched again in case they were dropped.
		if (g_cfg.core.rsx_fifo_accuracy && fifo.reported_get() <= target)
		{
			fifo.fetch_u32(target);
		}

		// The run loop steps past the acquire's argument next, which lands on the target
		fifo.restore_state(fifo.last_cmd(), 0, target - 4);
	}

	bool undo_early(rsx::thread* rsx, u32 arg_pos, u32 arg, u32 jump)
	{
		auto& fifo = *rsx->fifo_ctrl;
		const u32 at_arg = fifo.translate_address(arg_pos);
		const u32 at_jump = fifo.translate_address(arg_pos + 4);

		if (at_arg == umax || at_jump == umax || vm::read32(at_arg) != arg || vm::read32(at_jump) != jump)
		{
			return false;
		}

		// As if the JUMP had not been taken: the savestate holds the acquire, to run again from its
		// argument, and the command stream from there
		fifo.set_get(arg_pos);
		return true;
	}

	// From the run loop, before it reads a command. The RSX waited at a JUMP with PUT pointing at it,
	// and did not take it early. PUT has moved since, seen only now: up to an event-stream tick later
	// where the wait on PUT's line does not park (Dimensity 9500). Takes what stood there when PUT
	// moved, as the hardware's command fetcher did, and returns true when that moved the FIFO.
	static bool take_late(rsx::thread* rsx)
	{
		auto& fifo = *rsx->fifo_ctrl;
		const u32 pos = fifo.get_pos();

		if (pos != s_pos) [[likely]]
		{
			return false;
		}

		// An argument there: the note is from another wait
		if (fifo.get_remaining_args_count())
		{
			clear();
			return false;
		}

		const u32 put = rsx->ctrl->put & ~3u;

		// Still waiting
		if (put == pos)
		{
			return false;
		}

		const u32 at = fifo.translate_address(pos);
		const u32 now = at != umax ? static_cast<u32>(vm::read32(at)) : 0;
		const u32 jump = at != umax ? stood(pos, put, now) : 0;
		const u32 offs = jump_target(jump);

		// Decided once per wait
		clear();

		// Memory's word runs. So does a jump to itself, the guest's to write over to let the RSX on,
		// and a jump to an address with no memory behind it, which is the run loop's to report.
		if (!jump || offs == pos || fifo.translate_address(offs) == umax)
		{
			return false;
		}

		if (now != jump)
		{
			report_rewrite(pos, now, put, jump, false);
		}

		// As the run loop runs a JUMP
		rsx->last_known_code_start = offs;
		fifo.set_get(offs, jump);
		return true;
	}
}

namespace rsx::rr7_probe
{
	bool g_on = false;

	namespace
	{
		struct entry
		{
			u64 time;
			u32 a;
			u32 b;
			u32 exec;
			kind k;
		};

		constexpr u32 ring_size = 1024;
		entry s_ring[ring_size]{};
		atomic_t<u32> s_head{0};

		// Where the RSX is, for events recorded on other threads
		atomic_t<u32> s_exec{0};

		// RSX thread only
		u32 s_last_exec = 0;
		u32 s_last_put = 0;
		bool s_last_in_call = false;
		u32 s_rescues = 0;

		// Where the RSX waits with PUT pointing at it, and what it saw there meanwhile
		u32 s_park_pos = umax;

		// Where PUT stood when it moved to the other buffer with no JUMP there yet, and when the RSX
		// first reached it (0: not yet)
		u32 s_pending_pos = umax;
		u64 s_pending_reached = 0;
		u32 s_late_jumps = 0;
		u32 s_park_first = 0;
		u32 s_park_last = 0;
		u32 s_park_samples = 0;

		// Where the RSX entered each command buffer last (RR7 starts every frame at the buffer's start)
		u32 s_starts[2]{umax, umax};

		// The JUMPs left at the end of a buffer when PUT moved to the other one, until the RSX
		// passes them. Two buffers, so two at most; four for a game more than a frame ahead.
		struct slot
		{
			u32 pos = umax;
			u32 word = 0;
			u64 time = 0;
			bool overwritten = false; // the game wrote over it before the RSX got there
		};

		slot s_slots[4]{};
		u32 s_reports = 0;
		u32 s_error_dumps = 0;
		u32 s_overtakes = 0;

		constexpr u32 span = 0x100000;

		// The event history and its reports are for chasing a new desync: ARMSX3_RR7_PROBE=1 in
		// driver_env.txt. The rescues log their one line either way
		bool verbose()
		{
			static const bool on = [] { const char* v = std::getenv("ARMSX3_RR7_PROBE"); return v && *v == '1'; }();
			return on;
		}

		const char* name(kind k)
		{
			switch (k)
			{
			case kind::put_switch: return "PUT to other buffer (new, old)";
			case kind::rsx_switch: return "RSX to other buffer (new, old)";
			case kind::acquire_pass: return "acquire passed at once (addr, value)";
			case kind::acquire_wait: return "acquire waits (addr, awaited)";
			case kind::acquire_done: return "acquire satisfied (addr, us waited)";
			case kind::release_406e: return "NV406E release (addr, value)";
			case kind::release_tex: return "NV4097 texture-read release (addr, value)";
			case kind::release_backend: return "NV4097 back-end release (addr, value)";
			case kind::set_ref: return "REF set (value)";
			case kind::parked: return "waiting at PUT, word there (pos, word)";
			case kind::rescued: return "went to the buffer start (from, to)";
			case kind::rsx_event: return "rsx event to the game (flags lo, hi)";
			case kind::lv2_sema_post: return "lv2 semaphore post (id, by PPU)";
			}

			return "?";
		}

		// A JUMP the RSX can follow: one whose target is mapped. In the test103 log the spot where PUT
		// stood held 0x3f000000 and later 0x3fa0159c when the RSX got there, a word the game had not
		// finished writing that reads as a JUMP to 0x1f000000 / 0x1fa0159c, far outside the IO map.
		// Taken for the JUMP, the RSX ran off the map (FIFO errors at 6:15, Dead FIFO at 7:41); read as
		// "not written yet" the hold waits for the real one
		bool is_jump(u32 word)
		{
			const u32 target = rsx::parked_jump::jump_target(word);
			if (target == umax)
			{
				return false;
			}

			auto* rsx = rsx::get_current_renderer();
			return !rsx || rsx->fifo_ctrl->translate_address(target) != umax;
		}

		u32 label(rsx::thread* rsx, u32 index)
		{
			const u32 addr = rsx->get_context()->fw.label_addr;
			return addr ? static_cast<u32>(vm::read32(addr + index * 0x10)) : 0;
		}

		void dump_ring(u64 now, u32 count)
		{
			const u32 head = s_head;

			for (u32 i = std::min(count, std::min(head, ring_size)); i; i--)
			{
				const entry& e = s_ring[(head - i) % ring_size];
				rsx_log.warning("RR7 probe:   -%8llu us  RSX at 0x%07x  %s: 0x%x, 0x%x", now - e.time, e.exec, name(e.k), e.a, e.b);
			}
		}
	}

	void record(kind k, u32 a, u32 b)
	{
		if (!g_on)
		{
			return;
		}

		entry& e = s_ring[s_head++ % ring_size];
		e.time = get_system_time();
		e.a = a;
		e.b = b;
		e.exec = s_exec.raw();
		e.k = k;
	}

	void boot(bool on)
	{
		g_on = on;
		s_head = 0;
		s_last_exec = 0;
		s_last_put = 0;
		s_last_in_call = false;
		s_rescues = 0;
		s_park_pos = umax;
		s_pending_pos = umax;
		s_pending_reached = 0;
		s_late_jumps = 0;
		s_starts[0] = s_starts[1] = umax;
		s_reports = 0;
		s_error_dumps = 0;
		s_overtakes = 0;

		for (slot& s : s_slots)
		{
			s = {};
		}

		if (on && verbose())
		{
			rsx_log.warning("RR7 probe: on. Logs when the game writes over the JUMP at the end of a command buffer before the RSX gets there.");
		}
	}

	void step(rsx::thread* rsx)
	{
		auto& fifo = *rsx->fifo_ctrl;
		const u32 exec = fifo.get_pos();
		const u32 put = rsx->ctrl->put & ~3u;

		s_exec.release(exec);

		// Subroutine CALLs and their RETs are not buffer switches: RR7 keeps its subroutines in
		// [0xc90000, 0xcb0000), just below its first command buffer
		// It also calls a subroutine at IO offset 0 (0x0 .. 0x98c in the test100 log). Taken for a buffer
		// switch, its address 0 was noted as the start of a buffer in place of 0x10a0000, and at 2:25 the
		// late-JUMP rescue found no start for the buffer PUT had moved to and let the RSX run on
		const bool in_call = exec - 0xc90000 < 0x20000 || exec < 0x100000;

		if (!in_call && !s_last_in_call && exec - s_last_exec >= span && s_last_exec - exec >= span)
		{
			record(kind::rsx_switch, exec, s_last_exec);

			// The RSX left that buffer: where PUT stood there no longer matters
			s_pending_pos = umax;

			// A frame's first command: the start of that buffer
			if ((exec & 0xffff) == 0)
			{
				if (s_starts[0] == exec || s_starts[1] == exec)
				{
				}
				else if (s_starts[0] == umax || exec - s_starts[0] < span || s_starts[0] - exec < span)
				{
					s_starts[0] = exec;
				}
				else
				{
					s_starts[1] = exec;
				}
			}
		}

		s_last_exec = exec;
		s_last_in_call = in_call;

		if (put == exec && !in_call && !fifo.get_remaining_args_count())
		{
			if (const u32 at = fifo.translate_address(exec); at != umax)
			{
				on_parked(exec, vm::read32(at));
			}
		}

		if (put != s_last_put)
		{
			if (s_last_put && put - s_last_put >= span && s_last_put - put >= span)
			{
				record(kind::put_switch, put, s_last_put);

				// The game moves PUT a moment before it writes the JUMP where PUT stood. The 4:04 FIFO
				// error of the test96 log: the RSX was in a semaphore acquire just short of PUT, the
				// release and the PUT move came 1 us apart, and it read the method word still standing
				// there (0x00041bac) and ran last lap's commands in that buffer.
				s_pending_pos = umax;
				s_pending_reached = 0;

				if (const u32 at = fifo.translate_address(s_last_put); at != umax && !is_jump(vm::read32(at)))
				{
					s_pending_pos = s_last_put;
				}

				// The JUMP to the new buffer stands where PUT was
				if (const u32 at = fifo.translate_address(s_last_put); at != umax)
				{
					if (const u32 word = vm::read32(at); is_jump(word))
					{
						slot* free = &s_slots[0];

						for (slot& s : s_slots)
						{
							if (s.pos == umax || s.pos == s_last_put)
							{
								free = &s;
								break;
							}

							if (s.time < free->time)
							{
								free = &s;
							}
						}

						*free = {s_last_put, word, get_system_time()};
					}
				}
			}

			s_last_put = put;
		}

		for (slot& s : s_slots)
		{
			if (s.pos == umax)
			{
				continue;
			}

			// Passed: the RSX is in the JUMP's target, or past the slot in the same buffer
			if (exec - rsx::parked_jump::jump_target(s.word) < span || (exec > s.pos && exec - s.pos < span))
			{
				s = {};
				continue;
			}

			if (s.overwritten)
			{
				// Reported; rescue() takes the JUMP when the RSX gets there
				continue;
			}

			const u32 at = fifo.translate_address(s.pos);
			const u32 now_word = at != umax ? static_cast<u32>(vm::read32(at)) : s.word;

			if (now_word == s.word)
			{
				continue;
			}

			const u64 now = get_system_time();
			const u32 n = ++s_reports;

			if (verbose() && (n <= 16 || (n & (n - 1)) == 0))
			{
				const bool same_buffer = exec <= s.pos && s.pos - exec < span;
				const bool waiting = exec == rsx->last_sema_cmd + 4 || exec == rsx->last_sema_cmd + 8;

				rsx_log.warning("RR7 probe: the game wrote over the JUMP at 0x%x (0x%08x, to 0x%x; now 0x%08x) %llu us after PUT left that buffer. The RSX is at 0x%x, %s%s. "
					"GET published 0x%x, reported 0x%x, PUT 0x%x, REF 0x%x, label 1 = 0x%x, label 128 = 0x%x, last acquire at 0x%x on 0x%x. (%u times)",
					s.pos, s.word, rsx::parked_jump::jump_target(s.word), now_word, now - s.time, exec,
					same_buffer ? fmt::format("0x%x bytes before it in the same buffer", s.pos - exec) : std::string("in the other buffer"),
					waiting ? ", at a semaphore acquire" : "",
					+rsx->ctrl->get, fifo.reported_get(), put, +rsx->ctrl->ref, label(rsx, 1), label(rsx, 128),
					rsx->last_sema_cmd, rsx->last_sema_addr, n);

				if (n <= 4)
				{
					dump_ring(now, 64);
				}
			}

			// Kept: the RSX still has to get there, and the JUMP the hardware would have taken is known
			s.overwritten = true;
		}
	}

	void on_parked(u32 pos, u32 word)
	{
		if (!g_on)
		{
			return;
		}

		if (s_park_pos != pos)
		{
			s_park_pos = pos;
			s_park_first = word;
			s_park_samples = 0;
			record(kind::parked, pos, word);
		}
		else if (word != s_park_last)
		{
			record(kind::parked, pos, word);
		}

		s_park_last = word;
		s_park_samples++;
	}

	bool rescue(rsx::thread* rsx)
	{
		auto& fifo = *rsx->fifo_ctrl;

		// The game wrote over a buffer's end JUMP while the RSX was still behind it in that buffer
		// (the 3:44 Dead FIFO of the test89 log: 0xfeed0000 there, the RSX 0x3ea3c bytes short of it).
		// On the console the RSX had long passed it. Take the JUMP that stood there.
		for (slot& s : s_slots)
		{
			if (!s.overwritten || fifo.get_pos() != s.pos || fifo.get_remaining_args_count())
			{
				continue;
			}

			const u32 at = fifo.translate_address(s.pos);
			const u32 now_word = at != umax ? static_cast<u32>(vm::read32(at)) : 0;
			const u32 target = rsx::parked_jump::jump_target(s.word);
			const slot taken = s;
			s = {};

			if (is_jump(now_word) || target == umax)
			{
				// A JUMP stands there again: that one runs
				continue;
			}

			record(kind::rescued, taken.pos, target);

			if (const u32 n = ++s_overtakes; n <= 16 || (n & (n - 1)) == 0)
			{
				rsx_log.warning("RR7: the game wrote over the JUMP at 0x%x before the RSX got there (0x%08x stands there now, %llu us after PUT left that buffer). Took the JUMP that stood there (0x%08x, to 0x%x). (%u times)",
					taken.pos, now_word, get_system_time() - taken.time, taken.word, target, n);
			}

			rsx->last_known_code_start = target;
			fifo.set_get(target);
			return true;
		}

		if (s_pending_pos != umax && fifo.get_pos() == s_pending_pos && !fifo.get_remaining_args_count())
		{
			const u32 pos = s_pending_pos;
			const u32 put = rsx->ctrl->put & ~3u;
			const u32 at = fifo.translate_address(pos);
			const u32 now = at != umax ? static_cast<u32>(vm::read32(at)) : 0;

			// PUT back in this buffer, or the JUMP is there now: what stands there runs
			if (at == umax || is_jump(now) || put - pos < span || pos - put < span)
			{
				s_pending_pos = umax;
				return false;
			}

			const u64 time = get_system_time();

			if (!s_pending_reached)
			{
				s_pending_reached = time;
			}

			// Give the game the moment it needs to write the JUMP; the RSX on the console is far
			// slower to get here than the few microseconds this one takes
			if (time - s_pending_reached < 2000)
			{
				return true;
			}

			s_pending_pos = umax;

			u32 start = umax;

			for (const u32 st : s_starts)
			{
				if (st != umax && put - st < span)
				{
					start = st;
				}
			}

			if (start == umax || start == pos)
			{
				return false;
			}

			record(kind::rescued, pos, start);

			if (const u32 n = ++s_late_jumps; n <= 16 || (n & (n - 1)) == 0)
			{
				rsx_log.warning("RR7: PUT moved to 0x%x in the other buffer and no JUMP was written where it stood (0x%x, 0x%08x there, %llu us after the RSX got there). Went to 0x%x, where the frames in that buffer start. (%u times)",
					put, pos, now, time - s_pending_reached, start, n);
			}

			rsx->last_known_code_start = start;
			fifo.set_get(start);
			return true;
		}

		if (s_park_pos == umax)
		{
			return false;
		}

		const u32 pos = s_park_pos;
		const u32 put = rsx->ctrl->put & ~3u;

		// Still waiting there
		if (put == pos)
		{
			return false;
		}

		s_park_pos = umax;

		if (fifo.get_pos() != pos || fifo.get_remaining_args_count())
		{
			return false;
		}

		const u32 at = fifo.translate_address(pos);

		if (at == umax)
		{
			return false;
		}

		const u32 now = vm::read32(at);

		// A JUMP there, or PUT still in this buffer: what stands there runs
		if (is_jump(now) || put - pos < span || pos - put < span)
		{
			return false;
		}

		u32 start = umax;

		for (const u32 st : s_starts)
		{
			if (st != umax && put - st < span)
			{
				start = st;
			}
		}

		if (start == umax || start == pos)
		{
			return false;
		}

		record(kind::rescued, pos, start);

		if (const u32 n = ++s_rescues; n <= 16 || (n & (n - 1)) == 0)
		{
			rsx_log.warning("RR7: the RSX waited at 0x%x with PUT there (%u looks, first 0x%08x, last 0x%08x). PUT moved to 0x%x in the other buffer, and 0x%08x stands there now, not a JUMP. Went to 0x%x, where the frames in that buffer start. (%u times)",
				pos, s_park_samples, s_park_first, s_park_last, put, now, start, n);
		}

		rsx->last_known_code_start = start;
		fifo.set_get(start);
		return true;
	}

	void on_error(rsx::thread* rsx, u32 cmd)
	{
		if (!g_on || !verbose() || s_error_dumps >= 2)
		{
			return;
		}

		s_error_dumps++;

		const u64 now = get_system_time();
		rsx_log.warning("RR7 probe: FIFO error at 0x%x (0x%08x). GET published 0x%x, reported 0x%x, PUT 0x%x, REF 0x%x, label 1 = 0x%x, label 128 = 0x%x. Last 96 events:",
			rsx->fifo_ctrl->get_pos(), cmd, +rsx->ctrl->get, rsx->fifo_ctrl->reported_get(), +rsx->ctrl->put, +rsx->ctrl->ref, label(rsx, 1), label(rsx, 128));
		dump_ring(now, 96);
	}
}

namespace rsx
{
	namespace FIFO
	{
		FIFO_control::FIFO_control(::rsx::thread* pctrl)
		{
			m_thread = pctrl;
			m_ctrl = pctrl->ctrl;
			m_iotable = &pctrl->iomap_table;

			// A JUMP noted in the last game's command stream means nothing in this one
			::rsx::parked_jump::clear();

			// TEST BUILD: Ridge Racer 7 probe (RSXRr7Probe.h)
			::rsx::rr7_probe::boot(::rsx::parked_jump::is_ridge_racer_7());
		}

		u32 FIFO_control::translate_address(u32 address) const
		{
			if (m_thread->get_context()->fw.is_fifo_rsx_local)
			{
				if (address >= m_thread->local_mem_size)
				{
					return umax;
				}

				return rsx::constants::local_mem_base + address;
			}

			return m_iotable->get_addr(address);
		}

		void FIFO_control::sync_get() const
		{
			// Every 8th packet. The guest reads GET to work out how much ring space is
			// free, and it is far ahead of us here (FIFO stalls measure 0.1/frame), so a
			// bounded lag is invisible to it. Anything that can idle or block publishes
			// immediately via sync_get_force so a waiting producer is never held up.
			// With the atomic puller the value only moves when a refill lands, and the
			// refill publishes it at once.
			if (++m_get_sync_counter & 7)
			{
				return;
			}

			m_ctrl->get.release(m_published_get = reported_get());
		}

		u32 FIFO_control::reported_get() const
		{
			// GET is the RSX read pointer, not its execution pointer (RPCS3 #19606, elad335).
			// With the atomic puller that is the end of the window fetched around the command
			// being executed; with nothing fetched (the fast puller) it is the position itself.
			if (m_fifo_pos - m_cache_addr <= m_hit_size)
			{
				// Atomic FIFO only path
				return m_cache_addr + m_hit_size;
			}

			return m_fifo_pos;
		}

		void FIFO_control::sync_get_force() const
		{
			m_get_sync_counter = 0;

			// Publish real progress only. The drain paths call this every time they are entered,
			// and while the ring is empty or blocked that is once per run loop iteration with GET
			// unmoved: measured at ~91000 of 137000 iterations per frame in Spider-Man: Web of
			// Shadows, every one of them a coherence miss on the line holding put.
			//
			// The cost lands on the guest rather than on us, which is why it reads as a freeze
			// with sound: the PPU feeding the ring is the thread contending for that line, so it
			// stops producing while threads that never touch it carry on.
			const u32 get = reported_get();

			if (m_published_get == get)
			{
				return;
			}

			m_ctrl->get.release(m_published_get = get);
		}

		std::string FIFO_control::debug_snapshot() const
		{
			return fmt::format("fifo: get=0x%06x put=0x%06x internal=0x%06x published=0x%06x remaining=%u cmd=0x%08x memwatch=0x%06x",
				m_ctrl ? +m_ctrl->get : 0u, m_ctrl ? +m_ctrl->put : 0u,
				m_fifo_pos, m_published_get, m_remaining_commands, m_cmd, m_memwatch_addr);
		}

		void FIFO_control::restore_state(u32 cmd, u32 count, u32 position)
		{
			m_cmd = cmd;
			m_command_inc = ((m_cmd & RSX_METHOD_NON_INCREMENT_CMD_MASK) == RSX_METHOD_NON_INCREMENT_CMD) ? 0 : 4;
			m_remaining_commands = count;
			m_fifo_pos = position - (count ? 4 : 0);
			m_args_ptr = m_iotable->get_addr(m_fifo_pos);
			m_command_reg = (m_cmd & 0xffff) + m_command_inc * (((m_cmd >> 18) - count) & 0x7ff) - m_command_inc;

			// count is the arguments left plus the one at position, which runs again, so the next
			// header is just past them. Upstream has m_fifo_pos + count * 4 here, which is the
			// last argument for a state saved mid-command: the refill then walks the stream from
			// an argument, and upstream's own sanity check fails at the next header.
			m_next_cmd_entry = position + count * 4;
		}

		void FIFO_control::set_channel(RsxDmaControl* ctrl)
		{
			invalidate_cache();

			m_ctrl = ctrl;
			m_memwatch_addr = 0;
			m_memwatch_cmp = 0;
			m_remaining_commands = 0;
		}

		void FIFO_control::inc_get(bool wait)
		{
			m_fifo_pos += 4;

			if (!m_cache_size && wait && read_put<false>() == m_fifo_pos)
			{
				// NOTE: Only supposed to be invoked to wait for a single arg on command[0] (4 bytes)
				// Wait for put to allow us to procceed execution
				sync_get_force();
				invalidate_cache();

				// NOTE: lv2 waits for a freed context to go away, which only happens once this command returns
				while (read_put() == m_fifo_pos && !Emu.IsStopped() && !m_thread->get_context()->fw.free_requested)
				{
					m_thread->cpu_wait({});
				}
			}
		}

		template <bool Full>
		inline u32 FIFO_control::read_put() const
		{
			if constexpr (!Full)
			{
				return m_ctrl->put & ~3;
			}
			else
			{
				if (u32 put = m_ctrl->put; (put & 3) == 0) [[likely]]
				{
					return put;
				}

				return m_ctrl->put.and_fetch(~3);
			}
		}

		std::pair<bool, u32> FIFO_control::fetch_u32_refill(u32 addr)
		{
			const u32 window_addr = addr & -128;

			// Refill when addr is outside the data we hold, or when the window starting at it
			// would run past that data: upstream refills at every window, so that is where it
			// would pick up a PUT that moved since our fetch.
			if (addr - m_cache_addr >= m_cache_size || (window_addr - m_cache_addr) + fetch_window_size > m_cache_size)
			{
				const u32 put = read_put();

				if (put == addr)
				{
					return {false, FIFO_EMPTY};
				}

				m_hit_size = 0;
				m_cache_addr = window_addr;

				const u32 addr1 = translate_address(m_cache_addr);

				if (addr1 == umax)
				{
					m_cache_size = 0;
					return {false, FIFO_ERROR};
				}

				if (addr == m_next_cmd_entry)
				{
					if (const u32 cmd = vm::read32(addr1 | (addr & 127)); cmd & RSX_METHOD_NON_METHOD_CMD_MASK)
					{
						// The next command is flow control (or invalid): hand it over by itself, with
						// nothing past it fetched and GET left where it is. GET past a JUMP claims the
						// RSX read memory it will never run, and a guest that frees command buffer
						// space by GET then overwrites commands the RSX has not run yet: the "possible
						// desync" behind Uncharted 2's black screen and Armored Core 4's freeze.
						m_cache_addr = addr;
						m_cache_size = 4;
						m_hit_size = 4;
						write_to_ptr<be_t<u32>>(m_cache[0], cmd);
						return {true, cmd};
					}
				}

				m_cache_size = std::min<u32>((put | 0x7f) - m_cache_addr, u32{sizeof(m_cache)} - 1) + 1;

				if (0x100000 - (m_cache_addr & 0xfffff) < m_cache_size)
				{
					// Check if memory layout changes in the next 1MB page boundary
					if ((addr1 >> 20) + 1 != (translate_address(m_cache_addr + 0x100000) >> 20))
					{
						// Trim cache as needed if memory layout changes
						m_cache_size = 0x100000 - (m_cache_addr & 0xfffff);
					}
				}

				// Make mask of cache lines to fetch
				// A full mask cannot be built by shifting, since 1u << 32 is undefined.
				const u32 lines_to_fetch = m_cache_size / 128;
				u32 to_fetch = (lines_to_fetch >= cache_line_count)
					? ~0u
					: ((1u << lines_to_fetch) - 1);

				if (addr < put && put < m_cache_addr + m_cache_size)
				{
					// Adjust to knownly-prepared FIFO buffer bounds
					m_cache_size = put - m_cache_addr;
				}

				// Atomic FIFO debug options
				const bool force_cache_fill = g_cfg.core.rsx_fifo_accuracy == rsx_fifo_mode::atomic_ordered;
				const bool strict_fetch_ordering = g_cfg.core.rsx_fifo_accuracy >= rsx_fifo_mode::atomic_ordered;

				if (rsx::prof::enabled()) [[unlikely]]
				{
					rsx::prof::g_fifo_refills++;
					rsx::prof::g_fifo_refill_bytes += m_cache_size;
				}

				// Covers the reservation lock and the line fetch loop below. Refills run a few
				// hundred times a frame rather than per command, so unlike a per-command scope
				// this costs nothing measurable. Each one copies and then re-compares every
				// 128-byte line, so it moves twice the bytes it fetches, against memory the
				// guest PPU is actively writing.
				RSX_PROF_SCOPE(fifo_refill);

				rsx::reservation_lock<true, 1> rsx_lock(addr1, m_cache_size, true);
				const auto src = vm::_ptr<spu_rdata_t>(addr1);

				u64 start_time = 0;
				u32 bytes_read = 0;

				// The command stream is followed through the lines as they arrive, and the fetch
				// stops just past the first flow control command (RPCS3 #19820, elad335). Upstream
				// asserts the next header is within the 8KB one command can span; here a value
				// outside it, which means the position moved without it, only skips the walk.
				u32 fifo_code_path = m_next_cmd_entry;

				if (fifo_code_path - m_fifo_pos >= 8192)
				{
					fifo_code_path = umax;
				}

				// Find the next set bit after every iteration
				for (int i = 0;; i = (std::countr_zero<u32>(std::rotl<u32>(to_fetch, 0 - i - 1)) + i + 1) % cache_line_count)
				{
					// If a reservation is being updated, try to load another
					const auto& res = vm::reservation_acquire(addr1 + i * 128);
					const u64 time0 = res;

					if (!(time0 & 127))
					{
						mov_rdata(m_cache[i], src[i]);

						if (time0 == res && cmp_rdata(m_cache[i], src[i]))
						{
							// The fetch of the cache line content has been successful, unset its bit
							to_fetch &= ~(1u << i);

							// Every line below this one is in, so the commands up to the first line
							// still missing can be read.
							if (fifo_code_path != umax && (to_fetch & ((1u << i) - 1)) == 0)
							{
								const u32 held = to_fetch ? std::countr_zero(to_fetch) * 128 : bytes_read + 128;
								const u32 high_addr = m_cache_addr + std::min<u32>(m_cache_size, held);
								bool flow_control = false;

								while (fifo_code_path < high_addr)
								{
									const u32 cmd = read_from_ptr_unsafe<be_t<u32>>(+m_cache[0], fifo_code_path - m_cache_addr);
									fifo_code_path += 4;

									if (cmd & RSX_METHOD_NON_METHOD_CMD_MASK) [[unlikely]]
									{
										flow_control = true;
										break;
									}

									fifo_code_path += ((cmd >> 18) & 0x7ff) * 4;
								}

								// A flag rather than upstream's fifo_code_path < high_addr: a JUMP in
								// the last word of the lines held so far ends the walk exactly at
								// high_addr, which that test takes for no JUMP, and the lines after it
								// were then fetched and walked as if they ran next.
								if (flow_control)
								{
									m_cache_size = std::max<u32>(fifo_code_path, addr + 4) - m_cache_addr;
									break;
								}
							}

							if (!to_fetch)
							{
								break;
							}

							bytes_read += 128;
							continue;
						}
					}

					if (!start_time)
					{
						if (bytes_read >= 256 && !force_cache_fill)
						{
							// Cut our losses if we have something to work with.
							// This is the first time falling out of the reservation loop above, so we have clean data with no holes.
							m_cache_size = bytes_read;
							break;
						}

						start_time = get_system_time();

						if (rsx::prof::enabled()) [[unlikely]]
						{
							rsx::prof::g_fifo_refill_stalls++;
						}
					}

					auto now = get_system_time();
					if (now - start_time >= 50u)
					{
						if (m_thread->is_stopped())
						{
							return {};
						}

						{
							RSX_PROF_SCOPE(idle_pause);
							m_thread->cpu_wait({});
						}

						const auto then = std::exchange(now, get_system_time());
						start_time = now;
						m_thread->performance_counters.idle_time += now - then;
					}
					else
					{
						busy_wait(200);
					}

					if (strict_fetch_ordering)
					{
						i = (i - 1) % cache_line_count;
					}
				}

				// start_time is only set once the refill has had to wait, so this charges
				// exactly the spin and nothing else.
				if (start_time && rsx::prof::enabled()) [[unlikely]]
				{
					rsx::prof::g_fifo_refill_stall_us += (get_system_time() - start_time);
				}
			}

			m_hit_size = std::min<u32>(m_cache_size, (window_addr - m_cache_addr) + fetch_window_size);

			// Update FIFO GET. At once, not on the packet lag: what waits on it (a guest
			// waiting for GET to reach PUT, Ratchet & Clank's labels) needs it before the
			// fetched commands run. A new window inside held data moves it as a refill does.
			sync_get_force();
			atomic_fence_seq_cst();

			const auto ret = read_from_ptr_unsafe<be_t<u32>>(+m_cache[0], addr - m_cache_addr);
			return {true, ret};
		}

		void FIFO_control::set_get(u32 get, u32 spin_cmd)
		{
			invalidate_cache();

			m_thread->last_code_jump = m_fifo_pos;
			m_next_cmd_entry = get;

			if (spin_cmd && m_fifo_pos == get)
			{
				m_memwatch_addr = get;
				m_memwatch_cmp = spin_cmd;
				m_ctrl->get.release(m_published_get = get);
				return;
			}

			// Update ctrl registers
			m_ctrl->get.release(m_published_get = m_fifo_pos = get);
			m_remaining_commands = 0;
		}

		std::span<const u32> FIFO_control::get_current_arg_ptr(u32 length_in_words) const
		{
			if (!length_in_words)
			{
				// This means the caller is doing something stupid
				rsx_log.error("Invalid access to FIFO args data, requested length = 0");
				return {};
			}

			if (m_accurate_fetch)
			{
				// Return a pointer to the cache storage with confined access
				const u32 cache_offset_in_words = (m_fifo_pos - m_cache_addr) / 4;
				const u32 cache_size_in_words = m_cache_size / 4;
				return {reinterpret_cast<const u32*>(&m_cache) + cache_offset_in_words, cache_size_in_words - cache_offset_in_words};
			}

			// Return a raw pointer to contiguous memory
			constexpr u32 _1M = 0x100000;
			const u32 size = length_in_words * sizeof(u32);
			const u32 from = translate_address(m_fifo_pos);

			for (u32 remaining = size, addr = m_fifo_pos, ptr = from; remaining > 0;)
			{
				const u32 next_block = utils::align(addr + 1, _1M);
				const u32 available = (next_block - addr);
				if (remaining <= available)
				{
					return { static_cast<const u32*>(vm::base(from)), length_in_words };
				}

				remaining -= available;
				const u32 next_ptr = translate_address(next_block);
				if (next_ptr != (ptr + available))
				{
					return { static_cast<const u32*>(vm::base(from)), (size - remaining) / sizeof(u32)};
				}

				ptr = next_ptr;
				addr = next_block;
			}

			fmt::throw_exception("Unreachable");
		}

		bool FIFO_control::read_unsafe(register_pair& data)
		{
			// Fast read with no processing, only safe inside a PACKET_BEGIN+count block
			if (m_remaining_commands)
			{
				bool ok{};
				u32 arg = 0;

				m_fifo_pos += 4;

				if (g_cfg.core.rsx_fifo_accuracy) [[ unlikely ]]
				{
					std::tie(ok, arg) = fetch_u32(m_fifo_pos);

					if (!ok)
					{
						if (arg == FIFO_ERROR)
						{
							m_thread->recover_fifo();
						}
						else
						{
							m_fifo_pos -= 4;
						}

						return false;
					}
				}
				else
				{
					if (m_fifo_pos == read_put<false>())
					{
						m_fifo_pos -= 4;
						return false;
					}

					m_args_ptr += 4;
					arg = vm::read32(m_args_ptr);
				}

				m_command_reg += m_command_inc;

				--m_remaining_commands;

				data.set(m_command_reg, arg);
				return true;
			}

			m_fifo_pos += 4;
			return false;
		}

		// Optimization for methods which can be batched together
		// Beware, can be easily misused
		bool FIFO_control::skip_methods(u32 count)
		{
			if (m_remaining_commands > count)
			{
				m_command_reg += m_command_inc * count;
				m_remaining_commands -= count;
				m_fifo_pos += 4 * count;
				m_args_ptr += 4 * count;
				return true;
			}

			m_fifo_pos += 4 * m_remaining_commands;
			m_remaining_commands = 0;
			return false;
		}

		void FIFO_control::abort()
		{
			m_remaining_commands = 0;
		}

		void FIFO_control::read(register_pair& data)
		{
			m_accurate_fetch = !!g_cfg.core.rsx_fifo_accuracy;

			if (m_remaining_commands)
			{
				// Previous block aborted to wait for PUT pointer
				if (!read_unsafe(data))
				{
					// failed reads leave data unchanged
					data.reg = FIFO_EMPTY;
				}

				return;
			}

			if (m_memwatch_addr)
			{
				if (m_fifo_pos == m_memwatch_addr)
				{
					if (const u32 addr = translate_address(m_memwatch_addr); addr + 1)
					{
						if (vm::read32(addr) == m_memwatch_cmp)
						{
							// Still spinning in place
							data.reg = FIFO_EMPTY;
							return;
						}
					}
				}

				m_memwatch_addr = 0;
				m_memwatch_cmp = 0;
			}

			if (!m_accurate_fetch) [[ likely ]]
			{
				const u32 put = read_put();

				if (put == m_fifo_pos)
				{
					// Nothing to do
					data.reg = FIFO_EMPTY;
					return;
				}

				if (const u32 addr = translate_address(m_fifo_pos); addr + 1)
				{
					m_cmd = vm::read32(addr);
				}
				else
				{
					data.reg = FIFO_ERROR;
					return;
				}
			}
			else
			{
				if (auto [ok, arg] = fetch_u32(m_fifo_pos); ok)
				{
					m_cmd = arg;
				}
				else
				{
					data.reg = arg;
					return;
				}
			}

			if (m_cmd & RSX_METHOD_NON_METHOD_CMD_MASK) [[unlikely]]
			{
				// Where the stream goes next is set_get's to say.
				m_next_cmd_entry = umax;

				if ((m_cmd & RSX_METHOD_OLD_JUMP_CMD_MASK) == RSX_METHOD_OLD_JUMP_CMD ||
					(m_cmd & RSX_METHOD_NEW_JUMP_CMD_MASK) == RSX_METHOD_NEW_JUMP_CMD ||
					(m_cmd & RSX_METHOD_CALL_CMD_MASK) == RSX_METHOD_CALL_CMD ||
					(m_cmd & RSX_METHOD_RETURN_MASK) == RSX_METHOD_RETURN_CMD)
				{
					// Flow control, stop reading
					data.reg = m_cmd;
					return;
				}

				// Malformed command, optional recovery
				data.reg = FIFO_ERROR;
				return;
			}

			ensure(!m_remaining_commands);
			const u32 count = (m_cmd >> 18) & 0x7ff;

			m_next_cmd_entry = m_fifo_pos + count * 4 + 4;

			if (!count)
			{
				m_fifo_pos += 4;
				sync_get_force();
				data.reg = FIFO_NOP;
				return;
			}

#ifdef __APPLE__
			// Set for every count, because read_unsafe also resumes a one-argument packet
			m_command_inc = ((m_cmd & RSX_METHOD_NON_INCREMENT_CMD_MASK) == RSX_METHOD_NON_INCREMENT_CMD) ? 0 : 4;

#endif
			if (count > 1)
			{
				// Set up readback parameters
				m_command_reg = m_cmd & 0xfffc;
#ifndef __APPLE__
				m_command_inc = ((m_cmd & RSX_METHOD_NON_INCREMENT_CMD_MASK) == RSX_METHOD_NON_INCREMENT_CMD) ? 0 : 4;
#endif
				m_remaining_commands = count - 1;
			}

			if (g_cfg.core.rsx_fifo_accuracy)
			{
				m_fifo_pos += 4;

				auto [ok, arg] = fetch_u32(m_fifo_pos);

				if (!ok)
				{
					// Optional recovery
					if (arg == FIFO_ERROR)
					{
						data.reg = FIFO_ERROR;
					}
					else
					{
#ifdef __APPLE__
						// read_unsafe steps position and register before it reads, so park both one step before argument 1
						static atomic_t<u32> s_first_arg_waits = 0;
						if (const u32 n = ++s_first_arg_waits; (n & (n - 1)) == 0)
						{
							rsx_log.warning("FIFO: first argument not yet written (count %u, method 0x%x)", n, m_cmd & 0xfffc);
						}

						data.reg = FIFO_EMPTY;
						m_fifo_pos -= 4;
						m_command_reg = (m_cmd & 0xfffc) - m_command_inc;
						m_remaining_commands = count;
#else
						// Rewind to the header so read_unsafe() resumes from the first argument
						// (it pre-increments both the FIFO position and the method register)
						data.reg = FIFO_EMPTY;
						m_fifo_pos -= 4;
						m_command_inc = ((m_cmd & RSX_METHOD_NON_INCREMENT_CMD_MASK) == RSX_METHOD_NON_INCREMENT_CMD) ? 0 : 4;
						m_command_reg = (m_cmd & 0xfffc) - m_command_inc;
						m_remaining_commands++;
#endif
					}

					return;
				}

				data.set(m_cmd & 0xfffc, arg);
				return;
			}

			inc_get(true); // Wait for data block to become available

			// Validate the args ptr if the command attempts to read from it
			m_args_ptr = translate_address(m_fifo_pos);
			if (m_args_ptr == umax) [[unlikely]]
			{
				// Optional recovery
				data.reg = FIFO_ERROR;
				return;
			}

			data.set(m_cmd & 0xfffc, vm::read32(m_args_ptr));
		}

		void flattening_helper::reset(bool _enabled)
		{
			enabled = _enabled;
			num_collapsed = 0;
			in_begin_end = false;
		}

		void flattening_helper::force_disable()
		{
			if (enabled)
			{
				rsx_log.warning("FIFO optimizations have been disabled as the application is not compatible with per-frame analysis");

				reset(false);
				fifo_hint = optimization_hint::application_not_compatible;
			}
		}

		void flattening_helper::evaluate_performance(u32 total_draw_count)
		{
			if (!enabled)
			{
				if (fifo_hint == optimization_hint::application_not_compatible)
				{
					// Not compatible, do nothing
					return;
				}

				if (total_draw_count <= 2000)
				{
					// Low draw call pressure
					fifo_hint = optimization_hint::load_low;
					return;
				}

				if (fifo_hint == optimization_hint::load_unoptimizable)
				{
					// Nope, wait for stats to change
					return;
				}
			}

			if (enabled)
			{
				// Currently activated. Check if there is any benefit
				if (num_collapsed < 500)
				{
					// Not worth it, disable
					enabled = false;
					fifo_hint = load_unoptimizable;
				}

				u32 real_total = total_draw_count + num_collapsed;
				if (real_total <= 2000)
				{
					// Low total number of draws submitted, no need to keep trying for now
					enabled = false;
					fifo_hint = load_low;
				}

				reset(enabled);
			}
			else
			{
				// Not enabled, check if we should try enabling
				ensure(total_draw_count > 2000);
				if (fifo_hint != load_unoptimizable)
				{
					// If its set to unoptimizable, we already tried and it did not work
					// If it resets to load low (usually after some kind of loading screen) we can try again
					ensure(in_begin_end == false); // "Incorrect initial state"
					ensure(num_collapsed == 0);
					enabled = true;
				}
			}
		}

		flatten_op flattening_helper::test(register_pair& command)
		{
			u32 flush_cmd = ~0u;
			switch (const u32 reg = (command.reg >> 2))
			{
			case NV4097_SET_BEGIN_END:
			{
				in_begin_end = !!command.value;

				if (command.value)
				{
					// This is a BEGIN call
					if (!deferred_primitive) [[likely]]
					{
						// New primitive block
						deferred_primitive = command.value;
					}
					else if (deferred_primitive == command.value)
					{
						// Same primitive can be chanined; do nothing
						command.reg = FIFO_DISABLED_COMMAND;
					}
					else
					{
						// Primitive command has changed!
						// Flush
						flush_cmd = command.value;
					}
				}
				else if (deferred_primitive)
				{
					command.reg = FIFO_DRAW_BARRIER;
					draw_count++;
				}
				else
				{
					rsx_log.error("Fifo flattener misalignment, disable FIFO reordering and report to developers");
					in_begin_end = false;
					flush_cmd = 0u;
				}

				break;
			}
			case NV4097_DRAW_ARRAYS:
			case NV4097_DRAW_INDEX_ARRAY:
			{
				// TODO: Check type
				break;
			}
			default:
			{
				if (draw_count) [[unlikely]]
				{
					if (m_register_properties[reg] & register_props::always_ignore) [[unlikely]]
					{
						// Always ignore
						command.reg = FIFO_DISABLED_COMMAND;
					}
					else
					{
						// Flush
						flush_cmd = (in_begin_end) ? deferred_primitive : 0u;
					}
				}
				else
				{
					// Nothing to do
					return NOTHING;
				}

				break;
			}
			}

			if (flush_cmd != ~0u)
			{
				num_collapsed += draw_count? (draw_count - 1) : 0;
				draw_count = 0;
				deferred_primitive = flush_cmd;

				return in_begin_end ? EMIT_BARRIER : EMIT_END;
			}

			return NOTHING;
		}
	}

	void thread::run_FIFO()
	{
		// RSXReplay.h. Read once.
		static const bool s_replay = rsx::replay::read_switch();

		// Explicitly empty rather than default-initialised. read() can return without assigning:
		// when a packet is still in flight it forwards to read_unsafe, which bails out leaving
		// `data` untouched if the producer has not written the next word yet. The reg was then
		// read uninitialised -- in practice whatever the previous iteration left in the same
		// stack slot, so a stale command could be re-executed instead of the ring reading empty.
		FIFO::register_pair command{FIFO::FIFO_EMPTY, 0};

		// The RSX waited at a JUMP for PUT to move, and PUT has moved: the guest may have written over
		// the JUMP since (RSXParkedJump.h)
		if (rsx::rr7_probe::g_on) [[unlikely]]
		{
			rsx::rr7_probe::step(this);
		}

		if (rsx::parked_jump::take_late(this)) [[unlikely]]
		{
			return;
		}

		if (rsx::rr7_probe::g_on && rsx::rr7_probe::rescue(this)) [[unlikely]]
		{
			return;
		}

		fifo_ctrl->read(command);
		const auto cmd = command.reg;

		if (cmd & (0xffff0000 | RSX_METHOD_NON_METHOD_CMD_MASK)) [[unlikely]]
		{
			// Check for special FIFO commands
			switch (cmd)
			{
			case FIFO::FIFO_NOP:
			{
				if (performance_counters.state == FIFO::state::running)
				{
					performance_counters.FIFO_idle_timestamp = get_system_time();
					performance_counters.state = FIFO::state::nop;
				}

				// Going idle: publish GET now rather than carrying up to seven packets of
				// lag into a period where the producer may be waiting on ring space.
				fifo_ctrl->sync_get_force();
				return;
			}
			case FIFO::FIFO_EMPTY:
			{
				// Publish GET before going idle.
				//
				// GET is published on a bounded lag -- every eighth packet -- to keep a
				// cross-cluster coherence miss off the per-packet path. That is only safe while
				// something is still coming to flush it. Draining the ring is precisely when
				// nothing is: the guest reads GET to see how far we have consumed, and with up
				// to seven packets of lag frozen into it and no further packets to publish, it
				// waits forever for progress that was made and never announced.
				//
				// Presents as a boot that hangs with the RSX perfectly healthy and idle, every
				// guest thread in a legitimate wait, and sys_timer_usleep climbing -- and only
				// when the packet count is not a multiple of eight as the ring drains, which is
				// why it is game- and timing-dependent rather than reliable.
				fifo_ctrl->sync_get_force();

				// Waiting at PUT: note the command there if it is a JUMP, in case the guest writes
				// over it once PUT has moved past (RSXParkedJump.h). Noted on every pass while PUT
				// still points at it, and never after PUT moves, so the note is what stood there
				// when PUT moved.
				if (const u32 pos = fifo_ctrl->get_pos(); !fifo_ctrl->get_remaining_args_count() && (ctrl->put & ~3u) == pos)
				{
					if (const u32 at = fifo_ctrl->translate_address(pos); at != umax)
					{
						rsx::parked_jump::note(pos, vm::read32(at), rsx::parked_jump::source::empty_fifo);
					}
				}

				// Spin budget for the idle wait below. Reset whenever a fresh idle period starts, so
				// each drain gets its own short hot window before parking.
				static thread_local u32 s_fifo_idle_spins = 0;

				if (performance_counters.state == FIFO::state::running)
				{
					performance_counters.FIFO_idle_timestamp = get_system_time();
					performance_counters.state = FIFO::state::empty;
					s_fifo_idle_spins = 0;
				}
				else
				{
					// Yield, without backing off to a sleep.
					//
					// A 50us sleep was added here when the RSX thread was measured spending 66%
					// of its cycles in sched_yield while the machine was starved for cores: the
					// affinity mask confined six SPU threads to four cores, and the reservation
					// path serialised everything behind a global lock, so a spinning RSX was
					// taking a core from threads that needed it.
					//
					// Neither of those is true any more, and the trade inverted with them.
					// Measured after both were fixed: 34% of eight cores busy, two to four
					// threads runnable, five idle. Nothing is waiting for the core this would
					// give back, and the RSX sits on the frame's dependency chain, so sleeping
					// only delays the moment it notices the guest has produced work.
					//
					// Charged to idle, because that is what it is. This yield sits inside the
					// fifo_decode scope, and fifo_decode is the enclosing scope of the whole run
					// loop, so without this the time the RSX spends waiting on an empty ring is
					// reported as decode work. That reads as a saturated RSX -- Idle 0.003 ms
					// against FIFO decode 20.4 ms -- while a native profile of the same thread
					// put 34% of its cycles in sched_yield and its kernel path. The bucket
					// report and the profiler disagreed, and the bucket report was wrong.
					//
					// It has now caused two wrong conclusions in one session: once reading a
					// starving RSX as CPU-bound decode, and once reading a thread stuck in an
					// occlusion query wait as the same thing.
					// UPDATE: the yield is now itself the problem, and it is measured. A native
					// profile of Arkham City gameplay put ~11% of TOTAL process CPU in sched_yield
					// reached from here -- 93% of the RSX thread's kernel time, and its single largest
					// cost. sched_yield is close to the worst available wait on this device: it is a
					// syscall, it forces a scheduler pass, and with ~14 hot threads over 8 cores it is
					// usually rescheduled immediately -- so it burns a core one of the five SPU threads
					// actually wants, while doing nothing to notice the guest sooner.
					//
					// A short hot spin first, so a PUT that lands within microseconds is still caught
					// without paying any wake latency; only sustained idle parks. WFE costs no syscall
					// and the architected event stream bounds the park to tens of microseconds, so the
					// RSX still sits on the frame's dependency chain rather than sleeping through work.
					//
					// The pre-spin is not optional: an earlier Android fork parked bare here (e31ef44ef) and
					// had to walk it back (832c23078) when the wake latency cost frametime smoothness.
					//
					// Work the backend is holding for the GPU rather than the guest is checked first:
					// an idle RSX otherwise looks only every 64 passes, which at the event stream's
					// pace is several milliseconds.
					m_renderer->on_fifo_idle();

					RSX_PROF_SCOPE(idle_fifo);

#if defined(ARCH_ARM64)
#if (defined(__APPLE__) && TARGET_OS_IPHONE) || defined(__ANDROID__)
					// A WFE park counts as running, so iOS keeps this thread on a fast core, and a sleep gives the core back.
					// Android: the event-stream park kept rsx::thread at ~95% of a core in The Last of Us while 97% of its
					// loop was this wait. Only an idle that has already lasted 1 ms sleeps there (between frames, or a game
					// that feeds the RSX slowly), so a PUT inside a busy frame is still caught by the WFE park below.
#if defined(__ANDROID__)
					constexpr u64 default_wfe_window_us = 1000;
#else
					constexpr u64 default_wfe_window_us = 30;
#endif
					constexpr std::chrono::microseconds block_sleep{50};

					if (s_fifo_idle_spins >= 8 && get_system_time() - performance_counters.FIFO_idle_timestamp >= default_wfe_window_us)
					{
						std::this_thread::sleep_for(block_sleep);
						return;
					}

#endif
					if (s_fifo_idle_spins < 8)
					{
						s_fifo_idle_spins++;
						utils::pause();
					}
					else if (utils::has_wfe_event_stream())
					{
						// Idle at PUT: park on PUT's cache line, so the guest's next PUT write wakes
						// the RSX at once rather than at the next event-stream tick. That narrows the
						// moment in which a guest that moved PUT past a JUMP here can write over it
						// before it runs (RSXParkedJump.h). Oryon returns from the armed wait at once,
						// where it would spin: seen as returns with PUT unchanged that never park, and
						// the plain park used from then on.
						static thread_local bool s_park_on_put = true;
						static thread_local u32 s_unparked = 0;
						const be_t<u32> put_seen = ctrl->put.load();

						if (s_park_on_put && (static_cast<u32>(put_seen) & ~3u) == fifo_ctrl->get_pos() && !fifo_ctrl->get_remaining_args_count())
						{
							const u64 parked_at = get_system_time();
							utils::spin_on_cacheline_once(ctrl->put, put_seen, 100);

							if (get_system_time() - parked_at < 2 && ctrl->put.load() == put_seen)
							{
								if (++s_unparked >= 64)
								{
									s_park_on_put = false;
									rsx_log.notice("FIFO: waiting on PUT's cache line does not park on this CPU; the idle FIFO parks until the event-stream tick instead.");
								}
							}
							else
							{
								s_unparked = 0;
							}
						}
						else
						{
							utils::wait_for_event();
						}
					}
					else
					{
						// Without the event stream a monitor-less WFE has no bounded
						// wake, so a park here could sleep through the guest's PUT
						// advance until an unrelated interrupt. Yield instead - the
						// pre-WFE behavior of this path.
						std::this_thread::yield();
					}
#else
					std::this_thread::yield();
#endif
				}

				return;
			}
			case FIFO::FIFO_BUSY:
			{
				// Do something else. Same reasoning as the empty case: this leaves the consume
				// loop, so GET goes out rather than sitting behind the lag counter.
				fifo_ctrl->sync_get_force();
				return;
			}
			case FIFO::FIFO_ERROR:
			{
				// Not a command where a JUMP stood while the RSX waited there for PUT to move: the
				// guest wrote over a JUMP the hardware had already taken. Take it (RSXParkedJump.h).
				if (const auto [jump, from] = rsx::parked_jump::take(fifo_ctrl->get_pos()); jump)
				{
					const bool old_jump = (jump & RSX_METHOD_OLD_JUMP_CMD_MASK) == RSX_METHOD_OLD_JUMP_CMD;
					const u32 offs = jump & (old_jump ? RSX_METHOD_OLD_JUMP_OFFSET_MASK : RSX_METHOD_NEW_JUMP_OFFSET_MASK);

					// Powers of two: Ridge Racer 7 can do this at every change of scene
					static atomic_t<u32> s_taken = 0;

					if (const u32 n = ++s_taken; (n & (n - 1)) == 0)
					{
						rsx_log.warning("FIFO: the guest wrote over the JUMP at 0x%x after moving PUT past it (0x%08x is there now). Running the JUMP that stood there (0x%08x, to 0x%x), as the hardware had. Noted while %s. (%u times)",
							fifo_ctrl->get_pos(), get_fifo_cmd(), jump, offs,
							from == rsx::parked_jump::source::semaphore ? "a semaphore acquire before it waited" : "the FIFO was empty at it", n);
					}

					last_known_code_start = offs;
					fifo_ctrl->set_get(offs, jump);
					return;
				}

				rsx_log.error("FIFO error: possible desync event (last cmd = 0x%x)", get_fifo_cmd());
				rsx::rr7_probe::on_error(this, get_fifo_cmd());
				recover_fifo();
				return;
			}
			}

			// Flow control: whatever JUMP the RSX waited at has been taken or left behind
			rsx::parked_jump::clear();

			// Check for flow control
			if (bit_set<2> jump_type; jump_type
				.set_unsafe(0, (cmd & RSX_METHOD_OLD_JUMP_CMD_MASK) == RSX_METHOD_OLD_JUMP_CMD)
				.set_unsafe(1, (cmd & RSX_METHOD_NEW_JUMP_CMD_MASK) == RSX_METHOD_NEW_JUMP_CMD)
				.any())
			{
				const u32 offs = cmd & (jump_type.test_unsafe(0) ? RSX_METHOD_OLD_JUMP_OFFSET_MASK : RSX_METHOD_NEW_JUMP_OFFSET_MASK);
				if (offs == fifo_ctrl->get_pos())
				{
					//Jump to self. Often preceded by NOP
					if (performance_counters.state == FIFO::state::running)
					{
						performance_counters.FIFO_idle_timestamp = get_system_time();
						sync_point_request.release(true);
					}

					performance_counters.state = FIFO::state::spinning;
				}
				else
				{
					last_known_code_start = offs;
				}

				//rsx_log.warning("rsx jump(0x%x) #addr=0x%x, cmd=0x%x, get=0x%x, put=0x%x", offs, m_ioAddress + get, cmd, get, put);
				fifo_ctrl->set_get(offs, cmd);
				return;
			}
			if ((cmd & RSX_METHOD_CALL_CMD_MASK) == RSX_METHOD_CALL_CMD)
			{
				if (fifo_ret_addr != RSX_CALL_STACK_EMPTY)
				{
					// Only one layer is allowed in the call stack.
					rsx_log.error("FIFO: CALL found inside a subroutine (last cmd = 0x%x)", get_fifo_cmd());
					recover_fifo();
					return;
				}

				const u32 offs = cmd & RSX_METHOD_CALL_OFFSET_MASK;
				fifo_ret_addr = fifo_ctrl->get_pos() + 4;
				fifo_ctrl->set_get(offs);
				last_known_code_start = offs;
				return;
			}
			if ((cmd & RSX_METHOD_RETURN_MASK) == RSX_METHOD_RETURN_CMD)
			{
				if (fifo_ret_addr == RSX_CALL_STACK_EMPTY)
				{
					rsx_log.error("FIFO: RET found without corresponding CALL (last cmd = 0x%x)", get_fifo_cmd());
					recover_fifo();
					return;
				}

				// Optimize returning to another CALL
				if ((ctrl->put & ~3) != fifo_ret_addr)
				{
					if (u32 addr = fifo_ctrl->translate_address(fifo_ret_addr); addr != umax)
					{
						const u32 cmd0 = vm::read32(addr);

						// Check for missing step flags, in case the user is single-stepping in the debugger
						if ((cmd0 & RSX_METHOD_CALL_CMD_MASK) == RSX_METHOD_CALL_CMD && cpu_flag::dbg_step - state)
						{
							fifo_ctrl->set_get(cmd0 & RSX_METHOD_CALL_OFFSET_MASK);
							last_known_code_start = ctrl->get;
							fifo_ret_addr += 4;
							return;
						}
					}
				}

				fifo_ctrl->set_get(std::exchange(fifo_ret_addr, RSX_CALL_STACK_EMPTY));
				last_known_code_start = fifo_ctrl->get_pos();
				return;
			}

			// If we reached here, this is likely an error
			fmt::throw_exception("Unexpected command 0x%x (last cmd: 0x%x)", cmd, fifo_ctrl->last_cmd());
		}

		if (const auto state = performance_counters.state;
			state != FIFO::state::running)
		{
			performance_counters.state = FIFO::state::running;

			// Hack: Delay FIFO wake-up according to setting
			// NOTE: The typical spin setup is a NOP followed by a jump-to-self
			// NOTE: There is a small delay when the jump address is dynamically edited by cell
			if (state != FIFO::state::nop)
			{
				fifo_wake_delay();
			}

			// Update performance counters with time spent in idle mode
			performance_counters.idle_time += (get_system_time() - performance_counters.FIFO_idle_timestamp);
		}

		do
		{
			if (capture_current_frame) [[unlikely]]
			{
				const u32 reg = (command.reg & 0xfffc) >> 2;
				const u32 value = command.value;

				frame_debug.command_queue.emplace_back(reg, value);

				if (!(reg == NV406E_SET_REFERENCE || reg == NV406E_SEMAPHORE_RELEASE || reg == NV406E_SEMAPHORE_ACQUIRE))
				{
					// todo: handle nv406e methods better?, do we care about call/jumps?
					rsx::frame_capture_data::replay_command replay_cmd;
					replay_cmd.rsx_command = std::make_pair((reg << 2) | (1u << 18), value);

					auto& commands = frame_capture.replay_commands;
					commands.push_back(replay_cmd);

					switch (reg)
					{
					case NV3089_IMAGE_IN:
						capture::capture_image_in(this, commands.back());
						break;
					case NV0039_BUFFER_NOTIFY:
						capture::capture_buffer_notify(this, commands.back());
						break;
					default:
					{
						static constexpr std::array<std::pair<u32, u32>, 3> ranges
						{{
							{NV308A_COLOR, 0x700},
							{NV4097_SET_TRANSFORM_PROGRAM, 32},
							{NV4097_SET_TRANSFORM_CONSTANT, 32}
						}};

						// Use legacy logic - enqueue leading command with count
						// Then enqueue each command arg alone with a no-op command
						for (const auto& range : ranges)
						{
							if (reg >= range.first && reg < range.first + range.second)
							{
								const u32 remaining = std::min<u32>(fifo_ctrl->get_remaining_args_count() + 1,
									(fifo_ctrl->last_cmd() & RSX_METHOD_NON_INCREMENT_CMD_MASK) ? -1 : (range.first + range.second) - reg);

								commands.back().rsx_command.first = (fifo_ctrl->last_cmd() & RSX_METHOD_NON_INCREMENT_CMD_MASK) | (reg << 2) | (remaining << 18);

								for (u32 i = 1; i < remaining && fifo_ctrl->get_pos() + i * 4 != (ctrl->put & ~3); i++)
								{
									replay_cmd.rsx_command = std::make_pair(0, vm::read32(fifo_ctrl->translate_address(fifo_ctrl->get_pos()) + (i * 4)));

									commands.push_back(replay_cmd);
								}

								break;
							}
						}

						break;
					}
					}
				}
			}

			if (m_flattener.is_enabled()) [[unlikely]]
			{
				switch(m_flattener.test(command))
				{
				case FIFO::NOTHING:
				{
					break;
				}
				case FIFO::EMIT_END:
				{
					// Emit end command to close existing scope
					AUDIT(m_ctx->in_begin_end);
					methods[NV4097_SET_BEGIN_END](m_ctx, NV4097_SET_BEGIN_END, 0);
					break;
				}
				case FIFO::EMIT_BARRIER:
				{
					AUDIT(m_ctx->in_begin_end);
					methods[NV4097_SET_BEGIN_END](m_ctx, NV4097_SET_BEGIN_END, 0);
					methods[NV4097_SET_BEGIN_END](m_ctx, NV4097_SET_BEGIN_END, m_flattener.get_primitive());
					break;
				}
				default:
				{
					fmt::throw_exception("Unreachable");
				}
				}

				if (command.reg == FIFO::FIFO_DISABLED_COMMAND)
				{
					// Optimized away
					continue;
				}
			}

			const u32 reg = (command.reg & 0xffff) >> 2;
			const u32 value = command.value;

			m_ctx->register_state->decode(reg, value);

			if (rsx::prof::enabled()) [[unlikely]]
			{
				// The sequential counter is what the per-method figure should divide by.
				// g_fifo_commands is incremented once per run_FIFO entry, which is a whole
				// packet, so it prices packets.
				rsx::prof::g_fifo_dispatches++;
				rsx::prof::g_method_counts[reg & (rsx::prof::method_slot_count - 1)]++;
			}

			const bool value_changed = m_ctx->register_state->latch != value;
			if (value_changed)
			{
				// Mark the decoded draw state that depends on this register. Applies to method registers too.
				m_ctx->draw_state.pending |= draw_state_signals[reg];
			}

			if (auto method = methods[reg])
			{
				{
					const u32 slot = rsx::prof::g_fifo_ring_pos++ % rsx::prof::fifo_ring_size;
					rsx::prof::g_fifo_ring[slot] = { reg, value };
				}

				if (s_replay && !value_changed)
				{
					// RSXReplay.h: the handler is proven to do nothing for a value equal to the latch
					if (const u8 skip = unchanged_write_skip[reg];
						skip && (skip == unchanged_write_skip_always ||
							!(m_ctx->textures.fragment_textures_volatile & (1u << (skip & 0xf)))))
					{
						continue;
					}
				}

				// Splits the handler bodies out of fifo_decode, which is the enclosing scope of
				// the whole loop and therefore holds both. Arkham City spends 38.5 ms a frame in
				// there at 164 ns a dispatch against Sonic's 45 ns on the same machinery, so the
				// difference is in what the handlers do, and nothing separates the two.
				//
				// This is the one per-dispatch scope in the profiler, and an earlier attempt at
				// one measured mostly itself. It is affordable here only because it wraps a
				// call: two counter reads against a handler body, not against a loop iteration.
				// Still costs a few percent of the bucket it splits -- read the split, not the
				// total.
				// Bills the same interval to this method's slot as well, so the handlers can be
				// ranked by cost rather than by how often they are called.
				::rsx::prof::method_scope method_prof_scope{
					static_cast<u32>(reg & (::rsx::prof::method_slot_count - 1)) };

				method(m_ctx, reg, value);

				// Relaxed: `again` is only set by this thread, by the handler just called.
				// The seq_cst default is an ldar on ARM64 for no benefit here.
				if (state.observe() & cpu_flag::again)
				{
					m_ctx->register_state->decode(reg, m_ctx->register_state->latch);
					break;
				}
			}
			else if (value_changed)
			{
				// Something changed, set signal flags if any specified
				m_ctx->graphics_state |= state_signals[reg];
			}
		}
		while (fifo_ctrl->read_unsafe(command));

		fifo_ctrl->sync_get();
	}
}
