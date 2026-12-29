// SPDX-License-Identifier: GPL-2.0-only
// One title's config-database entry merged into the product override, which the core would otherwise never apply; standard library only.
#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <span>
#include <string>
#include <string_view>
#include <vector>

namespace armsx3::bridge::title_config
{
	// The serial comes from the title's own PARAM.SFO, so it is untrusted and checked before it is searched.
	inline bool valid_serial(std::string_view s)
	{
		if (s.size() != 9)
		{
			return false;
		}

		for (std::size_t i = 0; i < 9; i++)
		{
			const char c = s[i];
			if (i < 4 ? (c < 'A' || c > 'Z') : (c < '0' || c > '9'))
			{
				return false;
			}
		}

		return true;
	}

	namespace detail
	{
		inline void skip_ws(std::string_view s, std::size_t& p)
		{
			while (p < s.size() && (s[p] == ' ' || s[p] == '\t' || s[p] == '\n' || s[p] == '\r'))
			{
				p++;
			}
		}

		inline void put_utf8(std::string& out, std::uint32_t cp)
		{
			if (cp < 0x80)
			{
				out += static_cast<char>(cp);
			}
			else if (cp < 0x800)
			{
				out += static_cast<char>(0xC0 | (cp >> 6));
				out += static_cast<char>(0x80 | (cp & 0x3F));
			}
			else if (cp < 0x10000)
			{
				out += static_cast<char>(0xE0 | (cp >> 12));
				out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F));
				out += static_cast<char>(0x80 | (cp & 0x3F));
			}
			else
			{
				out += static_cast<char>(0xF0 | (cp >> 18));
				out += static_cast<char>(0x80 | ((cp >> 12) & 0x3F));
				out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F));
				out += static_cast<char>(0x80 | (cp & 0x3F));
			}
		}

		inline bool hex4(std::string_view s, std::size_t p, std::uint32_t& v)
		{
			if (p + 4 > s.size())
			{
				return false;
			}

			v = 0;
			for (std::size_t i = p; i < p + 4; i++)
			{
				const char c = s[i];
				v <<= 4;
				if (c >= '0' && c <= '9') v |= static_cast<std::uint32_t>(c - '0');
				else if (c >= 'a' && c <= 'f') v |= static_cast<std::uint32_t>(c - 'a' + 10);
				else if (c >= 'A' && c <= 'F') v |= static_cast<std::uint32_t>(c - 'A' + 10);
				else return false;
			}

			return true;
		}

		// On success p is just past the closing quote.
		inline bool read_string(std::string_view s, std::size_t& p, std::string& out)
		{
			if (p >= s.size() || s[p] != '"')
			{
				return false;
			}

			out.clear();
			for (p++; p < s.size(); p++)
			{
				const char c = s[p];
				if (c == '"')
				{
					p++;
					return true;
				}

				if (c != '\\')
				{
					out += c;
					continue;
				}

				if (++p >= s.size())
				{
					return false;
				}

				switch (s[p])
				{
				case '"': out += '"'; break;
				case '\\': out += '\\'; break;
				case '/': out += '/'; break;
				case 'b': out += '\b'; break;
				case 'f': out += '\f'; break;
				case 'n': out += '\n'; break;
				case 'r': out += '\r'; break;
				case 't': out += '\t'; break;
				case 'u':
				{
					std::uint32_t cp = 0;
					if (!hex4(s, p + 1, cp))
					{
						return false;
					}
					p += 4;

					if (cp >= 0xD800 && cp <= 0xDBFF)
					{
						std::uint32_t lo = 0;
						if (p + 2 >= s.size() || s[p + 1] != '\\' || s[p + 2] != 'u' || !hex4(s, p + 3, lo) || lo < 0xDC00 || lo > 0xDFFF)
						{
							return false;
						}
						p += 6;
						cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
					}

					put_utf8(out, cp);
					break;
				}
				default: return false;
				}
			}

			return false;
		}
	}

	// A serial matches only as a key followed by `:` and `{`, so a serial quoted in another title's text cannot match.
	inline std::string lookup(std::string_view db, std::string_view serial)
	{
		if (!valid_serial(serial))
		{
			return {};
		}

		const std::string needle = '"' + std::string(serial) + '"';

		for (std::size_t at = db.find(needle); at != std::string_view::npos; at = db.find(needle, at + 1))
		{
			if (at > 0 && db[at - 1] == '\\')
			{
				continue;
			}

			std::size_t p = at + needle.size();
			detail::skip_ws(db, p);
			if (p >= db.size() || db[p] != ':')
			{
				continue;
			}
			p++;
			detail::skip_ws(db, p);
			if (p >= db.size() || db[p] != '{')
			{
				continue;
			}
			p++;

			std::string key, value;
			while (true)
			{
				detail::skip_ws(db, p);
				if (!detail::read_string(db, p, key))
				{
					return {};
				}
				detail::skip_ws(db, p);
				if (p >= db.size() || db[p] != ':')
				{
					return {};
				}
				p++;
				detail::skip_ws(db, p);
				if (!detail::read_string(db, p, value))
				{
					return {};
				}
				if (key == "config")
				{
					return value;
				}
				detail::skip_ws(db, p);
				if (p >= db.size() || db[p] != ',')
				{
					return {};
				}
				p++;
			}
		}

		return {};
	}

	struct item
	{
		enum class kind { scalar, list, block } k = kind::scalar;
		std::string key;
		std::string value;                // kind::scalar
		std::vector<std::string> entries; // kind::list
		std::vector<item> children;       // kind::block
	};

	namespace detail
	{
		struct line
		{
			std::size_t indent;
			std::string body;
		};

		inline bool split_lines(std::string_view text, std::vector<line>& out)
		{
			std::size_t p = 0;
			while (p <= text.size())
			{
				std::size_t e = text.find('\n', p);
				if (e == std::string_view::npos)
				{
					e = text.size();
				}

				std::string_view l = text.substr(p, e - p);
				if (!l.empty() && l.back() == '\r')
				{
					l.remove_suffix(1);
				}

				std::size_t indent = 0;
				while (indent < l.size() && l[indent] == ' ')
				{
					indent++;
				}

				std::string_view body = l.substr(indent);
				while (!body.empty() && body.back() == ' ')
				{
					body.remove_suffix(1);
				}

				if (!body.empty())
				{
					// Refusing everything outside the subset keeps a misread entry from being half-applied.
					if (body.find('\t') != std::string_view::npos || body[0] == '#' || body[0] == '{' || body[0] == '[' ||
						body[0] == '&' || body[0] == '*' || body[0] == '!' || body[0] == '|' || body[0] == '>' || body == "-")
					{
						return false;
					}

					out.push_back({indent, std::string(body)});
				}

				if (e == text.size())
				{
					break;
				}
				p = e + 1;
			}

			return true;
		}

		inline bool parse_items(const std::vector<line>& ls, std::size_t& i, long parent_indent, std::vector<item>& out)
		{
			long indent = -1;

			while (i < ls.size() && static_cast<long>(ls[i].indent) > parent_indent)
			{
				const line& l = ls[i];
				if (indent < 0)
				{
					indent = static_cast<long>(l.indent);
				}

				if (static_cast<long>(l.indent) != indent || l.body.rfind("- ", 0) == 0)
				{
					return false;
				}

				item it;
				const std::size_t colon = l.body.find(": ");

				if (colon == std::string::npos && l.body.back() == ':')
				{
					it.key = l.body.substr(0, l.body.size() - 1);
					i++;

					if (i < ls.size() && static_cast<long>(ls[i].indent) > indent && ls[i].body.rfind("- ", 0) == 0)
					{
						it.k = item::kind::list;
						const std::size_t list_indent = ls[i].indent;
						while (i < ls.size() && ls[i].indent == list_indent && ls[i].body.rfind("- ", 0) == 0)
						{
							it.entries.push_back(ls[i].body.substr(2));
							i++;
						}
					}
					else
					{
						it.k = item::kind::block;
						if (!parse_items(ls, i, indent, it.children) || it.children.empty())
						{
							return false;
						}
					}
				}
				else if (colon != std::string::npos && colon > 0 && l.body.find(": ", colon + 2) == std::string::npos)
				{
					it.key = l.body.substr(0, colon);
					it.value = l.body.substr(colon + 2);
					i++;
				}
				else
				{
					return false;
				}

				if (it.key.empty() || it.key.find(':') != std::string::npos)
				{
					return false;
				}

				out.push_back(std::move(it));
			}

			return true;
		}

		inline item* find(std::vector<item>& items, const std::string& key)
		{
			for (item& it : items)
			{
				if (it.key == key)
				{
					return &it;
				}
			}

			return nullptr;
		}

		inline void emit(const std::vector<item>& items, std::size_t depth, std::string& out)
		{
			const std::string pad(depth * 2, ' ');
			for (const item& it : items)
			{
				switch (it.k)
				{
				case item::kind::scalar:
					out += pad + it.key + ": " + it.value + "\n";
					break;
				case item::kind::list:
					out += pad + it.key + ":\n";
					for (const std::string& e : it.entries)
					{
						out += pad + "  - " + e + "\n";
					}
					break;
				case item::kind::block:
					out += pad + it.key + ":\n";
					emit(it.children, depth + 1, out);
					break;
				}
			}
		}
	}

	inline bool parse(std::string_view text, std::vector<item>& out)
	{
		std::vector<detail::line> ls;
		std::size_t i = 0;
		return detail::split_lines(text, ls) && detail::parse_items(ls, i, -1, out) && i == ls.size();
	}

	inline std::string emit(const std::vector<item>& items)
	{
		std::string out;
		detail::emit(items, 0, out);
		return out;
	}

	// Answered from the core's own config tree, so a key it lacks or a value it would refuse never reaches the override.
	using accepts_fn = std::function<bool(const std::vector<std::string>& path, const item& leaf)>;

	// Ported from the Android app's deny lists; both measurements are Android's, not an iPhone's.
	inline bool denied_on_ios(const item& leaf)
	{
		if (leaf.key == "Max SPURS Threads")
		{
			return true;
		}
		return leaf.key == "Frame limit" && leaf.k == item::kind::scalar && (leaf.value == "Off" || leaf.value == "Infinite");
	}

	namespace detail
	{
		inline void merge_into(std::vector<item>& into, const std::vector<item>& from, const accepts_fn& accepts,
			std::vector<std::string>& path, std::size_t& added)
		{
			for (const item& f : from)
			{
				path.push_back(f.key);
				item* existing = find(into, f.key);

				if (f.k == item::kind::block)
				{
					if (existing == nullptr)
					{
						item fresh;
						fresh.k = item::kind::block;
						fresh.key = f.key;
						merge_into(fresh.children, f.children, accepts, path, added);
						if (!fresh.children.empty())
						{
							into.push_back(std::move(fresh));
						}
					}
					else if (existing->k == item::kind::block)
					{
						merge_into(existing->children, f.children, accepts, path, added);
					}
				}
				else if (existing == nullptr && !denied_on_ios(f) && accepts(path, f))
				{
					// The product wins: a key it already sets never reaches this branch.
					into.push_back(f);
					added++;
				}

				path.pop_back();
			}
		}
	}

	namespace detail
	{
		inline void leaf_paths(const std::vector<item>& items, const std::string& prefix, std::vector<std::string>& out)
		{
			for (const item& it : items)
			{
				const std::string path = prefix.empty() ? it.key : prefix + "@@" + it.key;
				if (it.k == item::kind::block)
				{
					leaf_paths(it.children, path, out);
				}
				else
				{
					out.push_back(path);
				}
			}
		}
	}

	// Each entry goes through the boot's own subset parse, so an entry this file cannot read contributes nothing.
	inline std::vector<std::string> fix_paths(std::string_view db)
	{
		std::vector<std::string> out;
		constexpr std::string_view needle = "\"config\"";
		for (std::size_t at = db.find(needle); at != std::string_view::npos; at = db.find(needle, at + 1))
		{
			if (at > 0 && db[at - 1] == '\\')
			{
				continue;
			}

			std::size_t p = at + needle.size();
			detail::skip_ws(db, p);
			if (p >= db.size() || db[p] != ':')
			{
				continue;
			}
			p++;
			detail::skip_ws(db, p);

			std::string text;
			std::vector<item> items;
			if (!detail::read_string(db, p, text))
			{
				continue;
			}
			if (!parse(text, items))
			{
				continue;
			}
			detail::leaf_paths(items, {}, out);
		}

		std::sort(out.begin(), out.end());
		out.erase(std::unique(out.begin(), out.end()), out.end());
		return out;
	}

	struct merged
	{
		std::string text;   // the override to boot with; the product text unchanged when added == 0
		std::size_t added = 0;
	};

	// On any parse failure, or with nothing accepted, the product text comes back byte-identical and `added` is 0.
	inline merged merge(std::string_view product, std::string_view entry, const accepts_fn& accepts)
	{
		merged result{std::string(product), 0};

		std::vector<item> base, extra;
		if (entry.empty() || !parse(product, base) || !parse(entry, extra))
		{
			return result;
		}

		std::vector<std::string> path;
		detail::merge_into(base, extra, accepts, path, result.added);

		if (result.added != 0)
		{
			result.text = emit(base);
		}

		return result;
	}

	// Ported from the Android app's LOCAL_OVERRIDES and applied whether or not the database was fetched; tests hold it equal to Android's.
	struct local_override
	{
		std::string_view serial;
		std::string_view config;
	};

	inline constexpr local_override local_overrides[] = {
		// PS3 Native is the only limit mode that honours the game's vsync flip mode, so battles stop running at double speed.
		{"BLUS31172", "Video:\n  Frame limit: PS3 Native\n"},
		{"BLES01864", "Video:\n  Frame limit: PS3 Native\n"},
		{"BLAS50687", "Video:\n  Frame limit: PS3 Native\n"},
		{"BLAS50653", "Video:\n  Frame limit: PS3 Native\n"},
		// Daytona USA (GitHub #410): flicker with the vertex cache on, or at 720x576.
		{"NPUB30493", "Video:\n  Resolution: 1280x720\n  Frame limit: PS3 Native\n  Disable Vertex Cache: true\n"},
		{"NPEB00630", "Video:\n  Resolution: 1280x720\n  Frame limit: PS3 Native\n  Disable Vertex Cache: true\n"},

		// Battles hold 60 here; tied to the bundled "Field at 30 fps with a 60 fps limit" patch.
		{"BLUS30903", "Video:\n  Frame limit: 60\n"},

		// At Low a battle draws black frames.
		{"BLUS31519", "Video:\n  Shader Precision: High\n"},
		{"BLES02136", "Video:\n  Shader Precision: High\n"},
		{"BLJS10257", "Video:\n  Shader Precision: High\n"},

		// Carried for parity: on iOS the product file sets the decoders and wins over every layer.
		{"NPUA80930", "Core:\n  PPU Decoder: Recompiler (LLVM)\n"},

		// Carried for parity, like the row above.
		{"NPUB31590", "Core:\n  PPU Decoder: Recompiler (LLVM)\n"},

		// Tied to the bundled "Disable MLAA" patch; SPU threads at Auto avoid a prologue freeze that a cap exposes.
		{"BCUS98234", "Video:\n  Write Color Buffers: false\n  Vulkan:\n    Fence Poll Completion Markers: true\nCore:\n  Preferred SPU Threads: 0\n  SPU Inline Interrupt Idioms: true\n"},
		{"BCES01007", "Video:\n  Write Color Buffers: false\n  Vulkan:\n    Fence Poll Completion Markers: true\nCore:\n  Preferred SPU Threads: 0\n  SPU Inline Interrupt Idioms: true\n"},

		// On, the SPURS control-block atomics take vm::writer_lock about 550,000 times a second; off-spec, so this title only.
		{"BLUS30218", "Core:\n  Accurate SPU Reservations: false\n"},

		// Same reason as Web of Shadows: the SPURS control-block stores stall on vm::writer_lock.
		{"BLUS31202", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01885", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01886", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS30778", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01329", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01330", "Core:\n  Accurate SPU Reservations: false\n"},

		// Building the saved SPU list at startup freezes every boot after the first.
		{"BLUS30833", "Core:\n  SPU Cache: false\n"},
		{"BLES01395", "Core:\n  SPU Cache: false\n"},

		// Tied to the bundled Approximate collision fix patch, which keeps Niko from falling through the world.
		{"BLUS30682", "Core:\n  SPU XFloat Accuracy: Approximate\n"},
		{"BLUS30127", "Core:\n  SPU XFloat Accuracy: Approximate\n"},
		{"NPUB30702", "Core:\n  SPU XFloat Accuracy: Approximate\n"},

		// Holds the woken PPU back so the SPU saves a task's context before it is freed.
		{"BLUS30490", "Core:\n  PPU Event Wake-Up Delay: 35\n"},
		{"BLES00875", "Core:\n  PPU Event Wake-Up Delay: 35\n"},
		{"BLJM60180", "Core:\n  PPU Event Wake-Up Delay: 35\n"},
		{"BLUD80019", "Core:\n  PPU Event Wake-Up Delay: 35\n"},
		// Metal Gear Rising: Revengeance: Accurate SPU DMA on (see the Android table), and (US, JP) a 10 ms
		// audio buffer, as RPCS3's wiki recommends.
		{"BLUS31045", "Core:\n  Accurate SPU DMA: true\nAudio:\n  Desired Audio Buffer Duration: 10\n"},
		{"BLJM60554", "Core:\n  Accurate SPU DMA: true\nAudio:\n  Desired Audio Buffer Duration: 10\n"},
		{"BLES01750", "Core:\n  Accurate SPU DMA: true\n"},
		{"NPEB01228", "Core:\n  Accurate SPU DMA: true\n"},

		// Tied to the bundled raw SPU park fix; this lowers the VRAM cap from the iOS default for this title.
		{"BLUS30203", "Core:\n  SPU MMIO Delay Enabled: true\n  SPU MMIO Delay: 300\n  Pause Game During SPU Compilation: true\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLES00397", "Core:\n  SPU MMIO Delay Enabled: true\n  SPU MMIO Delay: 300\n  Pause Game During SPU Compilation: true\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},

		// LEGO Batman 2: a video memory error at Android's 2048 MB phone cap, none at 3072 MB. On iOS the discs' row below wins; for the PSN releases and demos this lowers the VRAM cap from the iOS default.
		{"BLUS30837", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLES01613", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPUB30807", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPEB01032", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPUB90789", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPEB90434", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},

		// God of War Collection (discs, PSN, and the separate HD releases): fine at 3072 MB, not at Android's 2048 MB phone cap. On iOS this lowers the VRAM cap from the iOS default.
		{"BCUS98229", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BCES00791", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BCES00800", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLJM60200", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPJA00066", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPUA80490", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPEA00255", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPHA80104", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPJA00061", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPUA80491", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPEA00256", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPJA00062", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPHA80105", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},

		// Naruto: Ultimate Ninja Storm 1, 2, 3, Full Burst, Generations and Revolution: Storm 3 fine at 3072 MB, a crash at Android's 2048 MB phone cap (issue #405). On iOS this lowers the VRAM cap from the iOS default.
		{"BLUS31066", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLES01764", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLJS10200", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLUS31350", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLES01951", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLUS30200", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLES00371", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLUS30495", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLES00952", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLJS10084", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLJS10043", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLUS30792", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLES01481", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLJS10156", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLUS31421", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLES02014", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"BLJS10267", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},
		{"NPEB01986", "Video:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\n"},

		// Without it the RSDX job system stops an SPU with STOP 0 after a while.
		{"BLUS30612", "Core:\n  MFC Commands Shuffling Limit: 1\n"},
		{"BLES01236", "Core:\n  MFC Commands Shuffling Limit: 1\n"},
		{"NPEB00813", "Core:\n  MFC Commands Shuffling Limit: 1\n"},
		{"NPEB90337", "Core:\n  MFC Commands Shuffling Limit: 1\n"},
		{"NPEB90343", "Core:\n  MFC Commands Shuffling Limit: 1\n"},
		{"NPHB00369", "Core:\n  MFC Commands Shuffling Limit: 1\n"},
		{"NPHB00446", "Core:\n  MFC Commands Shuffling Limit: 1\n"},
		{"NPUB90567", "Core:\n  MFC Commands Shuffling Limit: 1\n"},
		{"NPUB90604", "Core:\n  MFC Commands Shuffling Limit: 1\n"},

		// Its graphics SPU runs better on whole-module blocks.
		{"NPUB30828", "Core:\n  SPU Block Size: Mega\n"},
		{"NPEB01054", "Core:\n  SPU Block Size: Mega\n"},

		// Uncharted 3, the US PSN release (missing from RPCS3's database).
		{"NPUA80858", "Core:\n  Accurate RSX reservation access: true\nVideo:\n  Handle RSX Memory Tiling: true\n  Read Color Buffers: true\n  Write Color Buffers: true\n  Write Depth Buffer: true\n  Accurate ZCULL stats: true\n  Relaxed ZCULL Sync: false\n"},
		// A PPU trap skips 20 instructions instead of stopping the game; MRTC00003 is the US disc's title ID.
		{"MRTC00003", "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n"},
		{"BLUS30416", "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n"},
		{"BLES00783", "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n"},
		{"BLJM67005", "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n"},
		{"BCAS25005", "Core:\n  SPU Block Size: Mega\n  Stub PPU Traps: 20\n"},
		// Ratchet & Clank: Full Frontal Assault / QForce: the RSX no longer waits for every occlusion result.
		{"BCUS98380", "Video:\n  Relaxed ZCULL Sync: true\n"},
		{"BCES01594", "Video:\n  Relaxed ZCULL Sync: true\n"},
		{"NPUA80642", "Video:\n  Relaxed ZCULL Sync: true\n"},
		{"NPEA00378", "Video:\n  Relaxed ZCULL Sync: true\n"},
		{"BCES01626", "Video:\n  Relaxed ZCULL Sync: true\n"},
		{"BCAS01594", "Video:\n  Relaxed ZCULL Sync: true\n"},
		{"NPJA00089", "Video:\n  Relaxed ZCULL Sync: true\n"},
		{"XCUS00001", "Video:\n  Relaxed ZCULL Sync: true\n"},
		{"XCES00001", "Video:\n  Relaxed ZCULL Sync: true\n"},

		// Super Mario Galaxy port: the star pointer reads depth back from video memory.
		{"SMGP00001", "Video:\n  Write Depth Buffer: true\n"},

		// sm64coopdx port: an online game, so the network is on for it.
		{"COOPDX001", "Net:\n  Internet enabled: Connected\n"},
		// Super Smash Bros. Brawl port: online too.
		{"BTSTPS301", "Net:\n  Internet enabled: Connected\n"},

		// Super Mario Sunshine port: MSAA follows the game's own setting, and its online games need the network.
		{"SMSPS3001", "Video:\n  MSAA: Auto\nNet:\n  Internet enabled: Connected\n"},
		{"SM3LPS301", "Video:\n  MSAA: Auto\n"},

		// Relaxed XFloat clears the graphical errors in its cutscenes.
		{"BCUS98111", "Core:\n  SPU XFloat Accuracy: Relaxed\n"},
		{"BCES00510", "Core:\n  SPU XFloat Accuracy: Relaxed\n"},
		{"BCES00799", "Core:\n  SPU XFloat Accuracy: Relaxed\n"},
		{"BCAS25003", "Core:\n  SPU XFloat Accuracy: Relaxed\n"},
		{"BCKS15003", "Core:\n  SPU XFloat Accuracy: Relaxed\n"},
		{"BCJS37001", "Core:\n  SPU XFloat Accuracy: Relaxed\n"},
		{"NPUA70080", "Core:\n  SPU XFloat Accuracy: Relaxed\n"},

		// The iOS product file pins the scheduler to the OS, so only GETLLAR 0 applies here; it lets a polling SPU wait in the OS.
		{"BCES00052", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n"},
		{"BCUS98127", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n"},
		{"BCJS30014", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n"},
		{"NPEA00452", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n"},
		{"NPUA80965", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\nVideo:\n  Vulkan:\n    Vertex Fetch Specialization: true\n    Early Submit Draw Threshold: 1024\n    Fence Poll Completion Markers: true\n"},
		{"BCES00301", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"BCAS20052", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"NPEA00088", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"NPUA80145", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"NPEA00106", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"NPJA00033", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"BCES01908", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"BCES01949", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"BCUS99245", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		// NHL 12: EA's job manager hammers one shared line with atomics; accurate reservations off (smooth on the Odin 3); the core limits the polling threads itself.
		// SSX (all releases): job manager limit off (Preferred SPU Threads 6, audio), reservations off; network off (avatar-lookup crash); 3 GB video memory.
		{"BLUS30849", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n"},
		{"BLES01437", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n"},
		{"BLAS50445", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n"},
		{"BLJM60440", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n"},
		{"BLJM60552", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n"},
		{"NPUB30892", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n"},
		{"NPEB01121", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n"},
		{"NPJB00240", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\nVideo:\n  Vulkan:\n    VRAM allocation limit (MB): 3072\nNet:\n  PSN status: Disconnected\n"},
		// FIFA 19 Legacy Edition: FIFA 18 with new rosters; reservations off (inferred).
		{"BLUS31617", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES02258", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS57004", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB02461", "Core:\n  Accurate SPU Reservations: false\n"},
		// FIFA 18 Legacy Edition (all disc releases): reservations off plays well.
		{"BLUS31610", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31611", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES02250", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS57003", "Core:\n  Accurate SPU Reservations: false\n"},
		// NHL 10: reservations off (played really well on the Odin 3 at ~60 fps (12-15)).
		{"BLUS30345", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES00567", "Core:\n  Accurate SPU Reservations: false\n"},
		// NHL 11: reservations off (inferred).
		{"BLUS30568", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES00984", "Core:\n  Accurate SPU Reservations: false\n"},
		// NHL 15 and NHL Legacy Edition: NHL 14 updated; reservations off (inferred).
		{"BLUS31436", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31485", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES02037", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB31501", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB02030", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31540", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES02153", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB02237", "Core:\n  Accurate SPU Reservations: false\n"},
		// NHL 13: reservations off (inferred).
		{"BLUS31003", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31060", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01691", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB30792", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB01029", "Core:\n  Accurate SPU Reservations: false\n"},
		// NHL 14: reservations off (played well for a tester (12-15)).
		{"BLUS31179", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01853", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB31207", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB01340", "Core:\n  Accurate SPU Reservations: false\n"},
		// FIFA 14: reservations off (inferred).
		{"BLUS31189", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31190", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31323", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01876", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01877", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50637", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61069", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61087", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61132", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB31223", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB31328", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB01384", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB01820", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPJB00428", "Core:\n  Accurate SPU Reservations: false\n"},
		// FIFA 15: reservations off (inferred).
		{"BLUS31443", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31457", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES02048", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES02049", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50742", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61202", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61213", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61285", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB31517", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB31534", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB02045", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB02046", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPJB00638", "Core:\n  Accurate SPU Reservations: false\n"},
		// FIFA 16: reservations off (inferred).
		{"BLUS31543", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31553", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES02161", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50808", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61281", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61306", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB02258", "Core:\n  Accurate SPU Reservations: false\n"},
		// FIFA 17: reservations off (inferred).
		{"BLUS31593", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES02233", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50825", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61340", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61348", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB02408", "Core:\n  Accurate SPU Reservations: false\n"},
		// NBA JAM (2010): reservations off (tester, 12-15).
		{"BLUS30696", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS30969", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01162", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50295", "Core:\n  Accurate SPU Reservations: false\n"},
		// NBA Live 08: reservations off (tester, 12-15).
		{"BLUS30060", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES00119", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50022", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLKS20033", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60045", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60135", "Core:\n  Accurate SPU Reservations: false\n"},
		// NBA Live 09: reservations off (tester, 12-15).
		{"BLUS30173", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES00302", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50070", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLKS20083", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60096", "Core:\n  Accurate SPU Reservations: false\n"},
		// NBA Live 10: reservations off (inferred from 08 and 09).
		{"BLUS30393", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES00637", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50147", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60171", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60261", "Core:\n  Accurate SPU Reservations: false\n"},
		// Sonic Unleashed: 30 fps limit (uncapped swings 30-60).
		{"BLUS30244", "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n"},
		{"BLES00425", "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n"},
		{"BLAS50082", "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n"},
		{"NPUB31204", "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n"},
		{"NPEB01347", "Video:\n  Frame limit: 30\nCore:\n  SPU Block Size: Giga\n"},
		// Fight Night Champion (all releases): same EA job manager; reservations off works nicely.
		{"BLUS30608", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01039", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50313", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60267", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60445", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB30595", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB00730", "Core:\n  Accurate SPU Reservations: false\n"},
		// FIFA 09: reservations off, job manager limit off (audio).
		{"BLUS30176", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLES00314", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLES00315", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLED00339", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLAS50071", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLJM60103", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLKS20101", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"NPEL00095", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		// FIFA 10: reservations off, job manager limit off (audio).
		{"BLUS30385", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLES00615", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLED00702", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLAS50145", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLKS20153", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLJM60175", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLJM60260", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		// FIFA 11: reservations off, job manager limit off (audio).
		{"BLUS30630", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLES01059", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLED01075", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLAS50229", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLAS50339", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLJM60274", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLJM61011", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		// FIFA 12: reservations off, job manager limit off (audio).
		{"BLUS30809", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLES01382", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLED01438", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLAS50370", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLAS50469", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLJM60996", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"BLJM60472", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"NPUB30570", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		{"NPEB00688", "Core:\n  Preferred SPU Threads: 6\n  Accurate SPU Reservations: false\n"},
		// FIFA 13 (all releases): same EA job manager; accurate reservations off played great.
		{"BLUS30998", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS31050", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01676", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01677", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLAS50514", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60514", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM61058", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB30835", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB01030", "Core:\n  Accurate SPU Reservations: false\n"},
		// Madden NFL 13 (all releases): reservations off. Not Madden 12: its field draws black without them.
		{"BLAS50503", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB30731", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01603", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS30973", "Core:\n  Accurate SPU Reservations: false\n"},
		// Gran Turismo 5 (US, EU, Japan): accurate reservations off, 250,000 full memory locks a second to 5,000.
		{"BCUS98114", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BCES00569", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BCJS30001", "Core:\n  Accurate SPU Reservations: false\n"},
		// Skate 3 (US, EU, Japan): same EA job manager; accurate reservations off played really smooth.
		{"BLUS30464", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60437", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLJM60296", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES00760", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPUB30761", "Core:\n  Accurate SPU Reservations: false\n"},
		{"NPEB00961", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLES01357", "Core:\n  Accurate SPU Reservations: false\n"},
		{"BLUS30791", "Core:\n  Accurate SPU Reservations: false\n"},

		{"NPEA00457", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},
		{"NPUA80908", "Core:\n  Thread Scheduler Mode: RPCS3 Scheduler\n  SPU GETLLAR Busy Waiting Percentage: 0\n"},

		// The Last of Us: background SPU compiling needs the pause off, and a boot that built the saved SPU list first stalled on a loading screen.
		{"BCUS98174", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},
		{"BCES01584", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},
		{"BCES01585", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},
		{"BCJS37010", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},
		{"BCAS20270", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},
		{"NPUA80960", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},
		{"NPEA00435", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},
		{"NPHA80243", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},
		{"NPJA00096", "Core:\n  Pause Game During SPU Compilation: false\n  SPU Cache: true\n  Stub PPU Traps: 1\n"},

		// Blur: its splash video went black with background SPU compiling on and played with the pause on, so it keeps the pause off.
		{"BLUS30295", "Core:\n  Pause Game During SPU Compilation: false\n"},

		// Hatsune Miku: Project DIVA F 2nd: with Accurate SPU DMA off, the stage's yellow cubes draw with patches cut out of their texture.
		{"BLES02029", "Core:\n  Accurate SPU DMA: true\n"},
		{"BLUS31431", "Core:\n  Accurate SPU DMA: true\n"},
		{"BLJM61079", "Core:\n  Accurate SPU DMA: true\n"},
		{"BLAS50723", "Core:\n  Accurate SPU DMA: true\n"},
		{"NPEB02013", "Core:\n  Accurate SPU DMA: true\n"},
		{"NPUB31488", "Core:\n  Accurate SPU DMA: true\n"},
		{"NPJB00435", "Core:\n  Accurate SPU DMA: true\n"},
		{"NPHB00706", "Core:\n  Accurate SPU DMA: true\n"},
		{"NPJB90705", "Core:\n  Accurate SPU DMA: true\n"},
	};

	// iOS-only rows, kept apart so the table above stays Android's entry for entry. A row here wins over the same serial above, and tests allow that overlap only for the serials they name.
	inline constexpr local_override ios_only_overrides[] = {
		// Its SPU loop polls the decrementer, and loop detection lets it yield; per title because the global setting hurts other games.
		{"NPUB30558", "Core:\n  SPU loop detection: true\n"},

		// Relaxed XFloat, which Android's table sets, turns Kratos' brows, beard and face white in the menu and cutscenes here.
		{"BCUS98111", "Core:\n  SPU XFloat Accuracy: Approximate\n"},
		{"BCES00510", "Core:\n  SPU XFloat Accuracy: Approximate\n"},
		{"BCES00799", "Core:\n  SPU XFloat Accuracy: Approximate\n"},
		{"BCAS25003", "Core:\n  SPU XFloat Accuracy: Approximate\n"},
		{"BCKS15003", "Core:\n  SPU XFloat Accuracy: Approximate\n"},
		{"BCJS37001", "Core:\n  SPU XFloat Accuracy: Approximate\n"},
		{"NPUA70080", "Core:\n  SPU XFloat Accuracy: Approximate\n"},

		// The shader interpreter draws this game's intro wrong until pipelines compile. This wins over the ported VRAM row, so the discs keep the iOS default cap.
		{"BLUS30837", "Video:\n  Shader Mode: Async Recompiler (multi-threaded)\n"},
		{"BLES01613", "Video:\n  Shader Mode: Async Recompiler (multi-threaded)\n"},

		// A first launch crashes while an SPU stalls in an on-demand compile; pausing the game during compiles hides that stall.
		{"BLUS30405", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"BLES00713", "Core:\n  Pause Game During SPU Compilation: true\n  SPU Poll Park Sites: 3f47c:40801083\n"},
		{"BLES00714", "Core:\n  Pause Game During SPU Compilation: true\n"},

		// Cold starts sometimes freeze while SPU code compiles on demand; pausing the game during compiles stops it. This covers every version of The Last of Us.
		{"BCUS98174", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"BCES01584", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"BCES01585", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"BCJS37010", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"BCAS20270", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"NPUA80960", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"NPEA00435", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"NPHA80243", "Core:\n  Pause Game During SPU Compilation: true\n"},
		{"NPJA00096", "Core:\n  Pause Game During SPU Compilation: true\n"},

		// Exact ZCULL stats make the torches flicker on iPhone; approximate stats stop it.
		{"BLES00158", "Video:\n  Accurate ZCULL stats: false\n  Relaxed ZCULL Sync: false\n"},
		{"BLUS30089", "Video:\n  Accurate ZCULL stats: false\n  Relaxed ZCULL Sync: false\n"},

		// The database sets Low precision for AMD cards, which turns this game's textures black on iPhone.
		{"BLUS30065", "Video:\n  Shader Precision: High\n"},
		{"BLES00142", "Video:\n  Shader Precision: High\n"},

		// Without MFC shuffling a texture's SPU transfer lands after the draw that samples it, so skin and terrain draw black.
		// Relaxed ZCULL sync stops the renderer waiting on the GPU for each occlusion result, which held it idle for half of every frame.
		{"BLUS30687", "Core:\n  MFC Commands Shuffling Limit: 1\nVideo:\n  Relaxed ZCULL Sync: true\n"},
		{"BLES01138", "Core:\n  MFC Commands Shuffling Limit: 1\nVideo:\n  Relaxed ZCULL Sync: true\n"},

		// At 0 a PPU trap stops the game; at 1 the trapping instruction is skipped.
		{"BCES01176", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCJS37004", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCAS25009", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCUS99086", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCES01670", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCES01692", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCAS25014", "Core:\n  Stub PPU Traps: 1\n"},
		{"NPUA80858", "Core:\n  Stub PPU Traps: 1\n"},
		{"NPEA00422", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCUS98232", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCES01741", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCES01742", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCAS25016", "Core:\n  Stub PPU Traps: 1\n"},
		{"BCJS37008", "Core:\n  Stub PPU Traps: 1\n"},
		{"NPUA80918", "Core:\n  Stub PPU Traps: 1\n"},
		{"NPEA00445", "Core:\n  Stub PPU Traps: 1\n"},
		{"NPHA80258", "Core:\n  Stub PPU Traps: 1\n"},

		// Six busy SPU threads crowd out the PPU in Zombies; letting two run at once gave about a sixth more fps on a Mac.
		{"BLES01717", "Core:\n  Preferred SPU Threads: 2\n"},
	};

	// Empty when neither table has the serial.
	inline std::string_view local_override_for(std::string_view serial)
	{
		for (const local_override& o : ios_only_overrides)
		{
			if (o.serial == serial)
			{
				return o.config;
			}
		}
		for (const local_override& o : local_overrides)
		{
			if (o.serial == serial)
			{
				return o.config;
			}
		}

		return {};
	}

	// merge keeps a key that is already there, so where both set one, ours wins.
	inline merged title_layer(std::string_view entry, std::string_view serial, const accepts_fn& accepts)
	{
		const merged ours = merge("", local_override_for(serial), accepts);
		merged all = merge(ours.text, entry, accepts);
		all.added += ours.added;
		return all;
	}

	// Demon's Souls' official servers are gone; these redirect its DNS to The Archstones for one boot's copy only.
	struct title_redirect
	{
		std::string_view host;
		std::string_view address;
	};

	struct title_redirects
	{
		std::string_view serial;
		std::span<const title_redirect> hosts;
	};

	inline constexpr std::string_view k_archstones = "206.189.232.242";
	inline constexpr title_redirect k_demons_souls_redirects[] = {
		{"ds-eu-c.scej-online.jp", k_archstones},
		{"ds-eu-g.scej-online.jp", k_archstones},
		{"c.demons-souls.com", k_archstones},
		{"g.demons-souls.com", k_archstones},
		{"cmnap.scej-online.jp", k_archstones},
		{"demons-souls.scej-online.jp", k_archstones},
	};

	// Discs (US, EU, JP, Asia), then PSN (US, EU, JP).
	inline constexpr title_redirects k_title_redirects[] = {
		{"BLUS30443", k_demons_souls_redirects},
		{"BLES00932", k_demons_souls_redirects},
		{"BCJS30022", k_demons_souls_redirects},
		{"BCAS20071", k_demons_souls_redirects},
		{"NPUB30910", k_demons_souls_redirects},
		{"NPEB01202", k_demons_souls_redirects},
		{"NPJA00102", k_demons_souls_redirects},
	};

	namespace detail
	{
		// Kotlin's String.trim() for the ASCII whitespace a typed list can carry.
		inline std::string_view trim(std::string_view s)
		{
			const std::size_t first = s.find_first_not_of(" \t\r\n\f\v");
			if (first == std::string_view::npos)
			{
				return {};
			}
			return s.substr(first, s.find_last_not_of(" \t\r\n\f\v") - first + 1);
		}

		inline std::string ascii_lower(std::string_view s)
		{
			std::string out(s);
			for (char& c : out)
			{
				if (c >= 'A' && c <= 'Z')
				{
					c = static_cast<char>(c - 'A' + 'a');
				}
			}
			return out;
		}
	}

	// Fat Princess (PSN: US, EU, Asia, JP) hosts 32 players through this community DNS server, 4 without it.
	inline constexpr std::string_view k_stock_dns = "8.8.8.8";
	inline constexpr std::string_view k_fat_princess_dns = "185.194.142.4";
	inline constexpr std::string_view k_fat_princess_serials[] = {"NPUA80139", "NPEA00111", "NPHA80066", "NPJA00048"};

	// The title's community DNS server while the player is on the stock one; a server the player picked stays.
	inline std::string with_title_dns(std::string_view user_dns, std::string_view serial)
	{
		const std::string_view own = detail::trim(user_dns);
		if (own.empty() || own == k_stock_dns)
		{
			const std::string wanted = detail::ascii_lower(detail::trim(serial));
			for (const std::string_view s : k_fat_princess_serials)
			{
				if (detail::ascii_lower(s) == wanted)
				{
					return std::string(k_fat_princess_dns);
				}
			}
		}
		return std::string(user_dns);
	}

	// The player's entries come first, so the player's address wins per host; an unknown serial returns the list unchanged.
	inline std::string with_title_redirects(std::string_view user_list, std::string_view serial, std::size_t& added)
	{
		added = 0;
		const std::string wanted = detail::ascii_lower(detail::trim(serial));
		const title_redirects* row = nullptr;
		for (const title_redirects& r : k_title_redirects)
		{
			if (detail::ascii_lower(r.serial) == wanted)
			{
				row = &r;
			}
		}
		if (row == nullptr)
		{
			return std::string(user_list);
		}

		std::string out;
		std::vector<std::string> named;
		for (std::string_view rest = user_list;;)
		{
			const std::size_t at = rest.find("&&");
			const std::string_view entry = detail::trim(rest.substr(0, at));
			if (!entry.empty())
			{
				out += out.empty() ? "" : "&&";
				out += entry;
				named.push_back(detail::ascii_lower(detail::trim(entry.substr(0, entry.find('=')))));
			}
			if (at == std::string_view::npos)
			{
				break;
			}
			rest.remove_prefix(at + 2);
		}

		for (const title_redirect& r : row->hosts)
		{
			if (std::find(named.begin(), named.end(), detail::ascii_lower(r.host)) == named.end())
			{
				out += out.empty() ? "" : "&&";
				out += r.host;
				out += '=';
				out += r.address;
				added++;
			}
		}
		return out;
	}

	// The macOS leg boots with Emu.BootGame itself, so it asks for the config Rpcs3IOS_Boot would use.
	std::string leg_boot_config(const std::string& content, const std::string& config);
}
