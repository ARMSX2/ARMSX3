#pragma once

#include "util/types.hpp"
#include "util/atomic.hpp"
#include "util/logs.hpp"
#include "Emu/System.h"

// A per-call-site budget for syscalls that log at warning on every call and that a game is free
// to run in a loop.
//
// Logging is costly on Android, where the log is written to external storage, and some games
// do this every frame. Ridge Racer 7 creates an event queue, connects its SPU thread group to it,
// then disconnects and destroys it, 24 times a frame: five lines each time, 7,200 lines a second
// at warning, and a 270 MB log in six minutes of play.
//
// The first calls of each emulation session still log at warning. That is where they help: a
// game sets up its queues and ports at boot, and a wait that never ends gets traced back to
// them. After the budget the site logs at trace, and says so once. Keep this header out of
// anything the SPU recompiler units include, so it stays out of the SPU cache key.
namespace lv2_log
{
	struct warning_budget
	{
		static constexpr u32 limit = 128;

		atomic_t<u64> session = umax;
		atomic_t<u32> used = 0;

		// True while this call site may still log at warning in the current session
		bool take(const logs::channel& channel, const char* site)
		{
			const u64 id = static_cast<u64>(Emu.GetEmulationIdentifier());

			if (session.load() != id)
			{
				// Two threads can both see a new session here. The budget only has to be about right.
				session = id;
				used = 0;
			}

			const u32 n = used++;

			if (n == limit)
			{
				channel.notice("%s: logged %u times this session; further calls are logged at trace level only", site, limit);
			}

			return n < limit;
		}
	};
}
