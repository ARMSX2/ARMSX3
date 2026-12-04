// SPDX-License-Identifier: GPL-2.0-only
// Set by the core's try_to_quit callback on a guest thread, read and cleared by the app's poll.
#pragma once

#include <atomic>

namespace armsx3::bridge
{
	inline std::atomic<bool> g_game_exit_requested{false};
}
