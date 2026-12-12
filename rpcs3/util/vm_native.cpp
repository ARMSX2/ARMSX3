#include "stdafx.h"
#include "Emu/RSX/rsx_profiler.h"
#include "util/vm.hpp"
#include "util/asm.hpp"
#ifdef __APPLE__
#include "ios_shm_backend.h"
#include "ios_jit_backend.h"
#include "ios_jit_dual_map.h"
#endif
#ifdef _WIN32
#include "Utilities/File.h"
#include "util/dyn_lib.hpp"
#include "Utilities/lockless.h"
#include <Windows.h>
#include <span>
#else
#include <sys/mman.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <errno.h>
#include <unistd.h>
#include <sys/types.h>
#endif

#if defined(__FreeBSD__)
#include <sys/sysctl.h>
#include <vm/vm_param.h>
#endif

#ifdef __ANDROID__
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <cctype>
#include <vector>
#include <string_view>
#include <unordered_map>
#endif

#ifdef __linux__
#include <sys/syscall.h>
#include <linux/memfd.h>

#ifdef __NR_memfd_create
#elif __x86_64__
#define __NR_memfd_create 319
#elif ARCH_ARM64
#define __NR_memfd_create 279
#endif

static int memfd_create_(const char *name, uint flags)
{
	return syscall(__NR_memfd_create, name, flags);
}
#elif defined(__FreeBSD__)
# if __FreeBSD__ < 13
// XXX Drop after FreeBSD 12.* reaches EOL on 2024-06-30
#define MFD_CLOEXEC O_CLOEXEC
#define memfd_create_(name, flags) shm_open(SHM_ANON, O_RDWR | flags, 0600)
# else
#define memfd_create_ memfd_create
# endif
#endif

namespace utils
{
#ifdef MAP_NORESERVE
	constexpr int c_map_noreserve = MAP_NORESERVE;
#else
	[[maybe_unused]] constexpr int c_map_noreserve = 0;
#endif

#ifdef MADV_FREE
	[[maybe_unused]] constexpr int c_madv_free = MADV_FREE;
#elif defined(MADV_DONTNEED)
	[[maybe_unused]] constexpr int c_madv_free = MADV_DONTNEED;
#else
	[[maybe_unused]] constexpr int c_madv_free = 0;
#endif

#ifdef MADV_HUGEPAGE
	constexpr int c_madv_hugepage = MADV_HUGEPAGE;
#else
	[[maybe_unused]] constexpr int c_madv_hugepage = 0;
#endif

#if defined(MADV_DONTDUMP) && defined(MADV_DODUMP)
	constexpr int c_madv_no_dump = MADV_DONTDUMP;
	constexpr int c_madv_dump = MADV_DODUMP;
#elif defined(MADV_NOCORE) && defined(MADV_CORE)
	constexpr int c_madv_no_dump = MADV_NOCORE;
	constexpr int c_madv_dump = MADV_CORE;
#else
	[[maybe_unused]] constexpr int c_madv_no_dump = 0;
	[[maybe_unused]] constexpr int c_madv_dump = 0;
#endif

#if defined(MFD_HUGETLB) && defined(MFD_HUGE_2MB)
	constexpr int c_mfd_huge_2mb = MFD_HUGETLB | MFD_HUGE_2MB;
#elif defined(__linux__) || defined(__FreeBSD__)
	constexpr int c_mfd_huge_2mb = 0;
#endif

#ifdef _WIN32
	DYNAMIC_IMPORT("KernelBase.dll", VirtualAlloc2, PVOID(HANDLE Process, PVOID Base, SIZE_T Size, ULONG AllocType, ULONG Prot, MEM_EXTENDED_PARAMETER*, ULONG));
	DYNAMIC_IMPORT("KernelBase.dll", MapViewOfFile3, PVOID(HANDLE Handle, HANDLE Process, PVOID Base, ULONG64 Off, SIZE_T ViewSize, ULONG AllocType, ULONG Prot, MEM_EXTENDED_PARAMETER*, ULONG));
	DYNAMIC_IMPORT("KernelBase.dll", UnmapViewOfFile2, BOOL(HANDLE Process, PVOID BaseAddress, ULONG UnmapFlags));

	bool has_win10_memory_mapping_api()
	{
		return VirtualAlloc2 && MapViewOfFile3 && UnmapViewOfFile2;
	}

	struct map_info_t
	{
		u64 addr = 0;
		u64 size = 0;
		atomic_t<u8> state{};
	};

	lf_array<map_info_t, 32> s_is_mapping{};

	bool is_memory_mappping_memory(u64 addr)
	{
		if (!addr)
		{
			return false;
		}

		return s_is_mapping.for_each([addr](const map_info_t& info)
		{
			if (info.state == 1)
			{
				if (addr >= info.addr && addr < info.addr + info.size)
				{
					return true;
				}
			}

			return false;
		}).second;
	}

	u64 unmap_mappping_memory(u64 addr, u64 size)
	{
		if (!addr || !size)
		{
			return 0;
		}

		return s_is_mapping.for_each([addr, size](map_info_t& info) -> u64
		{
			if (info.state == 1)
			{
				if (addr == info.addr && size == info.size)
				{
					if (info.state.compare_and_swap_test(1, 0))
					{
						return info.size;
					}
				}
			}

			return 0;
		}).second;
	}

	bool map_mappping_memory(u64 addr, u64 size)
	{
		if (!addr || !size)
		{
			return false;
		}

		ensure(s_is_mapping.for_each([addr, size](map_info_t& info)
		{
			if (!info.addr && info.state.compare_and_swap_test(0, 2))
			{
				info.addr = addr;
				info.size = size;
				info.state = 1;
				return true;
			}

			return false;
		}, false).second);

		return true;
	}

	bool is_memory_mappping_memory(const void* addr)
	{
		return is_memory_mappping_memory(reinterpret_cast<u64>(addr));
	}
#endif

	long get_page_size()
	{
		static const long r = []() -> long
		{
#ifdef _WIN32
			SYSTEM_INFO info;
			::GetSystemInfo(&info);
			return info.dwPageSize;
#else
			return ::sysconf(_SC_PAGESIZE);
#endif
		}();

		return ensure(r, FN(((x & (x - 1)) == 0 && x > 0 && x <= 0x10000)));
	}

