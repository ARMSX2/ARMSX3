// SPDX-License-Identifier: MIT
// Discord's Social SDK behind a plain C ABI, ported from Android's discord_bridge.cpp; the licence notice is in discord_bridge.h.

#include "discord_bridge.h"

#include <os/log.h>

#include <cstdlib>
#include <cstring>
#include <ctime>
#include <memory>
#include <optional>
#include <string>

// The wrapper's method bodies compile only where this is defined, in exactly one translation unit.
#define DISCORDPP_IMPLEMENTATION
#include <discordpp.h>

namespace
{
	constexpr uint64_t application_id = 1534624714989764829ULL;

	constexpr char field_sep = '\x1F';
	constexpr char record_sep = '\x1E';

	// The launcher icon in the repository, by URL: an asset key the portal lacks makes Discord reject the whole update.
	constexpr const char* logo_url =
		"https://raw.githubusercontent.com/ARMSX2/ARMSX3/master/android/armsx3-ui/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png";

	// A friend's client reads this back to tell the library from a game, as Android's does.
	constexpr const char* library_details = "In the library";

	struct activity_request
	{
		std::string serial;
		std::string title;
		std::string cover;
		bool show_game = true;
		int64_t started = 0;
	};

	// A sign-in is refreshed when it has less than this left, so a session never runs into the expiry.
	constexpr int64_t refresh_margin_seconds = 24 * 60 * 60;

	struct bridge_state
	{
		std::shared_ptr<discordpp::Client> client;
		// Bumped for every client, so a callback from a stopped one changes nothing.
		uint64_t generation = 0;
		int status = ARMSX3_DISCORD_DISCONNECTED;
		bool ready = false;
		std::string refresh_token;
		// One refresh per client after a rejected connect; a second rejection means signing in again.
		bool refreshed = false;
		// Tokens for the app to keep, taken once.
		std::string fresh_tokens;
		std::string error;
		// Replayed on every Ready, since a reconnect starts with no activity; nullopt with requested set means clear.
		bool requested = false;
		std::optional<activity_request> wanted;
	};

	bridge_state& state()
	{
		static bridge_state s;
		return s;
	}

	os_log_t log_handle()
	{
		static os_log_t handle = os_log_create("com.armsx3.ARMSX3", "Discord");
		return handle;
	}

	char* copy_out(const std::string& text)
	{
		char* out = static_cast<char*>(std::malloc(text.size() + 1));
		if (out)
		{
			std::memcpy(out, text.c_str(), text.size() + 1);
		}
		return out;
	}

	std::string from_c(const char* text)
	{
		return text ? std::string(text) : std::string();
	}

	// Ready is the only state where presence and relationships work, so Connected still reads as connecting.
	int bridge_status(discordpp::Client::Status status)
	{
		switch (status)
		{
		case discordpp::Client::Status::Disconnected:
		case discordpp::Client::Status::Disconnecting:
			return ARMSX3_DISCORD_DISCONNECTED;
		case discordpp::Client::Status::Connecting:
		case discordpp::Client::Status::Connected:
		case discordpp::Client::Status::Reconnecting:
		case discordpp::Client::Status::HttpWait:
			return ARMSX3_DISCORD_CONNECTING;
		case discordpp::Client::Status::Ready:
			return ARMSX3_DISCORD_CONNECTED;
		default:
			return ARMSX3_DISCORD_FAILED;
		}
	}

	// Discord hands back an avatar hash; accounts without one get a default keyed off the id.
	std::string avatar_url(uint64_t user_id, const std::optional<std::string>& hash)
	{
		if (hash && !hash->empty())
		{
			return "https://cdn.discordapp.com/avatars/" + std::to_string(user_id) + "/" + *hash + ".png?size=128";
		}
		return "https://cdn.discordapp.com/embed/avatars/" + std::to_string((user_id >> 22) % 6) + ".png";
	}

