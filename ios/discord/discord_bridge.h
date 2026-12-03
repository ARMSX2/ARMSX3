// SPDX-License-Identifier: MIT
// The C ABI of ARMSX3Discord.framework, which links Discord's Social SDK; the app only dlopens it, so it stays MIT.
//
// Copyright (c) 2026 ARMSX2 contributors
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
// documentation files (the "Software"), to deal in the Software without restriction, including without limitation
// the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and
// to permit persons to whom the Software is furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all copies or substantial portions
// of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
// WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
// COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
// OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Every call comes from the main thread, which also pumps. Returned strings are malloc'd; free them with armsx3_discord_free.

// Status values, Android's BridgeStatus numbers.
enum {
	ARMSX3_DISCORD_DISCONNECTED = 1,
	ARMSX3_DISCORD_CONNECTING = 3,
	ARMSX3_DISCORD_CONNECTED = 4,
	ARMSX3_DISCORD_FAILED = 5,
};

// A saved sign-in connects at once, refreshing first when it expires within a day; an empty access token only creates
// the client and waits for armsx3_discord_authorize. expires_at is Unix seconds.
void armsx3_discord_start(const char* access_token, const char* refresh_token, int64_t expires_at);
void armsx3_discord_authorize(void);
// Tokens a sign-in or a refresh just produced, once: access \x1F refresh \x1F expiry in Unix seconds; "" otherwise.
char* armsx3_discord_take_token(void);
int armsx3_discord_status(void);
// The last error, or "". A sign-in Discord no longer accepts, even after a refresh, reads "token expired".
char* armsx3_discord_error(void);
// An empty title is the library. started is the Unix time in seconds the game started, 0 for none.
void armsx3_discord_set_activity(const char* serial, const char* title, const char* cover, int show_game, int64_t started);
void armsx3_discord_clear_activity(void);
// Friends in ARMSX3: records split by \x1E, fields by \x1F (name, details, state, avatar URL, serial).
char* armsx3_discord_friends(void);
// The signed-in user: name \x1F avatar URL, or "" before Ready.
char* armsx3_discord_self(void);
void armsx3_discord_free(char* text);
void armsx3_discord_pump(void);
void armsx3_discord_stop(void);

#ifdef __cplusplus
}
#endif
