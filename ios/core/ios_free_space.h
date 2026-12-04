// SPDX-License-Identifier: GPL-2.0-only
// Free space for a write the user asked for, counting what iOS frees on demand.
#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// The larger of `statfs_free` and the volume's capacity for important usage, the figure Settings shows. statfs leaves
// out purgeable space, so a check on it alone can refuse a write the system would have made room for.
uint64_t armsx3_important_free_bytes(const char* path, uint64_t statfs_free);

#ifdef __cplusplus
}
#endif
