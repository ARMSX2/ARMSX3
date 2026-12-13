#pragma once

#include "util/types.hpp"

#include <cstdlib>

// ARMSX3: RSX "template replay", on unless ARMSX3_RSX_REPLAY=0 (driver_env.txt); its log line needs ARMSX3_RSX_REPLAY_STATS=1.
//
// Most draws repeat the method sequence of an earlier draw with different values, and a good part
// of those values are the same ones the registers already hold. The register file is already the
// cache of the last decoded values (decode() leaves the previous one in the latch), and the core
// and backends already re-decode only the groups whose registers changed. What is still paid for
// a value that did not change:
//   1. the method handler call, for handlers that are proven to do nothing when the value equals
//      the latch (rsx::unchanged_write_skip, built next to the method table);
//   2. the per-draw Vulkan dynamic state calls, which are re-issued for every draw even when the
//      command buffer already holds the same values (VKDraw.cpp, set_extended_dynamic_state and
//      update_draw_state).
// Both are skipped only on an exact match; anything else takes the normal path.
//
// The counters are plain integers owned by the RSX thread and logged every few seconds.
namespace rsx::replay
{
	// Read the environment on first use, after driver_env.txt has been applied. Callers cache the
	// result in a function-local static so the hot paths do not re-read it.
	inline bool read_switch()
	{
		// On unless ARMSX3_RSX_REPLAY=0
		const char* v = std::getenv("ARMSX3_RSX_REPLAY");
		return !(v && *v == '0');
	}

	// The per-command sequence hashing and the 5-second log line: ARMSX3_RSX_REPLAY_STATS=1 only
	inline bool read_stats_switch()
	{
		const char* v = std::getenv("ARMSX3_RSX_REPLAY_STATS");
		return v && *v == '1';
	}

	struct counters_t
	{
		u64 commands = 0;          // Methods dispatched through the FIFO loop
		u64 handler_calls = 0;     // Method handlers called
		u64 handler_skips = 0;     // Method handlers skipped: same value, handler proven to do nothing
		u64 draws = 0;             // SET_BEGIN_END(0)
		u64 template_hits = 0;     // Draws whose method sequence matched a recent draw's (diagnostic only)
		u64 template_misses = 0;
		u64 dyn_calls = 0;         // Vulkan dynamic state calls issued by the draw path
		u64 dyn_skips = 0;         // Vulkan dynamic state calls skipped: command buffer already holds the value
	};

	inline counters_t g_counters{};
}
