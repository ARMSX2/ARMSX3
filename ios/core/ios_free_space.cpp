// SPDX-License-Identifier: GPL-2.0-only
#include "ios_free_space.h"

#include <CoreFoundation/CoreFoundation.h>

#include <string.h>

uint64_t armsx3_important_free_bytes(const char* path, uint64_t statfs_free)
{
	if (!path)
	{
		return statfs_free;
	}

	uint64_t result = statfs_free;
	CFURLRef url = CFURLCreateFromFileSystemRepresentation(kCFAllocatorDefault, reinterpret_cast<const UInt8*>(path), static_cast<CFIndex>(strlen(path)), true);

	if (url)
	{
		CFTypeRef value = nullptr;
		int64_t capacity = 0;

		if (CFURLCopyResourcePropertyForKey(url, kCFURLVolumeAvailableCapacityForImportantUsageKey, &value, nullptr) && value)
		{
			if (CFGetTypeID(value) == CFNumberGetTypeID() && CFNumberGetValue(static_cast<CFNumberRef>(value), kCFNumberSInt64Type, &capacity) && capacity > 0 && static_cast<uint64_t>(capacity) > result)
			{
				result = static_cast<uint64_t>(capacity);
			}

			CFRelease(value);
		}

		CFRelease(url);
	}

	return result;
}
