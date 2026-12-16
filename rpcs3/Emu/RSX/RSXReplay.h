#pragma once

#include "util/types.hpp"

#include <cstdlib>

// ARMSX3: RSX "template replay", on unless ARMSX3_RSX_REPLAY=0 (driver_env.txt).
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
}