	// Convert memory protection (internal)
	static auto operator +(protection prot)
	{
#ifdef _WIN32
		DWORD _prot = PAGE_NOACCESS;
		switch (prot)
		{
		case protection::rw: _prot = PAGE_READWRITE; break;
		case protection::ro: _prot = PAGE_READONLY; break;
		case protection::no: break;
		case protection::wx: _prot = PAGE_EXECUTE_READWRITE; break;
		case protection::rx: _prot = PAGE_EXECUTE_READ; break;
		}
#else
		int _prot = PROT_NONE;
		switch (prot)
		{
		case protection::rw: _prot = PROT_READ | PROT_WRITE; break;
		case protection::ro: _prot = PROT_READ; break;
		case protection::no: break;
		case protection::wx: _prot = PROT_READ | PROT_WRITE | PROT_EXEC; break;
		case protection::rx: _prot = PROT_READ | PROT_EXEC; break;
		}
#endif

		return _prot;
	}

	void* memory_reserve(usz size, void* use_addr, [[maybe_unused]] bool is_memory_mapping, [[maybe_unused]] bool can_be_jit)
	{
#ifdef _WIN32
		if (is_memory_mapping && has_win10_memory_mapping_api())
		{
			if (auto ptr = VirtualAlloc2(nullptr, use_addr, size, MEM_RESERVE | MEM_RESERVE_PLACEHOLDER, PAGE_NOACCESS, nullptr, 0))
			{
				map_mappping_memory(reinterpret_cast<u64>(ptr), size);
				return ptr;
			}

			return nullptr;
		}

		return ::VirtualAlloc(use_addr, size, MEM_RESERVE, PAGE_NOACCESS);
#else
		if (use_addr && reinterpret_cast<uptr>(use_addr) % 0x10000)
		{
			return nullptr;
		}

		const auto orig_size = size;

#ifdef __ANDROID__
		// ARMSX3: a JIT reservation (can_be_jit) sized in 2 MiB steps gets 2 MiB alignment,
		// so the MADV_HUGEPAGE below can give it huge pages. At 64 KiB alignment every 2 MiB chunk straddles
		// two huge-page frames and stays in 4 KiB pages, and JIT code then pays an instruction-TLB walk for
		// each 4 KiB of hot code it runs.
		// Guest memory, SPU local storage and Vulkan host buffers keep 64 KiB: a huge page there could
		// turn a 4 KiB touch into 2 MiB of RAM.
		const usz align = can_be_jit && orig_size % 0x200000 == 0 ? 0x200000 : 0x10000;
#else
		constexpr usz align = 0x10000;
#endif

		if (!use_addr)
		{
			// Hack: Ensure aligned 64k allocations
			size += align;
		}

		// Memory mapping regions will be replaced by file-backed MAP_FIXED mappings
		// (via shm::map), which is incompatible with MAP_JIT. Only use MAP_JIT for
		// non-mapping regions that need JIT executable support.
#ifdef __APPLE__
		// The JIT backend picks flags and protection; a reservation that never holds code is unreadable, so stray pointers fault at once.
		auto ptr = ::mmap(use_addr, size, utils::jit_backend_reservation_prot(is_memory_mapping, can_be_jit), MAP_ANON | MAP_PRIVATE | utils::jit_backend_reservation_flags(is_memory_mapping, can_be_jit) | c_map_noreserve, -1, 0);
#else
		auto ptr = ::mmap(use_addr, size, PROT_NONE, MAP_ANON | MAP_PRIVATE | c_map_noreserve, -1, 0);
#endif

		if (ptr == reinterpret_cast<void*>(uptr{umax}))
		{
			return nullptr;
		}

		if (use_addr && ptr != use_addr)
		{
			::munmap(ptr, size);
			return nullptr;
		}

		if (!use_addr && ptr)
		{
			// Continuation of the hack above
			const auto misalign = reinterpret_cast<uptr>(ptr) % align;
			::munmap(ptr, align - misalign);

			if (misalign)
			{
				::munmap(static_cast<u8*>(ptr) + size - misalign, misalign);
			}

			ptr = static_cast<u8*>(ptr) + (align - misalign);
		}

		if constexpr (c_madv_hugepage != 0)
		{
			if (orig_size % 0x200000 == 0)
			{
				::madvise(ptr, orig_size, c_madv_hugepage);
			}
		}

		if constexpr (c_madv_no_dump != 0)
		{
			ensure(::madvise(ptr, orig_size, c_madv_no_dump) != -1);
		}
		else
		{
			ensure(::madvise(ptr, orig_size, c_madv_free) != -1);
		}

		return ptr;
#endif
	}

	void memory_commit(void* pointer, usz size, protection prot)
	{
		if (!size)
		{
			return;
		}

#ifdef _WIN32
		ensure(::VirtualAlloc(pointer, size, MEM_COMMIT, +prot));
#else
		const u64 ptr64 = reinterpret_cast<u64>(pointer);
#if defined(__APPLE__) && defined(ARCH_ARM64)
		// On iOS an mprotect asking for W+X reports success but grants less, and one with PROT_WRITE inside an
		// executable range removes execute for good. The dual-map block got its access once at creation,
		// so a commit there only confirms it and never reaches the mprotect below.
		if (utils::jit_dual_map_contains(pointer))
		{
			ensure(utils::jit_dual_map_commit(pointer, size, (+prot & PROT_EXEC) != 0));
			return;
		}
#endif
		ensure(::mprotect(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), +prot) != -1);

		if constexpr (c_madv_dump != 0)
		{
			ensure(::madvise(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), c_madv_dump) != -1);
		}
		else
		{
			ensure(::madvise(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), MADV_WILLNEED) != -1);
		}
