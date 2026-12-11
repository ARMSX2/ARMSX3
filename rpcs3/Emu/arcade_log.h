#pragma once

// Namco System 357/369 arcade support: the setup steps worth seeing in a log (USB keys, the USB
// device list, the USIO board), on their own channel in the emulator log.
//
// Arcade support ported from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3), which kept these
// lines in a separate arcade_log.txt; ARMSX3 has one log, so they go there.

#include "Utilities/StrFmt.h"
#include "Utilities/StrUtil.h"
#include "util/logs.hpp"

#include <algorithm>
#include <array>
#include <mutex>
#include <set>
#include <string>
#include <string_view>

namespace arcade_log
{
	// The Namco System 357/369 games, by the title ID their folder is named after.
	inline constexpr std::array<std::string_view, 11> games
	{
		"DE4D00000", "DPSE00000", "RZST00000", "SZAKB0000", "T6AR00000", "T6BR00000",
		"TTT2A0000", "TTT2U0000", "DBZBR0000", "EXVSFB000", "TAIKOGRN0",
	};

	inline bool is_game(std::string_view title_id)
	{
		return std::find(games.begin(), games.end(), title_id) != games.end();
	}

	// The arcade game whose folder [path] is in, or empty.
	inline std::string_view game_in_path(std::string_view path)
	{
		const std::string p = fmt::replace_all(std::string(path), "\\", "/");
		for (std::string_view id : games)
		{
			if (p.find(fmt::format("/%s/", id)) != umax)
				return id;
		}
		return {};
	}

	inline logs::channel& channel()
	{
		static logs::channel ch("Arcade");
		return ch;
	}

	inline void write(std::string_view line)
	{
		channel().notice("%s", line);
	}

	// Each distinct line once per app run, for calls games repeat a lot.
	inline void write_once(const std::string& line)
	{
		static std::mutex once_mutex;
		static std::set<std::string> seen;
		{
			std::lock_guard lock(once_mutex);
			if (!seen.insert(line).second)
				return;
		}
		write(line);
	}
}