	void apply_activity(const activity_request& want)
	{
		bridge_state& s = state();

		discordpp::Activity activity{};
		activity.SetType(discordpp::ActivityTypes::Playing);
		activity.SetName("ARMSX3");

		if (!want.title.empty())
		{
			activity.SetDetails(want.title);
			// The member list then names the game instead of ARMSX3.
			if (want.show_game)
			{
				activity.SetStatusDisplayType(discordpp::StatusDisplayTypes::Details);
			}
			if (want.started > 0)
			{
				discordpp::ActivityTimestamps timestamps{};
				timestamps.SetStart(static_cast<uint64_t>(want.started) * 1000);
				activity.SetTimestamps(timestamps);
			}
		}
		else
		{
			activity.SetDetails(std::string(library_details));
		}

		// The caption carries the serial, which a friend's client reads back to find the cover.
		const std::string caption = !want.serial.empty() ? want.serial
			: (!want.title.empty() && !want.cover.empty()) ? want.title : std::string("ARMSX3");

		discordpp::ActivityAssets assets{};
		if (!want.cover.empty())
		{
			assets.SetLargeImage(want.cover);
			assets.SetLargeText(caption);
			assets.SetSmallImage(std::string(logo_url));
			assets.SetSmallText("ARMSX3");
		}
		else
		{
			assets.SetLargeImage(std::string(logo_url));
			assets.SetLargeText(caption);
		}
		activity.SetAssets(assets);

		s.client->UpdateRichPresence(activity, [](discordpp::ClientResult result)
		{
			if (!result.Successful())
			{
				os_log_error(log_handle(), "presence update failed: %{private}s", result.Error().c_str());
			}
		});
	}

	void apply_wanted()
	{
		bridge_state& s = state();
		if (!s.requested)
		{
			return;
		}
		if (s.wanted)
		{
			apply_activity(*s.wanted);
		}
		else
		{
			s.client->ClearRichPresence();
		}
	}

	bool current(uint64_t generation)
	{
		return state().client && state().generation == generation;
	}

	void keep_tokens(const std::string& access, const std::string& refresh, int32_t expires_in)
	{
		bridge_state& s = state();
		s.refresh_token = refresh;
		const int64_t expires_at = static_cast<int64_t>(std::time(nullptr)) + expires_in;
		s.fresh_tokens = access + field_sep + refresh + field_sep + std::to_string(expires_at);
	}

	void connect_with(const std::string& access)
	{
		const uint64_t generation = state().generation;
		state().client->UpdateToken(discordpp::AuthorizationTokenType::Bearer, access, [generation](discordpp::ClientResult result)
		{
			if (!current(generation))
			{
				return;
			}
			if (result.Successful())
			{
				state().client->Connect();
			}
			else
			{
				state().error = "token expired";
			}
		});
	}

	// Without a refresh token, or when Discord refuses it, the user has to sign in again.
	void refresh_and_connect()
	{
		bridge_state& s = state();
		if (s.refresh_token.empty())
		{
			s.error = "token expired";
			return;
		}
		s.refreshed = true;
		const uint64_t generation = s.generation;
		s.client->RefreshToken(application_id, s.refresh_token,
			[generation](discordpp::ClientResult result, std::string access, std::string refresh, discordpp::AuthorizationTokenType, int32_t expires_in, std::string)
		{
			if (!current(generation))
			{
				return;
			}
			if (!result.Successful())
			{
				os_log_error(log_handle(), "refresh failed: %{private}s", result.Error().c_str());
				// Only Discord refusing the refresh token ends the sign-in; without a network the app tries again later.
				const bool refused = result.Type() == discordpp::ErrorType::HTTPError && !result.Retryable();
				state().error = refused ? "token expired" : "refresh failed";
				return;
			}
			keep_tokens(access, refresh, expires_in);
			connect_with(access);
		});
	}
}