#endif
	}

	bool try_memory_commit(void* pointer, usz size, protection prot)
	{
		if (!size)
		{
			return true;
		}

#ifdef _WIN32
		return ::VirtualAlloc(pointer, size, MEM_COMMIT, +prot) != nullptr;
#else
#if defined(__APPLE__) && defined(ARCH_ARM64)
		// Same W+X trap as memory_commit; ensure, because a false here would quietly send the module to the interpreter.
		if (utils::jit_dual_map_contains(pointer))
		{
			ensure(utils::jit_dual_map_commit(pointer, size, (+prot & PROT_EXEC) != 0));
			return true;
		}
#endif
		const u64 ptr64 = reinterpret_cast<u64>(pointer);
		void* const base = reinterpret_cast<void*>(ptr64 & -get_page_size());
		const usz len = size + (ptr64 & (get_page_size() - 1));

		if (::mprotect(base, len, +prot) == -1)
		{
			return false;
		}

		// Advisory only. A failure here does not mean the pages are unusable, so unlike the
		// mprotect above it is not worth failing the caller over.
		if constexpr (c_madv_dump != 0)
		{
			::madvise(base, len, c_madv_dump);
		}
		else
		{
			::madvise(base, len, MADV_WILLNEED);
		}

		return true;
#endif
	}

	void memory_decommit(void* pointer, usz size, [[maybe_unused]] bool can_be_jit)
	{
		if (!size)
		{
			return;
		}

#ifdef _WIN32
		ensure(::VirtualFree(pointer, size, MEM_DECOMMIT));
#else
		const u64 ptr64 = reinterpret_cast<u64>(pointer);
#if defined(__APPLE__) && defined(ARCH_ARM64)
		// Never munmap an executable range while its write alias lives; the mechanism frees the pages instead.
		if (utils::jit_dual_map_contains(pointer))
		{
			ensure(utils::jit_dual_map_decommit(pointer, size));
			return;
		}

		// The same flags the reservation was created with.
		const int flags = MAP_ANON | MAP_PRIVATE | utils::jit_backend_reservation_flags(false, can_be_jit);

		if (flags & MAP_JIT)
		{
			// Hack: on macOS, Apple explicitly fails mmap if you combine MAP_FIXED and MAP_JIT.
			// So we unmap the space and just hope it maps to the same address we got before instead.
			// The Xcode manpage says the pointer is a hint and the OS will try to map at the hint location
			// so this isn't completely undefined behavior.
			ensure(::munmap(pointer, size) != -1);
			ensure(::mmap(pointer, size, PROT_NONE, flags, -1, 0) == pointer);
		}
		else
		{
			// Replaced in place, so no other thread can map into the range between an unmap and a remap.
			ensure(::mmap(pointer, size, PROT_NONE, flags | MAP_FIXED, -1, 0) == pointer);
		}
#else
		ensure(::mmap(pointer, size, PROT_NONE, MAP_FIXED | MAP_ANON | MAP_PRIVATE | c_map_noreserve, -1, 0) != reinterpret_cast<void*>(uptr{umax}));
#endif

		if constexpr (c_madv_no_dump != 0)
		{
			ensure(::madvise(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), c_madv_no_dump) != -1);
		}
		else
		{
			ensure(::madvise(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), c_madv_free) != -1);
		}
#endif
	}

	void memory_reset(void* pointer, usz size, protection prot, [[maybe_unused]] bool can_be_jit)
	{
		if (!size)
		{
			return;
		}

#ifdef _WIN32
		memory_decommit(pointer, size);
		memory_commit(pointer, size, prot);
#else
		const u64 ptr64 = reinterpret_cast<u64>(pointer);
#if defined(__APPLE__) && defined(ARCH_ARM64)
		// A reset is a decommit then a commit, and on a dual-map range both belong to the mechanism.
		if (utils::jit_dual_map_contains(pointer))
		{
			ensure(utils::jit_dual_map_decommit(pointer, size));
			ensure(utils::jit_dual_map_commit(pointer, size, (+prot & PROT_EXEC) != 0));
			return;
		}

		// The same flags the reservation was created with; the protection stays the caller's.
		const int flags = MAP_ANON | MAP_PRIVATE | utils::jit_backend_reservation_flags(false, can_be_jit);

		if (flags & MAP_JIT)
		{
			// MAP_FIXED with MAP_JIT fails on Apple, so this keeps the unmap and the hinted remap.
			ensure(::munmap(pointer, size) != -1);
			ensure(::mmap(pointer, size, +prot, flags, -1, 0) == pointer);
		}
		else
		{
			ensure(::mmap(pointer, size, +prot, flags | MAP_FIXED, -1, 0) == pointer);
		}
#else
		ensure(::mmap(pointer, size, +prot, MAP_FIXED | MAP_ANON | MAP_PRIVATE, -1, 0) != reinterpret_cast<void*>(uptr{umax}));
#endif

		if constexpr (c_madv_hugepage != 0)
		{
			if (size % 0x200000 == 0)
			{
				::madvise(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), c_madv_hugepage);
			}
		}

		if constexpr (c_madv_dump != 0)
		{
			ensure(::madvise(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), c_madv_dump) != -1);
		}
		else
		{
			ensure(::madvise(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), MADV_WILLNEED) != -1);
		}
#endif
	}

	void memory_release(void* pointer, usz size)
	{
		if (!size)
		{
			return;
		}

#ifdef _WIN32
		unmap_mappping_memory(reinterpret_cast<u64>(pointer), size);
		ensure(::VirtualFree(pointer, 0, MEM_RELEASE));
#else
		ensure(::munmap(pointer, size) != -1);
#endif
	}

#ifdef __ANDROID__
	std::string memory_map_census();
	std::string memory_rss_census();
