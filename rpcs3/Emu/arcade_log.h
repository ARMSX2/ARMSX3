#pragma once

// Namco System 357/369 arcade support: the setup steps worth seeing in a log (USB keys, the USB
// device list, the USIO board), on their own channel in the emulator log.
//
// Arcade support ported from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3), which kept these
// lines in a separate arcade_log.txt; ARMSX3 has one log, so they go there.

#include "Utilities/StrFmt.h"
#include "util/logs.hpp"

#include <mutex>
#include <set>
#include <string>
#include <string_view>

namespace arcade_log
{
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