extern "C" {

void armsx3_discord_start(const char* access_token, const char* refresh_token, int64_t expires_at)
{
	bridge_state& s = state();
	if (s.client)
	{
		return;
	}

	s.client = std::make_shared<discordpp::Client>();
	s.generation++;
	s.client->SetApplicationId(application_id);
	s.error.clear();
	s.refresh_token = from_c(refresh_token);
	s.refreshed = false;
	const uint64_t generation = s.generation;

	s.client->SetStatusChangedCallback([generation](discordpp::Client::Status status, discordpp::Client::Error, int32_t code)
	{
		if (!current(generation))
		{
			return;
		}
		bridge_state& st = state();
		st.status = bridge_status(status);
		st.ready = status == discordpp::Client::Status::Ready;
		if (st.ready)
		{
			apply_wanted();
		}
		else if (status == discordpp::Client::Status::Disconnected && code != 0)
		{
			os_log_error(log_handle(), "disconnected (%d)", code);
			// An expired or revoked token surfaces here, not in UpdateToken.
			if (!st.refreshed)
			{
				refresh_and_connect();
			}
			else
			{
				st.error = "disconnected (" + std::to_string(code) + ")";
			}
		}
	});

	s.client->SetTokenExpirationCallback([generation]()
	{
		if (current(generation))
		{
			state().refreshed = false;
			refresh_and_connect();
		}
	});

	const std::string access = from_c(access_token);
	if (access.empty())
	{
		return;
	}
	if (!s.refresh_token.empty() && expires_at - static_cast<int64_t>(std::time(nullptr)) < refresh_margin_seconds)
	{
		refresh_and_connect();
	}
	else
	{
		connect_with(access);
	}
}

void armsx3_discord_authorize(void)
{
	bridge_state& s = state();
	if (!s.client)
	{
		return;
	}
	s.error.clear();
	const uint64_t generation = s.generation;

	// PKCE, so a second app claiming the scheme cannot redeem the code.
	auto verifier = s.client->CreateAuthorizationCodeVerifier();

	discordpp::AuthorizationArgs args{};
	args.SetClientId(application_id);
	args.SetScopes(discordpp::Client::GetDefaultPresenceScopes());
	args.SetCodeChallenge(verifier.Challenge());

	s.client->Authorize(args, [generation, verifier](discordpp::ClientResult result, std::string code, std::string redirect_uri)
	{
		if (!current(generation))
		{
			return;
		}
		if (!result.Successful())
		{
			state().error = result.Error();
			return;
		}
		state().client->GetToken(application_id, code, verifier.Verifier(), redirect_uri,
			[generation](discordpp::ClientResult token_result, std::string access, std::string refresh, discordpp::AuthorizationTokenType, int32_t expires_in, std::string)
		{
			if (!current(generation))
			{
				return;
			}
			if (!token_result.Successful())
			{
				state().error = token_result.Error();
				return;
			}
			state().refreshed = false;
			keep_tokens(access, refresh, expires_in);
			connect_with(access);
		});
	});
}

char* armsx3_discord_take_token(void)
{
	std::string out;
	out.swap(state().fresh_tokens);
	return copy_out(out);
}

int armsx3_discord_status(void)
{
	return state().status;
}

char* armsx3_discord_error(void)
{
	return copy_out(state().error);
}

void armsx3_discord_set_activity(const char* serial, const char* title, const char* cover, int show_game, int64_t started)
{
	bridge_state& s = state();
	s.wanted = activity_request{from_c(serial), from_c(title), from_c(cover), show_game != 0, started};
	s.requested = true;
	// Before Ready the request waits for the status callback, which replays it.
	if (s.client && s.ready)
	{
		apply_wanted();
	}
}

void armsx3_discord_clear_activity(void)
{
	bridge_state& s = state();
	s.wanted.reset();
	s.requested = true;
	if (s.client && s.ready)
	{
		apply_wanted();
	}
}

char* armsx3_discord_friends(void)
{
	bridge_state& s = state();
	if (!s.client || !s.ready)
	{
		return copy_out("");
	}

	std::string out;
	for (const auto& relationship : s.client->GetRelationships())
	{
		const auto user = relationship.User();
		if (!user)
		{
			continue;
		}
		// Only friends who are in ARMSX3 right now.
		const auto activity = user->GameActivity();
		if (!activity || activity->ApplicationId() != application_id)
		{
			continue;
		}
		if (!out.empty())
		{
			out += record_sep;
		}
		out += user->DisplayName();
		out += field_sep;
		out += activity->Details().value_or("");
		out += field_sep;
		out += activity->State().value_or("");
		out += field_sep;
		out += avatar_url(user->Id(), user->Avatar());
		out += field_sep;
		if (const auto assets = activity->Assets())
		{
			out += assets->LargeText().value_or("");
		}
	}
	return copy_out(out);
}

char* armsx3_discord_self(void)
{
	bridge_state& s = state();
	if (!s.client || !s.ready)
	{
		return copy_out("");
	}
	const auto me = s.client->GetCurrentUserV2();
	if (!me)
	{
		return copy_out("");
	}
	return copy_out(me->DisplayName() + field_sep + avatar_url(me->Id(), me->Avatar()));
}

void armsx3_discord_free(char* text)
{
	std::free(text);
}

void armsx3_discord_pump(void)
{
	discordpp::RunCallbacks();
}

void armsx3_discord_stop(void)
{
	bridge_state& s = state();
	if (!s.client)
	{
		return;
	}
	s.client->Disconnect();
	s.client.reset();
	s.ready = false;
	s.status = ARMSX3_DISCORD_DISCONNECTED;
	s.refresh_token.clear();
	s.fresh_tokens.clear();
	s.requested = false;
	s.wanted.reset();
}

}