#endif

	void memory_protect(void* pointer, usz size, protection prot)
	{
		// Counted here because this is the syscall itself. On ARM a protection change forces
		// TLB maintenance, and each fault that leads to one costs a SIGSEGV round trip
		// through the handler first, so the rate matters more than it would on x86.
		//
		// Timed as well as counted, because the count alone could not settle it. Arkham City
		// under load reports 16.8 calls covering 40MB per frame, which is roughly ten
		// thousand pages of kernel page-table work plus TLB shootdowns across eight cores,
		// and it is reached from RSX state handling so all of it lands in fifo_decode: the
		// bucket holding 36.9ms of a 46.5ms frame. Either this is most of that hole or it is
		// nearly none of it, and guessing which has no value.
		//
		// Charged only on the RSX thread; the scope ignores every other caller.
		if (rsx::prof::enabled()) [[unlikely]]
		{
			rsx::prof::g_mprotect_calls++;
			rsx::prof::g_mprotect_bytes += size;
		}

		RSX_PROF_SCOPE(page_protect);

		if (!size)
		{
			return;
		}

#ifdef _WIN32

		DWORD old;
		if (::VirtualProtect(pointer, size, +prot, &old))
		{
			return;
		}

		for (u64 addr = reinterpret_cast<u64>(pointer), end = addr + size; addr < end;)
		{
			const u64 boundary = (addr + 0x10000) & -0x10000;
			const u64 block_size = std::min(boundary, end) - addr;

			if (!::VirtualProtect(reinterpret_cast<LPVOID>(addr), block_size, +prot, &old))
			{
				fmt::throw_exception("VirtualProtect failed (%p, 0x%x, addr=0x%x, error=%s)", pointer, size, addr, fmt::win_error{GetLastError(), nullptr});
			}

			// Next region
			addr += block_size;
		}
#else
		const u64 ptr64 = reinterpret_cast<u64>(pointer);
#if defined(__APPLE__) && defined(ARCH_ARM64)
		// No caller reaches this with a dual-map range today, but one mprotect there would lose execute for good.
		if (utils::jit_dual_map_contains(pointer))
		{
			ensure(utils::jit_dual_map_commit(pointer, size, (+prot & PROT_EXEC) != 0));
			return;
		}
#endif
		const int result = ::mprotect(reinterpret_cast<void*>(ptr64 & -get_page_size()), size + (ptr64 & (get_page_size() - 1)), +prot);
#ifdef __ANDROID__
		if (result == -1 && errno == ENOMEM) [[unlikely]]
		{
			// ARMSX3: with RAM free this is the kernel's cap on the process's mappings. A tester's The
			// Last of Us died here 6.5 minutes in with 4.5 GB free; say how many there were and what.
			fmt::throw_exception("mprotect(%p, 0x%x) failed with ENOMEM, out of memory mappings: %s", pointer, size, memory_map_census());
		}
#endif
		ensure(result != -1);
#endif
	}

#ifdef __ANDROID__
	// ARMSX3: how many memory mappings this process holds, against the kernel's cap, and the three
	// largest groups by what is mapped ("anon" for nothing named). Past vm.max_map_count (65530
	// unless the vendor raised it) mmap, mprotect and thread creation all fail with ENOMEM while
	// RAM is free. perf_monitor logs it every 30 seconds.
	std::string memory_map_census()
	{
		std::FILE* maps = std::fopen("/proc/self/maps", "r");

		if (!maps)
		{
			return "unreadable";
		}

		std::unordered_map<std::string, u32> groups;
		u32 total = 0;
		char line[1024];
		bool line_start = true;

		while (std::fgets(line, sizeof(line), maps))
		{
			const usz length = std::strlen(line);

			if (line_start)
			{
				total++;

				// address perms offset dev inode [pathname]
				const char* p = line;

				for (int field = 0; field < 5 && *p; field++)
				{
					while (*p == ' ')
						p++;
					while (*p && *p != ' ' && *p != '\n')
						p++;
				}

				while (*p == ' ')
					p++;

				std::string_view name(p, std::strcspn(p, "\n"));
				groups[std::string(name.empty() ? std::string_view("anon") : name.substr(0, 60))]++;
			}

			// A line longer than the buffer comes in pieces; only the first is a new mapping
			line_start = length && line[length - 1] == '\n';
		}

		std::fclose(maps);

		u64 cap = 0;

		if (std::FILE* f = std::fopen("/proc/sys/vm/max_map_count", "r"))
		{
			unsigned long long value = 0;

			if (std::fscanf(f, "%llu", &value) == 1)
			{
				cap = value;
			}

			std::fclose(f);
		}

		std::vector<std::pair<u32, std::string>> top;
		top.reserve(groups.size());

		for (auto& [name, count] : groups)
		{
			top.emplace_back(count, name);
		}

		const usz shown = std::min<usz>(top.size(), 3);
		std::partial_sort(top.begin(), top.begin() + shown, top.end(), [](const auto& a, const auto& b) { return a.first > b.first; });

		std::string result = cap ? fmt::format("%u of %u", total, cap) : fmt::format("%u (cap unreadable)", total);

		for (usz i = 0; i < shown; i++)
		{
			fmt::append(result, "%s%s %u", i ? ", " : "; most: ", top[i].second, top[i].first);
		}

		return result;
	}

	// ARMSX3: where the process's resident memory is, by what is mapped: RSS and swap summed per
	// mapping name from /proc/self/smaps, largest five. Says whether growth is GPU buffers the
	// driver mapped (/dev/mali0, /dev/kgsl-3d0, dmabuf), the C heap (anon:scudo:*), or something
	// else. Reading smaps costs the kernel time per mapping, so perf_monitor only asks when the
	// process has grown.
	std::string memory_rss_census()
	{
		std::FILE* smaps = std::fopen("/proc/self/smaps", "r");

		if (!smaps)
		{
			return "unreadable";
		}

		struct group
		{
			u64 rss_kb = 0;
			u64 swap_kb = 0;
			u64 size_kb = 0;
			u32 maps = 0;
		};

		std::unordered_map<std::string, group> groups;
		group* current = nullptr;
		char line[1024];
		bool line_start = true;

		while (std::fgets(line, sizeof(line), smaps))
		{
			const usz length = std::strlen(line);
			const bool starts_line = line_start;
			line_start = length && line[length - 1] == '\n';

			if (!starts_line)
			{
				continue;
			}

			unsigned long long kb = 0;

			if (std::strncmp(line, "Rss:", 4) == 0)
			{
				if (current && std::sscanf(line + 4, "%llu", &kb) == 1) current->rss_kb += kb;
				continue;
			}

			if (std::strncmp(line, "Swap:", 5) == 0)
			{
				if (current && std::sscanf(line + 5, "%llu", &kb) == 1) current->swap_kb += kb;
				continue;
			}

			if (std::strncmp(line, "Size:", 5) == 0)
			{
				if (current && std::sscanf(line + 5, "%llu", &kb) == 1) current->size_kb += kb;
				continue;
			}

			// A mapping header starts with a hex address range; every other line is "Field: value"
			const char* dash = std::strchr(line, '-');
			const char* colon = std::strchr(line, ':');
			if (!dash || (colon && colon < dash) || !std::isxdigit(static_cast<unsigned char>(line[0])))
			{
				continue;
			}

			// address perms offset dev inode [pathname]
			const char* p = line;
			for (int field = 0; field < 5 && *p; field++)
			{
				while (*p == ' ')
					p++;
				while (*p && *p != ' ' && *p != '\n')
					p++;
			}
			while (*p == ' ')
				p++;

			std::string_view name(p, std::strcspn(p, "\n"));
			current = &groups[std::string(name.empty() ? std::string_view("anon") : name.substr(0, 60))];
			current->maps++;
		}

		std::fclose(smaps);

		std::vector<std::pair<u64, std::string>> top;
		top.reserve(groups.size());
		u64 total_kb = 0, total_swap_kb = 0;

		for (auto& [name, g] : groups)
		{
			top.emplace_back(g.rss_kb + g.swap_kb, name);
			total_kb += g.rss_kb;
			total_swap_kb += g.swap_kb;
		}

		const usz shown = std::min<usz>(top.size(), 5);
		std::partial_sort(top.begin(), top.begin() + shown, top.end(), [](const auto& a, const auto& b) { return a.first > b.first; });

		// The kernel's own split. GPU memory a driver maps with PFN mappings counts here but shows
		// as no RSS in smaps, so a big gap between VmRSS and the smaps total below is that.
		std::string status;
		if (std::FILE* f = std::fopen("/proc/self/status", "r"))
		{
			while (std::fgets(line, sizeof(line), f))
			{
				for (const char* key : {"VmRSS:", "RssAnon:", "RssFile:", "RssShmem:", "VmSwap:"})
				{
					unsigned long long value = 0;
					const usz len = std::strlen(key);
					if (std::strncmp(line, key, len) == 0 && std::sscanf(line + len, "%llu", &value) == 1)
					{
						fmt::append(status, "%s%.*s %llu MB", status.empty() ? "" : ", ", static_cast<int>(len - 1), key, value / 1024);
					}
				}
			}
			std::fclose(f);
		}

		std::string result = fmt::format("kernel: %s; smaps: RSS %llu MB + swap %llu MB", status, total_kb / 1024, total_swap_kb / 1024);

		// GPU driver mappings by mapped size, whatever their RSS says
		for (const char* gpu : {"/dev/mali0", "/dev/kgsl-3d0"})
		{
			if (const auto it = groups.find(gpu); it != groups.end())
			{
				fmt::append(result, "; %s mapped %llu MB in %u maps (RSS %llu MB)", gpu, it->second.size_kb / 1024, it->second.maps, it->second.rss_kb / 1024);
			}
		}

		result += ";";

		for (usz i = 0; i < shown; i++)
		{
			const auto& g = groups[top[i].second];
			fmt::append(result, "%s %s %llu MB (+%llu MB swap, %u maps)", i ? "," : "", top[i].second,
				g.rss_kb / 1024, g.swap_kb / 1024, g.maps);
		}

		return result;
	}
