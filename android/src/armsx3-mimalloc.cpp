// The core's compile threads (PPU, SPU, LLVM JIT) allocate C++ memory (operator new) from mimalloc
// instead of Android's scudo.
//
// Compiling a big game's PPU code with 8 workers (Sonic the Hedgehog, an Odin 3, 12-15) killed the
// app with 4 GB still free. LLVM makes very many small blocks; once scudo's pool for one block size
// is used up, it gives every further block of that size a mapping of its own plus a guard, and
// Android caps a process at 65,530 mappings. The crash's map held 27,565 8 KB scudo mappings, and
// the count went from 8,000 to the cap in about 35 seconds. mimalloc takes memory from the system
// in 1 GB areas and carves its blocks inside them, so the same compile holds a few dozen mappings.
//
// Every other thread keeps scudo: the core hands C++ objects (a std::string from getVersion, for
// one) to the JNI library, whose own delete is scudo's, and the first test build died at launch
// when that string came from mimalloc. Compile threads build code, not things for the app. The
// core's delete takes either: it looks up whose memory it was handed and gives it back to that
// allocator. malloc and free stay scudo's everywhere.

#include <mimalloc.h>

#include <android/log.h>

#include <algorithm>
#include <cstddef>
#include <cstdlib>
#include <cstring>
#include <new>

namespace
{
	thread_local bool t_compile_thread = false;

	void* system_new(std::size_t n, std::size_t al, bool nothrow)
	{
		n = std::max<std::size_t>(n, 1);

		for (;;)
		{
			void* p = nullptr;

			if (al <= alignof(std::max_align_t))
			{
				p = std::malloc(n);
			}
			else if (::posix_memalign(&p, std::max(al, sizeof(void*)), n) != 0)
			{
				p = nullptr;
			}

			if (p)
			{
				return p;
			}

			const auto handler = std::get_new_handler();

			if (!handler)
			{
				if (nothrow)
				{
					return nullptr;
				}

				throw std::bad_alloc();
			}

			handler();
		}
	}

	inline void* any_new(std::size_t n)
	{
		return t_compile_thread ? mi_new(n) : system_new(n, 0, false);
	}

	inline void* any_new_nothrow(std::size_t n) noexcept
	{
		if (t_compile_thread)
		{
			return mi_new_nothrow(n);
		}

		try
		{
			return system_new(n, 0, true);
		}
		catch (...)
		{
			return nullptr;
		}
	}

	inline void* any_new_aligned(std::size_t n, std::align_val_t al)
	{
		return t_compile_thread ? mi_new_aligned(n, static_cast<std::size_t>(al)) : system_new(n, static_cast<std::size_t>(al), false);
	}

	inline void* any_new_aligned_nothrow(std::size_t n, std::align_val_t al) noexcept
	{
		if (t_compile_thread)
		{
			return mi_new_aligned_nothrow(n, static_cast<std::size_t>(al));
		}

		try
		{
			return system_new(n, static_cast<std::size_t>(al), true);
		}
		catch (...)
		{
			return nullptr;
		}
	}

	// Before the first allocation in the core (its static constructors run after this one).
	__attribute__((constructor(101))) void armsx3_mimalloc_setup()
	{
		// Every 1 GB area committed when it is taken. Left to the default, a thread's first areas
		// are committed page by page with mprotect, and each change splits a mapping in two.
		mi_option_set(mi_option_arena_eager_commit, 1);
		mi_option_set(mi_option_eager_commit_delay, 0);

		mi_register_output([](const char* msg, void*)
		{
			__android_log_write(ANDROID_LOG_WARN, "mimalloc", msg);
		}, nullptr);
	}

	inline void release(void* p) noexcept
	{
		if (!p)
		{
			return;
		}

		// A lookup in mimalloc's own map of its areas, no system call.
		if (mi_is_in_heap_region(p))
		{
			mi_free(p);
		}
		else
		{
			std::free(p);
		}
	}
}

// Called by every RPCS3 thread as it names itself (thread_base::set_name, Utilities/Thread.cpp).
void armsx3_alloc_thread_named(const char* name) noexcept
{
	for (const char* prefix : {"PPUW.", "LLVM JIT", "SPUW.", "SPU Worker ", "SPU Async Compiler "})
	{
		if (std::strncmp(name, prefix, std::strlen(prefix)) == 0)
		{
			t_compile_thread = true;
			return;
		}
	}

	t_compile_thread = false;
}

void* operator new(std::size_t n) { return any_new(n); }
void* operator new[](std::size_t n) { return any_new(n); }
void* operator new(std::size_t n, const std::nothrow_t&) noexcept { return any_new_nothrow(n); }
void* operator new[](std::size_t n, const std::nothrow_t&) noexcept { return any_new_nothrow(n); }

void* operator new(std::size_t n, std::align_val_t al) { return any_new_aligned(n, al); }
void* operator new[](std::size_t n, std::align_val_t al) { return any_new_aligned(n, al); }
void* operator new(std::size_t n, std::align_val_t al, const std::nothrow_t&) noexcept { return any_new_aligned_nothrow(n, al); }
void* operator new[](std::size_t n, std::align_val_t al, const std::nothrow_t&) noexcept { return any_new_aligned_nothrow(n, al); }

void operator delete(void* p) noexcept { release(p); }
void operator delete[](void* p) noexcept { release(p); }
void operator delete(void* p, const std::nothrow_t&) noexcept { release(p); }
void operator delete[](void* p, const std::nothrow_t&) noexcept { release(p); }
void operator delete(void* p, std::size_t) noexcept { release(p); }
void operator delete[](void* p, std::size_t) noexcept { release(p); }

void operator delete(void* p, std::align_val_t) noexcept { release(p); }
void operator delete[](void* p, std::align_val_t) noexcept { release(p); }
void operator delete(void* p, std::align_val_t, const std::nothrow_t&) noexcept { release(p); }
void operator delete[](void* p, std::align_val_t, const std::nothrow_t&) noexcept { release(p); }
void operator delete(void* p, std::size_t, std::align_val_t) noexcept { release(p); }
void operator delete[](void* p, std::size_t, std::align_val_t) noexcept { release(p); }