#endif

	bool memory_lock(void* pointer, usz size)
	{
		if (!size)
		{
			return true;
		}

#ifdef _WIN32
		return ::VirtualLock(pointer, size);
#else
		return !::mlock(pointer, size);
#endif
	}

	void* memory_map_fd([[maybe_unused]] native_handle fd, [[maybe_unused]] usz size, [[maybe_unused]] protection prot)
	{
#ifdef _WIN32
		// TODO
		return nullptr;
#else
		const auto result = ::mmap(nullptr, size, +prot, MAP_SHARED, fd, 0);

		if (result == reinterpret_cast<void*>(uptr{umax}))
		{
			[[unlikely]] return nullptr;
		}

		return result;
#endif
	}

	shm::shm(u64 size, u32 flags)
		: m_flags(flags)
		, m_size(utils::align(size, 0x10000))
	{
#ifdef _WIN32
		const ULARGE_INTEGER max_size{ .QuadPart = m_size };
		m_handle = ensure(::CreateFileMappingW(INVALID_HANDLE_VALUE, nullptr, PAGE_EXECUTE_READWRITE, max_size.HighPart, max_size.LowPart, nullptr));
#elif defined(__linux__) || defined(__FreeBSD__)
		m_file = -1;

		// Try to use 2MB pages for 2M-aligned shm
		if constexpr (c_mfd_huge_2mb != 0)
		{
			if (m_size % 0x200000 == 0 && flags & 2)
			{
				m_file = ::memfd_create_("2M", c_mfd_huge_2mb);
			}
		}

		if (m_file == -1)
		{
			m_file = ::memfd_create_("", 0);
		}

		ensure(m_file >= 0);
		ensure(::ftruncate(m_file, m_size) >= 0);
#else
#ifdef __APPLE__
		// The iOS sandbox refuses shm_open whatever the name length, so the container rung opens a file instead.
		if (shm_backend() == shm_backend_kind::container_file)
		{
			const std::string path = shm_container_dir() + "rpcs3-mem-" + std::to_string(reinterpret_cast<u64>(this)) + ".tmp";

			while ((m_file = ::open(path.c_str(), O_RDWR | O_CREAT | O_EXCL, S_IWUSR | S_IRUSR)) == -1)
			{
				if (errno == EMFILE)
				{
					fmt::throw_exception("Too many open files. Raise the limit and try again.");
				}

				// A leftover from a crashed run at the same address: unlink and retry.
				ensure(errno == EEXIST);
				ensure(::unlink(path.c_str()) >= 0);
			}

			// Unlinked at once, so nothing is left behind if this process dies.
			ensure(::unlink(path.c_str()) >= 0);
		}
		else
		{
			const std::string name = "/rpcs3-mem-" + std::to_string(reinterpret_cast<u64>(this));

			while ((m_file = ::shm_open(name.c_str(), O_RDWR | O_CREAT | O_EXCL, S_IWUSR | S_IRUSR)) == -1)
			{
				if (errno == EMFILE)
				{
					fmt::throw_exception("Too many open files. Raise the limit and try again.");
				}

				ensure(errno == EEXIST);
			}

			ensure(::shm_unlink(name.c_str()) >= 0);
		}

#else
		const std::string name = "/rpcs3-mem-" + std::to_string(reinterpret_cast<u64>(this));

		while ((m_file = ::shm_open(name.c_str(), O_RDWR | O_CREAT | O_EXCL, S_IWUSR | S_IRUSR)) == -1)
		{
			if (errno == EMFILE)
			{
				fmt::throw_exception("Too many open files. Raise the limit and try again.");
			}

			ensure(errno == EEXIST);
		}

		ensure(::shm_unlink(name.c_str()) >= 0);
#endif
		ensure(::ftruncate(m_file, m_size) >= 0);
#endif
	}

	shm::shm(u64 size, const std::string& storage)
		: m_size(utils::align(size, 0x10000))
	{
#ifdef _WIN32
		fs::file f;

		auto open_with_cleanup = [](fs::file& f, const std::string& path)
		{
			f.close();

			for (u32 i = 1; i <= 3; i++)
			{
				// Cleanup
				fs::remove_file(fmt::format("%s.%d.tmp", path, i));
			}

			for (u32 try_count = 3, i = 0; !f && i < try_count; i++, ::Sleep(100))
			{
				// Bug workaround: removing old file may be safer than rewriting it
				if (!fs::remove_file(path) && fs::g_tls_error != fs::error::noent)
				{
					// Try MoveFile
					fs::rename(path, fmt::format("%s.%d.tmp", path, i + 1), true);
				}

				if (f.open(path, fs::read + fs::write + fs::create + fs::excl))
				{
					return true;
				}

				if (fs::g_tls_error != fs::error::exist && fs::g_tls_error != fs::error::acces)
				{
					return false;
				}
			}

			return false;
		};

		std::string storage1 = fs::get_temp_dir();
		std::string storage2 = fs::get_cache_dir();

		if (storage.empty())
		{
			storage1 += "rpcs3_vm_sparse.tmp";
			storage2 += "rpcs3_vm_sparse.tmp";
		}
		else
		{
			storage1 += storage;
			storage2 += storage;
		}

		std::function<bool(const std::string&, HANDLE, usz)> set_sparse_and_map = [&](const std::string& storagex, HANDLE h, usz m_size) -> bool
		{
			// In case failed, revert changes and forward failure
			auto clean = [&](bool result)
			{
				if (!result)
				{
					const fs::error last_fs_error = fs::g_tls_error;
					const DWORD last_win_error = ::GetLastError();

					fs::remove_file(storagex);

					fs::g_tls_error = last_fs_error;
					::SetLastError(last_win_error);
				}

				return result;
			};

			FILE_SET_SPARSE_BUFFER arg{.SetSparse = true};
			FILE_BASIC_INFO info0{};
			ensure(clean(GetFileInformationByHandleEx(h, FileBasicInfo, &info0, sizeof(info0))));

			if ((info0.FileAttributes & FILE_ATTRIBUTE_ARCHIVE) || (~info0.FileAttributes & FILE_ATTRIBUTE_TEMPORARY))
			{
				info0.FileAttributes &= ~FILE_ATTRIBUTE_ARCHIVE;
				info0.FileAttributes |= FILE_ATTRIBUTE_TEMPORARY;
				ensure(clean(SetFileInformationByHandle(h, FileBasicInfo, &info0, sizeof(info0))));
			}

			if (DWORD bytesReturned{}; (info0.FileAttributes & FILE_ATTRIBUTE_SPARSE_FILE) || DeviceIoControl(h, FSCTL_SET_SPARSE, &arg, sizeof(arg), nullptr, 0, &bytesReturned, nullptr))
			{
				if ((info0.FileAttributes & FILE_ATTRIBUTE_SPARSE_FILE) == 0 && !storagex.empty())
				{
					// Retry once (bug workaround)
					if (!open_with_cleanup(f, storagex))
					{
						return false;
					}

					return set_sparse_and_map("", f.get_handle(), m_size);
				}

				FILE_STANDARD_INFO info;
				FILE_END_OF_FILE_INFO _eof{};
				ensure(clean(GetFileInformationByHandleEx(h, FileStandardInfo, &info, sizeof(info))));
				ensure(clean(GetFileSizeEx(h, &_eof.EndOfFile)));

				if (info.AllocationSize.QuadPart && _eof.EndOfFile.QuadPart == static_cast<LONGLONG>(m_size))
				{
					// Truncate file since it may be dirty (fool-proof)
					DWORD ret = 0;
					FILE_ALLOCATED_RANGE_BUFFER dummy{};
					dummy.Length.QuadPart = m_size;

					if (!DeviceIoControl(h, FSCTL_QUERY_ALLOCATED_RANGES, &dummy, sizeof(dummy), nullptr, 0, &ret, 0) || ret)
					{
						_eof.EndOfFile.QuadPart = 0;
					}
				}

				if (_eof.EndOfFile.QuadPart != static_cast<LONGLONG>(m_size))
				{
					// Reset file size to 0 if it doesn't match
					_eof.EndOfFile.QuadPart = 0;
					ensure(clean(SetFileInformationByHandle(h, FileEndOfFileInfo, &_eof, sizeof(_eof))));
				}

				// It seems impossible to automatically delete file on exit when file mapping is used
				if (f.size() != m_size)
				{
					// Resize the file gradually (bug workaround)
					for (usz i = 0; i < m_size / (1024 * 1024 * 256); i++)
					{
						ensure(clean(f.trunc((i + 1) * (1024 * 1024 * 256))));
					}

					ensure(clean(f.trunc(m_size)));
				}

				m_handle = ::CreateFileMappingW(f.get_handle(), nullptr, PAGE_READWRITE, 0, 0, nullptr);
				if (clean(!m_handle))
				{
					ensure(storagex == storage1);
					return false;
				}

				return true;
			}

			return false;
		};

		// Attempt to remove from secondary storage in case this succeeds
		fs::remove_file(storage2);

		if (!open_with_cleanup(f, storage1) || !set_sparse_and_map(storage1, f.get_handle(), m_size))
		{
			// Attempt to remove from main storage in case this succeeds
			f.close();
			fs::remove_file(storage1);

			// Fallback storage
			ensure(open_with_cleanup(f, storage2));

			if (!set_sparse_and_map(storage2, f.get_handle(), m_size))
			{
				MessageBoxW(0, L"Failed to initialize sparse file.\nCan't find a filesystem with sparse file support (NTFS).", L"RPCS3", MB_ICONERROR);
			}

			m_storage = std::move(storage2);
		}
		else
		{
			m_storage = std::move(storage1);
		}
#else

#ifdef __linux__
#ifdef ANDROID
		if constexpr (constexpr char c = '?')
#else
		if (const char c = fs::file("/proc/sys/vm/overcommit_memory").read<char>(); c == '0' || c == '1')
#endif
		{
			// Simply use memfd for overcommit memory
			m_file = ensure(::memfd_create_("", 0), FN(x >= 0));
			ensure(::ftruncate(m_file, m_size) >= 0);
			return;
		}
		else
		{
			fprintf(stderr, "Reading /proc/sys/vm/overcommit_memory: %c", c);
		}
#else
		int vm_overcommit = 0;

#if defined(__NetBSD__) || defined(__APPLE__)
		// Always ON
		vm_overcommit = 0;
#ifdef __APPLE__
		// A non-zero answer takes the open-then-unlink storage path below when the container rung is in use.
		vm_overcommit = shm_backend() == shm_backend_kind::container_file ? -1 : 0;
#endif
#elif defined(__FreeBSD__)
		auto vm_sz = sizeof(int);
		int mib[2]{CTL_VM, VM_OVERCOMMIT};
		if (::sysctl(mib, 2, &vm_overcommit, &vm_sz, NULL, 0) != 0)
			vm_overcommit = -1;
#else
		vm_overcommit = -1;
#endif

		if ((vm_overcommit & 3) == 0)
		{
#if defined(__FreeBSD__)
			m_file = ensure(::memfd_create_("", 0), FN(x >= 0));
#else
			const std::string name = "/rpcs3-mem2-" + std::to_string(reinterpret_cast<u64>(this));

			while ((m_file = ::shm_open(name.c_str(), O_RDWR | O_CREAT | O_EXCL, S_IWUSR | S_IRUSR)) == -1)
			{
				if (errno == EMFILE)
				{
					fmt::throw_exception("Too many open files. Raise the limit and try again.");
				}

				ensure(errno == EEXIST);
			}

			ensure(::shm_unlink(name.c_str()) >= 0);
#endif
			ensure(::ftruncate(m_file, m_size) >= 0);
			return;
		}
#endif

		if (!storage.empty())
		{
			m_file = ::open(storage.c_str(), O_RDWR | O_CREAT, S_IWUSR | S_IRUSR);
			::unlink(storage.c_str());
		}
		else
		{
			std::string storage = fs::get_cache_dir() + "rpcs3_vm_sparse.tmp";
			m_file = ::open(storage.c_str(), O_RDWR | O_CREAT, S_IWUSR | S_IRUSR);
			::unlink(storage.c_str());
		}

		ensure(m_file >= 0);
		struct ::stat stats;
		ensure(::fstat(m_file, &stats) >= 0);

		if (!(stats.st_size ^ m_size) && !stats.st_blocks)
		{
			// Already initialized
			return;
		}

		// Truncate file since it may be dirty (fool-proof)
		ensure(::ftruncate(m_file, 0) >= 0);
		ensure(::ftruncate(m_file, 0x100000) >= 0);
		stats.st_size = 0x100000;

#ifdef SEEK_DATA
		errno = EINVAL;
		if (stats.st_blocks * 512 >= 0x100000 && ::lseek(m_file, 0, SEEK_DATA) ^ stats.st_size && errno != ENXIO)
		{
			fmt::throw_exception("Failed to initialize sparse file in '%s'\n"
				"It seems this filesystem doesn't support sparse files (%d).\n",
				storage.empty() ? fs::get_cache_dir().c_str() : storage.c_str(), +errno);
		}
#endif

		if (stats.st_size ^ m_size)
		{
			// Fix file size
			ensure(::ftruncate(m_file, m_size) >= 0);
		}
#endif
	}

	shm::~shm()
	{
		this->unmap_self();

#ifdef _WIN32
		::CloseHandle(m_handle);
#else
		::close(m_file);
#endif

		if (!m_storage.empty())
			fs::remove_file(m_storage);
	}

	u8* shm::map(void* ptr, protection prot, bool cow) const
	{
#ifdef _WIN32
		DWORD access = FILE_MAP_WRITE;
		switch (prot)
		{
		case protection::rw:
		case protection::ro:
		case protection::no:
			break;
		case protection::wx:
		case protection::rx:
			access |= FILE_MAP_EXECUTE;
			break;
		}

		if (cow)
		{
			access |= FILE_MAP_COPY;
		}

		if (auto ret = static_cast<u8*>(::MapViewOfFileEx(m_handle, access, 0, 0, m_size, ptr)))
		{
			if (prot != protection::rw && prot != protection::wx)
			{
				DWORD old;
				if (!::VirtualProtect(ret, m_size, +prot, &old))
				{
					::UnmapViewOfFile(ret);
					return nullptr;
				}
			}

			return ret;
		}

		return nullptr;
#else
		const u64 ptr64 = reinterpret_cast<u64>(ptr) & -0x10000;

		if (ptr64)
		{
			const auto result = ::mmap(reinterpret_cast<void*>(ptr64), m_size, +prot, (cow ? MAP_PRIVATE : MAP_SHARED) | MAP_FIXED, m_file, 0);

			return reinterpret_cast<u8*>(result);
		}
		else
		{
			const u64 res64 = reinterpret_cast<u64>(::mmap(reinterpret_cast<void*>(ptr64), m_size + 0xf000, PROT_NONE, MAP_ANON | MAP_PRIVATE, -1, 0));

			const u64 aligned = utils::align(res64, 0x10000);
			const auto result = ::mmap(reinterpret_cast<void*>(aligned), m_size, +prot, (cow ? MAP_PRIVATE : MAP_SHARED) | MAP_FIXED, m_file, 0);

			// Now cleanup remnants
			if (aligned > res64)
			{
				ensure(::munmap(reinterpret_cast<void*>(res64), aligned - res64) == 0);
			}

			if (aligned < res64 + 0xf000)
			{
				ensure(::munmap(reinterpret_cast<void*>(aligned + m_size), (res64 + 0xf000) - (aligned)) == 0);
			}

			return reinterpret_cast<u8*>(result);
		}
#endif
	}

	u8* shm::try_map(void* ptr, protection prot, bool cow) const
	{
		// Non-null pointer shall be specified
		const auto target = ensure(reinterpret_cast<u8*>(reinterpret_cast<u64>(ptr) & -0x10000));

#ifdef _WIN32
		return this->map(target, prot, cow);
#else
		const auto result = reinterpret_cast<u8*>(::mmap(reinterpret_cast<void*>(target), m_size, +prot, (cow ? MAP_PRIVATE : MAP_SHARED), m_file, 0));

		if (result == reinterpret_cast<void*>(uptr{umax}))
		{
			[[unlikely]] return nullptr;
		}

		return result;
#endif
	}

	std::pair<u8*, std::string> shm::map_critical(void* ptr, protection prot, bool cow)
	{
		const auto target = reinterpret_cast<u8*>(reinterpret_cast<u64>(ptr) & -0x10000);

#ifdef _WIN32
		::MEMORY_BASIC_INFORMATION mem{};
		if (!::VirtualQuery(target, &mem, sizeof(mem)))
		{
			return {nullptr, fmt::format("VirtualQuery() Failed with %s", fmt::win_error{GetLastError(), nullptr})};
		}

		if (mem.State != MEM_RESERVE)
		{
			return {nullptr, fmt::format("VirtualQuery() reported unexpected memory info: state=0x%x, %s", mem.State, std::as_bytes(std::span(&mem, 1)))};
		}

		const auto base = static_cast<u8*>(mem.AllocationBase);
		const auto size = mem.RegionSize + (target - base);

		if (is_memory_mappping_memory(ptr))
		{
			if (base < target && !::VirtualFree(base, target - base, MEM_RELEASE | MEM_PRESERVE_PLACEHOLDER))
			{
				return {nullptr, "Failed to split allocation base"};
			}

			if (target + m_size < base + size && !::VirtualFree(target, m_size, MEM_RELEASE | MEM_PRESERVE_PLACEHOLDER))
			{
				return {nullptr, "Failed to split allocation end"};
			}

			DWORD access = 0;

			switch (prot)
			{
			case protection::rw:
			case protection::ro:
			case protection::no:
				access = cow ? PAGE_WRITECOPY : PAGE_READWRITE;
				break;
			case protection::wx:
			case protection::rx:
				access = cow ? PAGE_EXECUTE_WRITECOPY : PAGE_EXECUTE_READWRITE;
				break;
			}

			if (MapViewOfFile3(m_handle, GetCurrentProcess(), target, 0, m_size, MEM_REPLACE_PLACEHOLDER, access, nullptr, 0))
			{
				if (prot != protection::rw && prot != protection::wx)
				{
					DWORD old;
					if (!::VirtualProtect(target, m_size, +prot, &old))
					{
						UnmapViewOfFile2(GetCurrentProcess(), target, MEM_PRESERVE_PLACEHOLDER);
						return {nullptr, "Failed to protect"};
					}
				}

				return {target, {}};
			}

			return {nullptr, "Failed to map3"};
		}

		if (!::VirtualFree(mem.AllocationBase, 0, MEM_RELEASE))
		{
			return {nullptr, "VirtualFree() failed on allocation base"};
		}

		if (base < target && !::VirtualAlloc(base, target - base, MEM_RESERVE, PAGE_NOACCESS))
		{
			return {nullptr, "VirtualAlloc() failed to reserve allocation base"};
		}

		if (target + m_size < base + size && !::VirtualAlloc(target + m_size, base + size - target - m_size, MEM_RESERVE, PAGE_NOACCESS))
		{
			return {nullptr, "VirtualAlloc() failed to reserve allocation end"};
		}
#endif
		const auto mapped_addr = this->map(target, prot, cow);

		if (!mapped_addr)
		{
			return {nullptr, "Failed to map"};
		}

		return {mapped_addr, {}};
	}

	u8* shm::map_self(protection prot)
	{
		void* ptr = m_ptr;

		for (void* mapped = nullptr; !ptr;)
		{
			if (!mapped)
			{
				mapped = this->map(nullptr, prot);

				if (!mapped)
				{
					if ((ptr = m_ptr))
					{
						break;
					}

					return nullptr;
				}
			}

			// Install mapped memory
			if (m_ptr.compare_exchange(ptr, mapped))
			{
				ptr = mapped;
			}
			else if (ptr)
			{
				// Mapped already, nothing to do.
				ensure(ptr != mapped);
				this->unmap(mapped);
			}
		}

		return static_cast<u8*>(ptr);
	}

	void shm::unmap(void* ptr) const
	{
#ifdef _WIN32
		::UnmapViewOfFile(ptr);
#else
		::munmap(ptr, m_size);
#endif
	}

	void shm::unmap_critical(void* ptr)
	{
		const auto target = reinterpret_cast<u8*>(reinterpret_cast<u64>(ptr) & -0x10000);

#ifdef _WIN32
		if (is_memory_mappping_memory(ptr))
		{
			ensure(UnmapViewOfFile2(GetCurrentProcess(), target, MEM_PRESERVE_PLACEHOLDER));

			::MEMORY_BASIC_INFORMATION mem{}, mem2{};
			ensure(::VirtualQuery(target - 1, &mem, sizeof(mem)) && ::VirtualQuery(target + m_size, &mem2, sizeof(mem2)));

			const auto size1 = mem.State == MEM_RESERVE ? target - static_cast<u8*>(mem.AllocationBase) : 0;
			const auto size2 =  mem2.State == MEM_RESERVE ? mem2.RegionSize : 0;

			if (!size1 && !size2)
			{
				return;
			}

			ensure(::VirtualFree(size1 ? mem.AllocationBase : target, m_size + size1 + size2, MEM_RELEASE | MEM_COALESCE_PLACEHOLDERS));
			return;
		}

		this->unmap(target);

		::MEMORY_BASIC_INFORMATION mem, mem2;
		if (!::VirtualQuery(target - 1, &mem, sizeof(mem)) || !::VirtualQuery(target + m_size, &mem2, sizeof(mem2)))
		{
			return;
		}

		if (mem.State == MEM_RESERVE && !::VirtualFree(mem.AllocationBase, 0, MEM_RELEASE))
		{
			return;
		}

		if (mem2.State == MEM_RESERVE && !::VirtualFree(mem2.AllocationBase, 0, MEM_RELEASE))
		{
			return;
		}

		const auto size1 = mem.State == MEM_RESERVE ? target - static_cast<u8*>(mem.AllocationBase) : 0;
		const auto size2 = mem2.State == MEM_RESERVE ? mem2.RegionSize : 0;

		if (!::VirtualAlloc(mem.State == MEM_RESERVE ? mem.AllocationBase : target, m_size + size1 + size2, MEM_RESERVE, PAGE_NOACCESS))
		{
			return;
		}
#else
		// This method is faster but leaves mapped remnants of the shm (until overwritten)
		ensure(::mprotect(target, m_size, PROT_NONE) != -1);
#endif
	}

	void shm::unmap_self()
	{
		if (auto ptr = m_ptr.exchange(nullptr))
		{
			this->unmap(ptr);
		}
	}
} // namespace utils
