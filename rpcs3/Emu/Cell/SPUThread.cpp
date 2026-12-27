#include "stdafx.h"
#include <charconv>
#include <cstring>
#include "Utilities/JIT.h"
#include "Utilities/date_time.h"
#ifdef __APPLE__
#include <TargetConditionals.h>
#endif
#include "Emu/Memory/vm.h"
#include "Emu/Memory/vm_ptr.h"
#include "Emu/Memory/vm_reservation.h"

#include "Loader/ELF.h"
#include "Emu/VFS.h"
#include "Emu/IdManager.h"
#include "Emu/System.h"
#include "Emu/perf_meter.hpp"
#include "Emu/Cell/PPUThread.h"
#include "Emu/Cell/ErrorCodes.h"
#include "Emu/Cell/lv2/sys_spu.h"
#include "Emu/Cell/lv2/sys_event_flag.h"
#include "Emu/Cell/lv2/sys_event.h"
#include "Emu/Cell/lv2/sys_interrupt.h"
#include "Emu/Cell/lv2/sys_mmapper.h"

#include "Emu/Cell/SPUDisAsm.h"
#include "Emu/Cell/SPUAnalyser.h"
#include "Emu/Cell/SPUThread.h"
#include "Emu/RSX/rsx_profiler.h"
#include "Emu/Cell/SPURecompiler.h"
#include "Emu/Cell/timers.hpp"
#include "Emu/arcade_log.h"

#include "Emu/RSX/Core/RSXReservationLock.hpp"

#ifdef __linux__
#include <sys/prctl.h>
#endif
#include <cmath>
#include <cfenv>
#include <thread>
#include <unordered_map>
#include <shared_mutex>
#include <span>
#include "util/vm.hpp"
#include "util/asm.hpp"
#include "util/v128.hpp"
#include "util/simd.hpp"
#include "util/sysinfo.hpp"
#include "util/serialization.hpp"

#if defined(ARCH_X64)
#ifdef _MSC_VER
#include <intrin.h>
#include <immintrin.h>
#else
#include <x86intrin.h>
#endif
#endif

// LUTs for SPU instructions

const u32 spu_frest_fraction_lut[32] =
{
	0x7FFBE0, 0x7F87A6, 0x70EF72, 0x708B40, 0x638B12, 0x633AEA, 0x5792C4, 0x574AA0,
	0x4CCA7E, 0x4C9262, 0x430A44, 0x42D62A, 0x3A2E12, 0x39FDFA, 0x3215E4, 0x31F1D2,
	0x2AA9BE, 0x2A85AC, 0x23D59A, 0x23BD8E, 0x1D8576, 0x1D8576, 0x17AD5A, 0x17AD5A,
	0x124543, 0x124543, 0x0D392D, 0x0D392D, 0x08851A, 0x08851A, 0x041D07, 0x041D07
};

const u32 spu_frest_exponent_lut[256] =
{
	0x7F800000, 0x7E000000, 0x7D800000, 0x7D000000, 0x7C800000, 0x7C000000, 0x7B800000, 0x7B000000, 0x7A800000, 0x7A000000, 0x79800000, 0x79000000, 0x78800000, 0x78000000, 0x77800000, 0x77000000,
	0x76800000, 0x76000000, 0x75800000, 0x75000000, 0x74800000, 0x74000000, 0x73800000, 0x73000000, 0x72800000, 0x72000000, 0x71800000, 0x71000000, 0x70800000, 0x70000000, 0x6F800000, 0x6F000000,
	0x6E800000, 0x6E000000, 0x6D800000, 0x6D000000, 0x6C800000, 0x6C000000, 0x6B800000, 0x6B000000, 0x6A800000, 0x6A000000, 0x69800000, 0x69000000, 0x68800000, 0x68000000, 0x67800000, 0x67000000,
	0x66800000, 0x66000000, 0x65800000, 0x65000000, 0x64800000, 0x64000000, 0x63800000, 0x63000000, 0x62800000, 0x62000000, 0x61800000, 0x61000000, 0x60800000, 0x60000000, 0x5F800000, 0x5F000000,
	0x5E800000, 0x5E000000, 0x5D800000, 0x5D000000, 0x5C800000, 0x5C000000, 0x5B800000, 0x5B000000, 0x5A800000, 0x5A000000, 0x59800000, 0x59000000, 0x58800000, 0x58000000, 0x57800000, 0x57000000,
	0x56800000, 0x56000000, 0x55800000, 0x55000000, 0x54800000, 0x54000000, 0x53800000, 0x53000000, 0x52800000, 0x52000000, 0x51800000, 0x51000000, 0x50800000, 0x50000000, 0x4F800000, 0x4F000000,
	0x4E800000, 0x4E000000, 0x4D800000, 0x4D000000, 0x4C800000, 0x4C000000, 0x4B800000, 0x4B000000, 0x4A800000, 0x4A000000, 0x49800000, 0x49000000, 0x48800000, 0x48000000, 0x47800000, 0x47000000,
	0x46800000, 0x46000000, 0x45800000, 0x45000000, 0x44800000, 0x44000000, 0x43800000, 0x43000000, 0x42800000, 0x42000000, 0x41800000, 0x41000000, 0x40800000, 0x40000000, 0x3F800000, 0x3F000000,
	0x3E800000, 0x3E000000, 0x3D800000, 0x3D000000, 0x3C800000, 0x3C000000, 0x3B800000, 0x3B000000, 0x3A800000, 0x3A000000, 0x39800000, 0x39000000, 0x38800000, 0x38000000, 0x37800000, 0x37000000,
	0x36800000, 0x36000000, 0x35800000, 0x35000000, 0x34800000, 0x34000000, 0x33800000, 0x33000000, 0x32800000, 0x32000000, 0x31800000, 0x31000000, 0x30800000, 0x30000000, 0x2F800000, 0x2F000000,
	0x2E800000, 0x2E000000, 0x2D800000, 0x2D000000, 0x2C800000, 0x2C000000, 0x2B800000, 0x2B000000, 0x2A800000, 0x2A000000, 0x29800000, 0x29000000, 0x28800000, 0x28000000, 0x27800000, 0x27000000,
	0x26800000, 0x26000000, 0x25800000, 0x25000000, 0x24800000, 0x24000000, 0x23800000, 0x23000000, 0x22800000, 0x22000000, 0x21800000, 0x21000000, 0x20800000, 0x20000000, 0x1F800000, 0x1F000000,
	0x1E800000, 0x1E000000, 0x1D800000, 0x1D000000, 0x1C800000, 0x1C000000, 0x1B800000, 0x1B000000, 0x1A800000, 0x1A000000, 0x19800000, 0x19000000, 0x18800000, 0x18000000, 0x17800000, 0x17000000,
	0x16800000, 0x16000000, 0x15800000, 0x15000000, 0x14800000, 0x14000000, 0x13800000, 0x13000000, 0x12800000, 0x12000000, 0x11800000, 0x11000000, 0x10800000, 0x10000000, 0x0F800000, 0x0F000000,
	0x0E800000, 0x0E000000, 0x0D800000, 0x0D000000, 0x0C800000, 0x0C000000, 0x0B800000, 0x0B000000, 0x0A800000, 0x0A000000, 0x09800000, 0x09000000, 0x08800000, 0x08000000, 0x07800000, 0x07000000,
	0x06800000, 0x06000000, 0x05800000, 0x05000000, 0x04800000, 0x04000000, 0x03800000, 0x03000000, 0x02800000, 0x02000000, 0x01800000, 0x01000000, 0x00800000, 0x00000000, 0x00000000, 0x00000000
};

const u32 spu_frsqest_fraction_lut[64] =
{
	0x350160, 0x34E954, 0x2F993D, 0x2F993D, 0x2AA523, 0x2AA523, 0x26190D, 0x26190D, 0x21E4F9, 0x21E4F9, 0x1E00E9, 0x1E00E9, 0x1A5CD9, 0x1A5CD9, 0x16F8CB, 0x16F8CB,
	0x13CCC0, 0x13CCC0, 0x10CCB3, 0x10CCB3, 0x0E00AA, 0x0E00AA, 0x0B58A1, 0x0B58A1, 0x08D498, 0x08D498, 0x067491, 0x067491, 0x043089, 0x043089, 0x020C83, 0x020C83,
	0x7FFDF4, 0x7FD1DE, 0x7859C8, 0x783DBA, 0x71559C, 0x71559C, 0x6AE57C, 0x6AE57C, 0x64F561, 0x64F561, 0x5F7149, 0x5F7149, 0x5A4D33, 0x5A4D33, 0x55811F, 0x55811F,
	0x51050F, 0x51050F, 0x4CC8FE, 0x4CC8FE, 0x48D0F0, 0x48D0F0, 0x4510E4, 0x4510E4, 0x4180D7, 0x4180D7, 0x3E24CC, 0x3E24CC, 0x3AF4C3, 0x3AF4C3, 0x37E8BA, 0x37E8BA
};

const u32 spu_frsqest_exponent_lut[256] =
{
	0x7F800000, 0x5E800000, 0x5E800000, 0x5E000000, 0x5E000000, 0x5D800000, 0x5D800000, 0x5D000000, 0x5D000000, 0x5C800000, 0x5C800000, 0x5C000000, 0x5C000000, 0x5B800000, 0x5B800000, 0x5B000000,
	0x5B000000, 0x5A800000, 0x5A800000, 0x5A000000, 0x5A000000, 0x59800000, 0x59800000, 0x59000000, 0x59000000, 0x58800000, 0x58800000, 0x58000000, 0x58000000, 0x57800000, 0x57800000, 0x57000000,
	0x57000000, 0x56800000, 0x56800000, 0x56000000, 0x56000000, 0x55800000, 0x55800000, 0x55000000, 0x55000000, 0x54800000, 0x54800000, 0x54000000, 0x54000000, 0x53800000, 0x53800000, 0x53000000,
	0x53000000, 0x52800000, 0x52800000, 0x52000000, 0x52000000, 0x51800000, 0x51800000, 0x51000000, 0x51000000, 0x50800000, 0x50800000, 0x50000000, 0x50000000, 0x4F800000, 0x4F800000, 0x4F000000,
	0x4F000000, 0x4E800000, 0x4E800000, 0x4E000000, 0x4E000000, 0x4D800000, 0x4D800000, 0x4D000000, 0x4D000000, 0x4C800000, 0x4C800000, 0x4C000000, 0x4C000000, 0x4B800000, 0x4B800000, 0x4B000000,
	0x4B000000, 0x4A800000, 0x4A800000, 0x4A000000, 0x4A000000, 0x49800000, 0x49800000, 0x49000000, 0x49000000, 0x48800000, 0x48800000, 0x48000000, 0x48000000, 0x47800000, 0x47800000, 0x47000000,
	0x47000000, 0x46800000, 0x46800000, 0x46000000, 0x46000000, 0x45800000, 0x45800000, 0x45000000, 0x45000000, 0x44800000, 0x44800000, 0x44000000, 0x44000000, 0x43800000, 0x43800000, 0x43000000,
	0x43000000, 0x42800000, 0x42800000, 0x42000000, 0x42000000, 0x41800000, 0x41800000, 0x41000000, 0x41000000, 0x40800000, 0x40800000, 0x40000000, 0x40000000, 0x3F800000, 0x3F800000, 0x3F000000,
	0x3F000000, 0x3E800000, 0x3E800000, 0x3E000000, 0x3E000000, 0x3D800000, 0x3D800000, 0x3D000000, 0x3D000000, 0x3C800000, 0x3C800000, 0x3C000000, 0x3C000000, 0x3B800000, 0x3B800000, 0x3B000000,
	0x3B000000, 0x3A800000, 0x3A800000, 0x3A000000, 0x3A000000, 0x39800000, 0x39800000, 0x39000000, 0x39000000, 0x38800000, 0x38800000, 0x38000000, 0x38000000, 0x37800000, 0x37800000, 0x37000000,
	0x37000000, 0x36800000, 0x36800000, 0x36000000, 0x36000000, 0x35800000, 0x35800000, 0x35000000, 0x35000000, 0x34800000, 0x34800000, 0x34000000, 0x34000000, 0x33800000, 0x33800000, 0x33000000,
	0x33000000, 0x32800000, 0x32800000, 0x32000000, 0x32000000, 0x31800000, 0x31800000, 0x31000000, 0x31000000, 0x30800000, 0x30800000, 0x30000000, 0x30000000, 0x2F800000, 0x2F800000, 0x2F000000,
	0x2F000000, 0x2E800000, 0x2E800000, 0x2E000000, 0x2E000000, 0x2D800000, 0x2D800000, 0x2D000000, 0x2D000000, 0x2C800000, 0x2C800000, 0x2C000000, 0x2C000000, 0x2B800000, 0x2B800000, 0x2B000000,
	0x2B000000, 0x2A800000, 0x2A800000, 0x2A000000, 0x2A000000, 0x29800000, 0x29800000, 0x29000000, 0x29000000, 0x28800000, 0x28800000, 0x28000000, 0x28000000, 0x27800000, 0x27800000, 0x27000000,
	0x27000000, 0x26800000, 0x26800000, 0x26000000, 0x26000000, 0x25800000, 0x25800000, 0x25000000, 0x25000000, 0x24800000, 0x24800000, 0x24000000, 0x24000000, 0x23800000, 0x23800000, 0x23000000,
	0x23000000, 0x22800000, 0x22800000, 0x22000000, 0x22000000, 0x21800000, 0x21800000, 0x21000000, 0x21000000, 0x20800000, 0x20800000, 0x20000000, 0x20000000, 0x1F800000, 0x1F800000, 0x1F000000
};

using spu_rdata_t = decltype(spu_thread::rdata);

template <>
void fmt_class_string<mfc_atomic_status>::format(std::string& out, u64 arg)
{
	format_enum(out, arg, [](mfc_atomic_status arg)
	{
		switch (arg)
		{
		case MFC_PUTLLC_SUCCESS: return "PUTLLC";
		case MFC_PUTLLC_FAILURE: return "PUTLLC-FAIL";
		case MFC_PUTLLUC_SUCCESS: return "PUTLLUC";
		case MFC_GETLLAR_SUCCESS: return "GETLLAR";
		}

		return unknown;
	});
}

template <>
void fmt_class_string<mfc_tag_update>::format(std::string& out, u64 arg)
{
	format_enum(out, arg, [](mfc_tag_update arg)
	{
		switch (arg)
		{
		case MFC_TAG_UPDATE_IMMEDIATE: return "empty";
		case MFC_TAG_UPDATE_ANY: return "ANY";
		case MFC_TAG_UPDATE_ALL: return "ALL";
		}

		return unknown;
	});
}

template <>
void fmt_class_string<spu_type>::format(std::string& out, u64 arg)
{
	format_enum(out, arg, [](spu_type arg)
	{
		switch (arg)
		{
		case spu_type::threaded: return "Threaded";
		case spu_type::raw: return "Raw";
		case spu_type::isolated: return "Isolated";
		}

		return unknown;
	});
}

template <>
void fmt_class_string<spu_block_hash>::format(std::string& out, u64 arg)
{
	fmt::append(out, "%s", fmt::base57(be_t<u64>{arg}));

	// Print only 7 hash characters out of 11 (which covers roughly 48 bits)
	out.resize(out.size() - 4);

	// Print chunk address from lowest 16 bits
	fmt::append(out, "-0x%05x", (arg & 0xffff) * 4);
}

enum class spu_block_hash_short : u64{};

template <>
void fmt_class_string<spu_block_hash_short>::format(std::string& out, u64 arg)
{
	fmt::append(out, "%s", fmt::base57(be_t<u64>{arg}));

	// Print only 7 hash characters out of 11 (which covers roughly 48 bits)
	out.resize(out.size() - 4);
}

// Verify AVX availability for TSX transactions
static const bool s_tsx_avx = utils::has_avx();

// Threshold for when rep mosvb is expected to outperform simd copies
// The threshold will be 0xFFFFFFFF when the performance of rep movsb is expected to be bad
static const u32 s_rep_movsb_threshold = utils::get_rep_movsb_threshold();

#if defined(_M_X64)
extern "C" void __movsb(uchar*, const uchar*, size_t);
#elif defined(ARCH_X64)
static FORCE_INLINE void __movsb(unsigned char * Dst, const unsigned char * Src, size_t Size)
{
	__asm__ __volatile__
	(
		"rep; movsb" :
		[Dst] "=D" (Dst), [Src] "=S" (Src), [Size] "=c" (Size) :
		"[Dst]" (Dst), "[Src]" (Src), "[Size]" (Size)
	);
}
#else
#define s_rep_movsb_threshold umax
#define __movsb std::memcpy
#endif

#if defined(ARCH_X64)
static FORCE_INLINE bool cmp_rdata_avx(const __m256i* lhs, const __m256i* rhs)
{
#if defined(_MSC_VER) || defined(__AVX__)
	// Interleave 2 cache line accesses (optimization)
	const __m256 x0 = _mm256_xor_ps(_mm256_castsi256_ps(_mm256_loadu_si256(lhs + 0)), _mm256_castsi256_ps(_mm256_loadu_si256(rhs + 0)));
	const __m256 x2 = _mm256_xor_ps(_mm256_castsi256_ps(_mm256_loadu_si256(lhs + 2)), _mm256_castsi256_ps(_mm256_loadu_si256(rhs + 2)));
	const __m256 x1 = _mm256_xor_ps(_mm256_castsi256_ps(_mm256_loadu_si256(lhs + 1)), _mm256_castsi256_ps(_mm256_loadu_si256(rhs + 1)));
	const __m256 x3 = _mm256_xor_ps(_mm256_castsi256_ps(_mm256_loadu_si256(lhs + 3)), _mm256_castsi256_ps(_mm256_loadu_si256(rhs + 3)));
	const __m256 c0 = _mm256_or_ps(x0, x1);
	const __m256 c1 = _mm256_or_ps(x2, x3);
	const __m256 c2 = _mm256_or_ps(c0, c1);
	return _mm256_testz_si256(_mm256_castps_si256(c2), _mm256_castps_si256(c2)) != 0;
#else
	bool result = 0;
	__asm__(
		"vmovups 0*32(%[lhs]), %%ymm0;" // load
		"vmovups 2*32(%[lhs]), %%ymm2;"
		"vmovups 1*32(%[lhs]), %%ymm1;"
		"vmovups 3*32(%[lhs]), %%ymm3;"
		"vxorps 0*32(%[rhs]), %%ymm0, %%ymm0;" // compare
		"vxorps 2*32(%[rhs]), %%ymm2, %%ymm2;"
		"vxorps 1*32(%[rhs]), %%ymm1, %%ymm1;"
		"vxorps 3*32(%[rhs]), %%ymm3, %%ymm3;"
		"vorps %%ymm0, %%ymm1, %%ymm0;" // merge
		"vorps %%ymm2, %%ymm3, %%ymm2;"
		"vorps %%ymm0, %%ymm2, %%ymm0;"
		"vptest %%ymm0, %%ymm0;" // test
		"vzeroupper"
		: "=@ccz" (result)
		: [lhs] "r" (lhs)
		, [rhs] "r" (rhs)
		: "cc" // Clobber flags
		, "xmm0" // Clobber registers ymm0-ymm3 (see mov_rdata_avx)
		, "xmm1"
		, "xmm2"
		, "xmm3"
	);
	return result;
#endif
}
#endif

// Insane idea to accelerate comparisons on Neon with a fixed length
// Common ARM chips like the a78 and a715 can Perform 3 128b loads/clock
// But only execute 2 128b instructions on the ALU per clock
// To consume data any faster, we need to use ALU instructions that take 3 inputs
// Idea: compare data, filling each lane with either -1 or 0
// Then multiply each pair of comparisons together, resulting in 1 if both pairs were -1
// Accummulate those results, and compare the accumulated value to the expected count
// Benchmarks showed this to be faster even on arm machines that aren't capable of more loads than ALU operations
// Tested on Tensor G1, Snapdragon 8 gen 2, and the Snapdragon 8 Elite gen 5
#if defined(ARCH_ARM64)
static FORCE_INLINE int16x8_t cmp16_pair_accum_arm64(
	int16x8_t acc, const v128& lhs0, const v128& rhs0, const v128& lhs1, const v128& rhs1)
{
	const int16x8_t eq0 = vreinterpretq_s16_u16(vceqq_u16(static_cast<uint16x8_t>(lhs0), static_cast<uint16x8_t>(rhs0)));
	const int16x8_t eq1 = vreinterpretq_s16_u16(vceqq_u16(static_cast<uint16x8_t>(lhs1), static_cast<uint16x8_t>(rhs1)));
	return vmlaq_s16(acc, eq0, eq1);
}

#endif

#ifdef _MSC_VER
__forceinline
#endif
extern bool cmp_rdata(const spu_rdata_t& _lhs, const spu_rdata_t& _rhs)
{
#if defined(ARCH_X64)
#ifndef __AVX__
	if (s_tsx_avx) [[likely]]
#endif
	{
		return cmp_rdata_avx(reinterpret_cast<const __m256i*>(_lhs), reinterpret_cast<const __m256i*>(_rhs));
	}
#endif

	const auto lhs = reinterpret_cast<const v128*>(_lhs);
	const auto rhs = reinterpret_cast<const v128*>(_rhs);
#if defined(ARCH_ARM64)
	int16x8_t hits = vdupq_n_s16(0);
	hits = cmp16_pair_accum_arm64(hits, lhs[0], rhs[0], lhs[1], rhs[1]);
	hits = cmp16_pair_accum_arm64(hits, lhs[2], rhs[2], lhs[3], rhs[3]);
	hits = cmp16_pair_accum_arm64(hits, lhs[4], rhs[4], lhs[5], rhs[5]);
	hits = cmp16_pair_accum_arm64(hits, lhs[6], rhs[6], lhs[7], rhs[7]);

	return vaddvq_s16(hits) == 32;
#else
	const v128 a = (lhs[0] ^ rhs[0]) | (lhs[1] ^ rhs[1]);
	const v128 c = (lhs[4] ^ rhs[4]) | (lhs[5] ^ rhs[5]);
	const v128 b = (lhs[2] ^ rhs[2]) | (lhs[3] ^ rhs[3]);
	const v128 d = (lhs[6] ^ rhs[6]) | (lhs[7] ^ rhs[7]);
	const v128 r = (a | b) | (c | d);
	return gv_testz(r);
#endif
}

// The reservation paths read a 128-byte line and check a timestamp on either side of the read,
// which is only sound while the loads stay between the two timestamp reads. x86-TSO forbids the
// reordering outright; a weakly ordered machine needs the barrier spelled out, or the check can
// pass for data that belongs to a later epoch. Always true, so it can sit in a && chain.
//
// The same goes for the other side of the handshake: a comparison that finds a reservation lost
// because the line's DATA changed, with the timestamp untouched. That happens on every ordinary
// store, and it is how a sleeping SPU learns that someone wrote to it. Without a barrier after it,
// what the SPU reads next can still be served from before that change, so it acts on a wake-up
// and then sees data older than the write that woke it. Killzone 3 turned that into a black
// screen: a SPURS task woken by the PPU read a state byte of the event flag it serves as 0, failed
// its own assertion (heqi at LS 0x1cdd0) and halted, leaving main_thread waiting forever.
static FORCE_INLINE bool rdata_fence()
{
	atomic_fence_acquire();
	return true;
}

#if defined(ARCH_ARM64)
// A line another core is still writing, read with its second half landed and its first half not.
//
// The Cell and x86 both show another core's stores to one 128-byte line in the order they were
// made, so a reader that sees a later part of the line written also sees the earlier parts. AArch64
// promises no order between stores to two different cache lines, and its lines are 64 bytes, so
// the two halves of a PS3 line can become visible in either order for a moment. A snapshot taken in
// that moment matches memory as this core sees it, so the timestamp check and the second comparison
// in GETLLAR both pass.
//
// Yakuza: Dead Souls froze on exactly that. Its command-patching SPURS task reads a ring of 32-byte
// commands one 128-byte line at a time and takes a line as complete once its fourth entry is
// non-zero. One GETLLAR caught a line with entries 2 and 3 written and entries 0 and 1 still zero.
// The task moved past the line, then stopped at the first empty entry for good, and the jump in the
// RSX command buffer that a later command would have released kept the GPU waiting, and the main
// thread with it.
//
// A line whose bytes 32..63 are all zero while its second half holds data has that shape. Wait a
// few microseconds, long enough for a store still in flight to land, and compare again. Lines this
// SPU updates itself are left alone: an update that started from such a copy fails its PUTLLC and
// retries anyway, and the SPURS control block, which every kernel updates constantly, often has
// that shape.
//
// Only Yakuza: Dead Souls is known to need it, so only its five releases turn it on. The flag is
// written whenever an SPU thread is created, before the game's SPU code runs, so GETLLAR reads one
// bool, and the next game booted sets it again for itself.
static atomic_t<bool> g_spu_getllar_settle{false};

static bool spu_getllar_settle_title(std::string_view title)
{
	static constexpr std::string_view s_titles[] =
	{
		"BLUS30826"sv, "BLES01399"sv, "BLJM60316"sv, // disc
		"NPUB31509"sv, "NPEB02034"sv, // PSN
	};

	return std::find(std::begin(s_titles), std::end(s_titles), title) != std::end(s_titles);
}

static thread_local u32 s_getllar_putllc_lines[4]{};
static thread_local u32 s_getllar_putllc_next = 0;
static thread_local u32 s_getllar_settled_addr = 0;
static thread_local u32 s_getllar_settled_hash = 0;

static FORCE_INLINE bool rdata_looks_half_landed(const spu_rdata_t& _data)
{
	const auto data = reinterpret_cast<const v128*>(_data);
	return gv_testz(data[2] | data[3]) && !gv_testz((data[4] | data[5]) | (data[6] | data[7]));
}

static FORCE_INLINE bool rdata_updated_by_this_spu(u32 addr)
{
	return std::find(std::begin(s_getllar_putllc_lines), std::end(s_getllar_putllc_lines), addr) != std::end(s_getllar_putllc_lines);
}

static FORCE_INLINE void rdata_note_putllc_line(u32 addr)
{
	if (!rdata_updated_by_this_spu(addr))
	{
		s_getllar_putllc_lines[s_getllar_putllc_next++ % std::size(s_getllar_putllc_lines)] = addr;
	}
}

static void rdata_settle_wait()
{
	u64 freq = 0;
	asm volatile("mrs %0, cntfrq_el0" : "=r"(freq));

	// About 3 microseconds. A store waits for its cache line far less than that.
	const u64 stop = utils::get_tsc() + std::max<u64>(freq / 333'333, 2);

	while (utils::get_tsc() < stop)
	{
		utils::pause();
	}
}

// The 3 microsecond wait above covered nearly every case, but Yakuza: Dead Souls still froze once
// after an hour of play (tester log 62). gs_task, the task that reads the line, fetches its command
// ring one 128-byte line at a time into LS 0x37780 and takes a line as complete once entry 3's first
// word is non-zero. For that read the shape is exact: entry 3's first word set while an earlier
// 32-byte entry is still all zero means the line is still being written, however long its first
// half takes to land. That read is retried until the line is whole (up to 100 ms), instead of
// trusting a fixed wait.
static constexpr u32 c_gs_task_fetch_lsa = 0x37780;

static FORCE_INLINE bool rdata_gs_line_in_flight(const spu_rdata_t& _data)
{
	u32 entry3 = 0;
	std::memcpy(&entry3, _data + 96, sizeof(entry3));

	if (!entry3)
	{
		// gs_task does not take the line yet
		return false;
	}

	const auto data = reinterpret_cast<const v128*>(_data);
	return gv_testz(data[0] | data[1]) || gv_testz(data[2] | data[3]) || gv_testz(data[4] | data[5]);
}

static thread_local bool s_gs_waiting = false;
static thread_local u32 s_gs_wait_addr = 0;
static thread_local u64 s_gs_wait_start = 0;

static u64 rdata_tsc_to_ns(u64 ticks)
{
	u64 freq = 0;
	asm volatile("mrs %0, cntfrq_el0" : "=r"(freq));
	return freq ? ticks * 1'000'000'000 / freq : 0;
}
#endif

// SPU poll parking runs only on EA Job Manager threads ("Job Manager - Job Thread", 12-15), and on every
// SPU thread of the titles spu_poll_park_title lists. Their idle
// loops re-read unchanged memory with plain GETs: parking them took Skate 3 from 56-69% CPU to 28%.
// SPURS kernels (The Last of Us) parked 13-42% of the time and picked up each new job late, down to
// 10 fps, so they never park. The hooks stay compiled into SPU code for every game, so the SPU cache
// key does not change; only the parking is skipped. Decided per SPU thread, the first time it runs a
// DMA command: by its name, or by the job manager's own code. Games rename the threads (Madden NFL 12
// calls them "Render-Ant-Sim-Comp-Movie 1/5", FIFA 13 "Shared"), and the kernel moves between
// versions, but one of its routines is the same bytes in every one seen: at 0x3fbe0 in NHL 12 and
// Madden NFL 12, at 0x3fd28 in FIFA 13 (12-15). So it is looked for anywhere in the top 8 KB of local
// storage, where the kernel lives.
static bool spu_is_ea_job_manager(spu_thread& spu)
{
	static constexpr u8 s_routine[24] =
	{
		0x3e, 0xc2, 0x3f, 0x84, 0x30, 0xff, 0xff, 0x05, 0xb0, 0x41, 0x41, 0x84,
		0x20, 0xff, 0xff, 0x02, 0x01, 0xa0, 0x04, 0x61, 0x35, 0x00, 0x27, 0x80,
	};

	if (const auto name = spu.spu_tname.load(); name && *name == "Job Manager - Job Thread")
	{
		return true;
	}

	for (u32 lsa = SPU_LS_SIZE - 0x2000; lsa + sizeof(s_routine) <= SPU_LS_SIZE; lsa += 4)
	{
		if (std::memcmp(spu._ptr<u8>(lsa), s_routine, sizeof(s_routine)) == 0)
		{
			return true;
		}
	}

	return false;
}

// Duskdega (DUSK00001, a homebrew Twilight Princess port) runs its own SPU job workers: each one GETs its
// queue's 128-byte header, finds no new job, spins 5 us on the decrementer and GETs it again, so all six
// SPUs held a host core at 100% between jobs (12-21). For this title every SPU thread may park, and the
// gap allowed between two reads of the poll is 50 us instead of 5, since its 5 us spin sits between them.
static atomic_t<bool> g_spu_poll_park_title{false};

// Set for the Namco arcade games only: see spu_jobchain_park
static atomic_t<bool> g_spu_arcade_idle{false};

static bool spu_poll_park_title(std::string_view title)
{
	return title == "DUSK00001"sv;
}

// Each SPU thread's answer, decided at its first MFC command and kept for the thread's life. Held in a
// shared table keyed by the thread id, not in thread_local storage: libarmsx3-core is loaded with dlopen,
// so on Android every thread_local read goes through the dynamic TLS resolver, and this is asked twice on
// every MFC command of every game (about 6% of Sonic Unleashed's SPURS kernel 0 at the hub, 12-15).
// An entry is (id << 32) | answer << 1 | 1; the constructor clears the thread's slot, since ids are reused.
static std::array<atomic_t<u64>, 256> g_spu_ea_job_manager_cache{};

static usz spu_ea_cache_slot(u32 id, u32 probe)
{
	return ((id ^ (id >> 8) ^ (id >> 24)) + probe) % g_spu_ea_job_manager_cache.size();
}

static void spu_ea_cache_forget(u32 id)
{
	for (u32 probe = 0; probe < 8; probe++)
	{
		auto& e = g_spu_ea_job_manager_cache[spu_ea_cache_slot(id, probe)];

		if (const u64 v = e.load(); (v & 1) && static_cast<u32>(v >> 32) == id)
		{
			e.compare_and_swap(v, 0);
		}
	}
}

static bool spu_poll_park_thread(spu_thread& spu)
{
	const u32 id = spu.id;
	usz free_slot = umax;

	for (u32 probe = 0; probe < 8; probe++)
	{
		const usz slot = spu_ea_cache_slot(id, probe);
		const u64 v = g_spu_ea_job_manager_cache[slot].observe();

		if ((v & 1) && static_cast<u32>(v >> 32) == id) [[likely]]
		{
			return (v & 2) != 0;
		}

		if (!(v & 1) && free_slot == umax)
		{
			free_slot = slot;
		}
	}

	const bool on = g_spu_poll_park_title || spu_is_ea_job_manager(spu);
	const u64 entry = (u64{id} << 32) | (on ? 2 : 0) | 1;

	if (free_slot != umax)
	{
		g_spu_ea_job_manager_cache[free_slot].compare_and_swap(u64{0}, entry);
	}

	return on;
}

// Sonic Unleashed's SPURS kernel 0 writes one line with PUTLLUC about 320,000 times a second at the hub
// (12-15). Under accurate reservations each one forced a write page fault and took vm::writer_lock, 710 ns
// apiece and about 23% of the thread that sets the hub's pace. The game will not boot with accurate
// reservations off, so for this title only the unconditional store takes the path reservations-off games
// use: copy the line under its reservation lock and advance the timestamp, without the writer lock.
static atomic_t<bool> g_spu_light_putlluc{false};

static bool spu_light_putlluc_title(std::string_view title)
{
	static constexpr std::string_view s_titles[] =
	{
		"BLUS30244"sv, "BLES00425"sv, "BLAS50082"sv, "NPUB31204"sv, "NPEB01347"sv,
	};

	return std::find(std::begin(s_titles), std::end(s_titles), title) != std::end(s_titles);
}

// God of War III's SPUs poll shared lines with PUTLLC stores that write back the data they read.
// Under accurate reservations each such store still advanced the line's timestamp, which cancelled
// every other poller's reservation, so on a Mac they failed about a million PUTLLC per 5 seconds.
// For this game alone an unchanged write-back succeeds without touching the timestamp.
static atomic_t<bool> g_spu_noop_putllc_keeps_reservation{false};

static bool spu_noop_putllc_keeps_reservation_title(std::string_view title)
{
	static constexpr std::string_view s_titles[] =
	{
		"BCUS98111"sv, "BCES00510"sv, "BCES00799"sv, "BCJS37001"sv, "BCAS25003"sv, "BCKS15003"sv,
		// Sonic Unleashed: its SPURS kernels write back an unchanged line about 70,000 times a second
		// each on Android, so each one cancelled the others.
		"BLUS30244"sv, "BLES00425"sv, "BLAS50082"sv, "NPUB31204"sv, "NPEB01347"sv,
	};

	return std::find(std::begin(s_titles), std::end(s_titles), title) != std::end(s_titles);
}

#if defined(ARCH_X64)
static FORCE_INLINE void mov_rdata_avx(__m256i* dst, const __m256i* src)
{
#ifdef _MSC_VER
	_mm256_storeu_si256(dst + 0, _mm256_loadu_si256(src + 0));
	_mm256_storeu_si256(dst + 2, _mm256_loadu_si256(src + 2));
	_mm256_storeu_si256(dst + 1, _mm256_loadu_si256(src + 1));
	_mm256_storeu_si256(dst + 3, _mm256_loadu_si256(src + 3));
#else
	__asm__(
		"vmovdqu 0*32(%[src]), %%ymm0;" // load
		"vmovdqu %%ymm0, 0*32(%[dst]);" // store
		"vmovdqu 2*32(%[src]), %%ymm0;"
		"vmovdqu %%ymm0, 2*32(%[dst]);"
		"vmovdqu 1*32(%[src]), %%ymm0;"
		"vmovdqu %%ymm0, 1*32(%[dst]);"
		"vmovdqu 3*32(%[src]), %%ymm0;"
		"vmovdqu %%ymm0, 3*32(%[dst]);"
#ifndef __AVX__
		"vzeroupper" // Don't need in AVX mode (should be emitted automatically)
#endif
		:
		: [src] "r" (src)
		, [dst] "r" (dst)
#ifdef __AVX__
		: "ymm0" // Clobber ymm0 register (acknowledge its modification)
#else
		: "xmm0" // ymm0 is "unknown" if not compiled in AVX mode, so clobber xmm0 only
#endif
	);
#endif
}
#endif

// Check if only a single 16-bytes block has changed
// Returning its position, or -1 if that is not the situation
static inline usz scan16_rdata(const decltype(spu_thread::rdata)& _lhs, const decltype(spu_thread::rdata)& _rhs)
{
	const auto lhs = reinterpret_cast<const v128*>(_lhs);
	const auto rhs = reinterpret_cast<const v128*>(_rhs);

	u32 mask = 0;

	for (usz i = 0; i < 8; i += 4)
	{
		const u32 a = (lhs[i + 0] != rhs[i + 0]) ? 1 : 0;
		const u32 b = (lhs[i + 1] != rhs[i + 1]) ? 1 : 0;
		const u32 c = (lhs[i + 2] != rhs[i + 2]) ? 1 : 0;
		const u32 d = (lhs[i + 3] != rhs[i + 3]) ? 1 : 0;

		mask |= ((a << 0) + (b << 1) + (c << 2) + (d << 3)) << i;
	}

	if (mask && (mask & (mask - 1)) == 0)
	{
		return std::countr_zero(mask);
	}

	return umax;
}

#ifdef _MSC_VER
__forceinline
#endif
extern void mov_rdata(spu_rdata_t& _dst, const spu_rdata_t& _src)
{
#if defined(ARCH_X64)
#ifndef __AVX__
	if (s_tsx_avx) [[likely]]
#endif
	{
		mov_rdata_avx(reinterpret_cast<__m256i*>(_dst), reinterpret_cast<const __m256i*>(_src));
		return;
	}

	{
		const __m128i v0 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(_src + 0));
		const __m128i v1 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(_src + 16));
		const __m128i v2 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(_src + 32));
		const __m128i v3 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(_src + 48));
		_mm_storeu_si128(reinterpret_cast<__m128i*>(_dst + 0), v0);
		_mm_storeu_si128(reinterpret_cast<__m128i*>(_dst + 16), v1);
		_mm_storeu_si128(reinterpret_cast<__m128i*>(_dst + 32), v2);
		_mm_storeu_si128(reinterpret_cast<__m128i*>(_dst + 48), v3);
	}

	const __m128i v0 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(_src + 64));
	const __m128i v1 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(_src + 80));
	const __m128i v2 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(_src + 96));
	const __m128i v3 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(_src + 112));
	_mm_storeu_si128(reinterpret_cast<__m128i*>(_dst + 64), v0);
	_mm_storeu_si128(reinterpret_cast<__m128i*>(_dst + 80), v1);
	_mm_storeu_si128(reinterpret_cast<__m128i*>(_dst + 96), v2);
	_mm_storeu_si128(reinterpret_cast<__m128i*>(_dst + 112), v3);
#elif defined(ARCH_ARM64)
	// 16-byte granular, to match what x86 gets for free.
	//
	// This copies the 128-byte reservation line -- the GETLLAR snapshot, and the fill back into
	// live guest local store -- while another thread may be writing the source. On x86 the code
	// above is four 16-byte vector moves, so each quarter lands whole and a racing reader sees
	// either the old or the new 16 bytes. std::memcpy makes no such promise: its granularity is a
	// libc detail and AArch64 implementations mix sizes freely, so a reader can observe a line
	// stitched together from both versions. Borderlands 2's SPURS job manager streams job state
	// through exactly these lines, and every byte we captured at rest matched x86 -- which only
	// ever proved the data was identical AFTER the copy settled, never during it.
	const u8* const src_b = reinterpret_cast<const u8*>(_src);
	u8* const dst_b = reinterpret_cast<u8*>(_dst);

	const uint8x16_t v0 = vld1q_u8(src_b + 0x00);
	const uint8x16_t v1 = vld1q_u8(src_b + 0x10);
	const uint8x16_t v2 = vld1q_u8(src_b + 0x20);
	const uint8x16_t v3 = vld1q_u8(src_b + 0x30);
	const uint8x16_t v4 = vld1q_u8(src_b + 0x40);
	const uint8x16_t v5 = vld1q_u8(src_b + 0x50);
	const uint8x16_t v6 = vld1q_u8(src_b + 0x60);
	const uint8x16_t v7 = vld1q_u8(src_b + 0x70);
	vst1q_u8(dst_b + 0x00, v0);
	vst1q_u8(dst_b + 0x10, v1);
	vst1q_u8(dst_b + 0x20, v2);
	vst1q_u8(dst_b + 0x30, v3);
	vst1q_u8(dst_b + 0x40, v4);
	vst1q_u8(dst_b + 0x50, v5);
	vst1q_u8(dst_b + 0x60, v6);
	vst1q_u8(dst_b + 0x70, v7);
#else
	std::memcpy(_dst, _src, 128);
#endif
}

#ifdef __APPLE__
// ARM can show a 128-byte line's later stores first; barriers between the pairs give x86's order
extern void mov_rdata_ordered(spu_rdata_t& _dst, const spu_rdata_t& _src)
{
#if defined(ARCH_ARM64)
	const u8* const src_b = reinterpret_cast<const u8*>(_src);
	u8* const dst_b = reinterpret_cast<u8*>(_dst);

	const uint8x16_t v0 = vld1q_u8(src_b + 0x00);
	const uint8x16_t v1 = vld1q_u8(src_b + 0x10);
	const uint8x16_t v2 = vld1q_u8(src_b + 0x20);
	const uint8x16_t v3 = vld1q_u8(src_b + 0x30);
	const uint8x16_t v4 = vld1q_u8(src_b + 0x40);
	const uint8x16_t v5 = vld1q_u8(src_b + 0x50);
	const uint8x16_t v6 = vld1q_u8(src_b + 0x60);
	const uint8x16_t v7 = vld1q_u8(src_b + 0x70);
	vst1q_u8(dst_b + 0x00, v0);
	vst1q_u8(dst_b + 0x10, v1);
	__asm__ volatile("dmb ishst" ::: "memory");
	vst1q_u8(dst_b + 0x20, v2);
	vst1q_u8(dst_b + 0x30, v3);
	__asm__ volatile("dmb ishst" ::: "memory");
	vst1q_u8(dst_b + 0x40, v4);
	vst1q_u8(dst_b + 0x50, v5);
	__asm__ volatile("dmb ishst" ::: "memory");
	vst1q_u8(dst_b + 0x60, v6);
	vst1q_u8(dst_b + 0x70, v7);
#else
	mov_rdata(_dst, _src);
#endif
}
#endif
#ifdef _MSC_VER
__forceinline
#endif
extern u32 compute_rdata_hash32(const spu_rdata_t& _src)
{
	const auto rhs = reinterpret_cast<const v128*>(_src);
	const v128 a = gv_add32(rhs[0], rhs[1]);
	const v128 c = gv_add32(rhs[4], rhs[5]);
	const v128 b = gv_add32(rhs[2], rhs[3]);
	const v128 d = gv_add32(rhs[6], rhs[7]);
	const v128 r = gv_add32(gv_add32(a, b), gv_add32(c, d));
	const v128 r1 = gv_add32(r, gv_shuffle32<1, 0, 3, 2>(r));
	return r1._u32[0] + r1._u32[2];
}

#if defined(ARCH_X64)
static FORCE_INLINE void mov_rdata_nt_avx(__m256i* dst, const __m256i* src)
{
#ifdef _MSC_VER
	_mm256_stream_si256(dst + 0, _mm256_load_si256(src + 0));
	_mm256_stream_si256(dst + 2, _mm256_load_si256(src + 2));
	_mm256_stream_si256(dst + 1, _mm256_load_si256(src + 1));
	_mm256_stream_si256(dst + 3, _mm256_load_si256(src + 3));
#else
	__asm__(
		"vmovdqa 0*32(%[src]), %%ymm0;" // load
		"vmovntdq %%ymm0, 0*32(%[dst]);" // store
		"vmovdqa 2*32(%[src]), %%ymm0;"
		"vmovntdq %%ymm0, 2*32(%[dst]);"
		"vmovdqa 1*32(%[src]), %%ymm0;"
		"vmovntdq %%ymm0, 1*32(%[dst]);"
		"vmovdqa 3*32(%[src]), %%ymm0;"
		"vmovntdq %%ymm0, 3*32(%[dst]);"
#ifndef __AVX__
		"vzeroupper" // Don't need in AVX mode (should be emitted automatically)
#endif
		:
		: [src] "r" (src)
		, [dst] "r" (dst)
#ifdef __AVX__
		: "ymm0" // Clobber ymm0 register (acknowledge its modification)
#else
		: "xmm0" // ymm0 is "unknown" if not compiled in AVX mode, so clobber xmm0 only
#endif
	);
#endif
}
#endif

extern void mov_rdata_nt(spu_rdata_t& _dst, const spu_rdata_t& _src)
{
#if defined(ARCH_X64)
#ifndef __AVX__
	if (s_tsx_avx) [[likely]]
#endif
	{
		mov_rdata_nt_avx(reinterpret_cast<__m256i*>(_dst), reinterpret_cast<const __m256i*>(_src));
		return;
	}

	{
		const __m128i v0 = _mm_load_si128(reinterpret_cast<const __m128i*>(_src + 0));
		const __m128i v1 = _mm_load_si128(reinterpret_cast<const __m128i*>(_src + 16));
		const __m128i v2 = _mm_load_si128(reinterpret_cast<const __m128i*>(_src + 32));
		const __m128i v3 = _mm_load_si128(reinterpret_cast<const __m128i*>(_src + 48));
		_mm_stream_si128(reinterpret_cast<__m128i*>(_dst + 0), v0);
		_mm_stream_si128(reinterpret_cast<__m128i*>(_dst + 16), v1);
		_mm_stream_si128(reinterpret_cast<__m128i*>(_dst + 32), v2);
		_mm_stream_si128(reinterpret_cast<__m128i*>(_dst + 48), v3);
	}

	const __m128i v0 = _mm_load_si128(reinterpret_cast<const __m128i*>(_src + 64));
	const __m128i v1 = _mm_load_si128(reinterpret_cast<const __m128i*>(_src + 80));
	const __m128i v2 = _mm_load_si128(reinterpret_cast<const __m128i*>(_src + 96));
	const __m128i v3 = _mm_load_si128(reinterpret_cast<const __m128i*>(_src + 112));
	_mm_stream_si128(reinterpret_cast<__m128i*>(_dst + 64), v0);
	_mm_stream_si128(reinterpret_cast<__m128i*>(_dst + 80), v1);
	_mm_stream_si128(reinterpret_cast<__m128i*>(_dst + 96), v2);
	_mm_stream_si128(reinterpret_cast<__m128i*>(_dst + 112), v3);
#elif defined(ARCH_ARM64)
	// 16-byte granular, to match what x86 gets for free.
	//
	// This copies the 128-byte reservation line -- the GETLLAR snapshot, and the fill back into
	// live guest local store -- while another thread may be writing the source. On x86 the code
	// above is four 16-byte vector moves, so each quarter lands whole and a racing reader sees
	// either the old or the new 16 bytes. std::memcpy makes no such promise: its granularity is a
	// libc detail and AArch64 implementations mix sizes freely, so a reader can observe a line
	// stitched together from both versions. Borderlands 2's SPURS job manager streams job state
	// through exactly these lines, and every byte we captured at rest matched x86 -- which only
	// ever proved the data was identical AFTER the copy settled, never during it.
	const u8* const src_b = reinterpret_cast<const u8*>(_src);
	u8* const dst_b = reinterpret_cast<u8*>(_dst);

	const uint8x16_t v0 = vld1q_u8(src_b + 0x00);
	const uint8x16_t v1 = vld1q_u8(src_b + 0x10);
	const uint8x16_t v2 = vld1q_u8(src_b + 0x20);
	const uint8x16_t v3 = vld1q_u8(src_b + 0x30);
	const uint8x16_t v4 = vld1q_u8(src_b + 0x40);
	const uint8x16_t v5 = vld1q_u8(src_b + 0x50);
	const uint8x16_t v6 = vld1q_u8(src_b + 0x60);
	const uint8x16_t v7 = vld1q_u8(src_b + 0x70);
	vst1q_u8(dst_b + 0x00, v0);
	vst1q_u8(dst_b + 0x10, v1);
	vst1q_u8(dst_b + 0x20, v2);
	vst1q_u8(dst_b + 0x30, v3);
	vst1q_u8(dst_b + 0x40, v4);
	vst1q_u8(dst_b + 0x50, v5);
	vst1q_u8(dst_b + 0x60, v6);
	vst1q_u8(dst_b + 0x70, v7);
#else
	std::memcpy(_dst, _src, 128);
#endif
}

#if defined(_MSC_VER)
#define mwaitx_func
#define waitpkg_func
#else
#define mwaitx_func __attribute__((__target__("mwaitx")))
#define waitpkg_func __attribute__((__target__("waitpkg")))
#endif

#if defined(ARCH_X64)
// Waits for a number of TSC clock cycles in power optimized state
// Cstate is represented in bits [7:4]+1 cstate. So C0 requires bits [7:4] to be set to 0xf, C1 requires bits [7:4] to be set to 0.
template <typename T, typename... Args>
mwaitx_func static void __mwaitx(u32 cycles, u32 cstate, const void* cline, const Args&... args)
{
	constexpr u32 timer_enable = 0x2;

	// monitorx will wake if the cache line is written to, use it for reservations which fits it almost perfectly
	_mm_monitorx(const_cast<void*>(cline), 0, 0);

	// Use static function to force inline
	if (T::needs_wait(args...))
	{
		_mm_mwaitx(timer_enable, cstate, cycles);
	}
}

// First bit indicates cstate, 0x0 for C.02 state (lower power) or 0x1 for C.01 state (higher power)
waitpkg_func static void __tpause(u32 cycles, u32 cstate)
{
	const u64 tsc = utils::get_tsc() + cycles;
	_tpause(cstate, tsc);
}
#endif

namespace vm
{
	std::array<atomic_t<reservation_waiter_t, 128>, 1024> g_resrv_waiters_count{};
}

void do_cell_atomic_128_store(u32 addr, const void* to_write, bool lock_rsx = true);

extern thread_local u64 g_tls_fault_spu;

const extern spu_decoder<spu_itype> g_spu_itype;
const extern spu_decoder<spu_iflag> g_spu_iflag;

namespace vm
{
	extern atomic_t<u64, 128> g_range_lock_set[64];

	// Defined here for performance reasons
	writer_lock::~writer_lock() noexcept
	{
		// Wake the PPUs parked on this word.
		//
		// vm::passive_lock waits for g_range_lock_bits[1] to reach ZERO -- the whole word, not
		// this address -- and nothing here ever notified it, so a parked PPU could only find the
		// gap by polling: 100 busy_wait(200) spins and then a yield for a full scheduler quantum.
		// With several SPUs each taking this lock thousands of times a frame, the quiet instants
		// are short and a yielding PPU sleeps straight through them.
		//
		// Only the transition to zero can release anyone, so that is the only case that notifies
		// and the common release stays a plain clear.
		if (range_lock)
		{
			const u64 left = (g_range_lock_bits[1] &= ~(1ull << (range_lock - g_range_lock_set)));
			range_lock->release(0);

			if (!left)
			{
				g_range_lock_bits[1].notify_all();
			}

			return;
		}

		g_range_lock_bits[1].release(0);
		g_range_lock_bits[1].notify_all();
	}
}

namespace spu
{
	namespace scheduler
	{
		std::array<atomic_t<u8>, 65536> atomic_instruction_table = {};
		constexpr u32 native_jiffy_duration_us = 1500; //About 1ms resolution with a half offset

		void acquire_pc_address(spu_thread& spu, u32 pc, u32 timeout_ms, u32 max_concurrent_instructions)
		{
			const u32 pc_offset = pc >> 2;

			if (atomic_instruction_table[pc_offset].observe() >= max_concurrent_instructions)
			{
				spu.state += cpu_flag::wait + cpu_flag::temp;

				if (timeout_ms > 0)
				{
					const u64 timeout = timeout_ms * 1000u; //convert to microseconds
					const u64 start = get_system_time();
					auto remaining = timeout;

					while (atomic_instruction_table[pc_offset].observe() >= max_concurrent_instructions)
					{
						if (remaining >= native_jiffy_duration_us)
							std::this_thread::sleep_for(1ms);
						else
							std::this_thread::yield();

						const auto now = get_system_time();
						const auto elapsed = now - start;

						if (elapsed > timeout) break;
						remaining = timeout - elapsed;
					}
				}
				else
				{
					//Slight pause if function is overburdened
					const auto count = atomic_instruction_table[pc_offset].observe() * 100ull;
					busy_wait(count);
				}

				ensure(!spu.check_state());
			}

			atomic_instruction_table[pc_offset]++;
		}

		void release_pc_address(u32 pc)
		{
			const u32 pc_offset = pc >> 2;

			atomic_instruction_table[pc_offset]--;
		}

		struct concurrent_execution_watchdog
		{
			u32 pc = 0;
			bool active = false;

			concurrent_execution_watchdog(spu_thread& spu)
				:pc(spu.pc)
			{
				u32 max_concurrent_instructions = g_cfg.core.preferred_spu_threads;

				// EA's job manager (NHL 12, Skate 3 and EA's other sports games of that era) runs six
				// SPU threads that spend ~95% of their time polling one shared job list at the same few
				// DMA instructions, so each held a whole host core. On Auto, two of those threads may
				// sit at one DMA instruction at once and the rest wait their turn, which is what
				// Preferred SPU Threads 2 did for NHL 12 (whole emulator 690% -> 230% CPU, still
				// smooth). Job code is spread over many instructions and rarely waits.
				//
				// Every DMA instruction of these threads is limited, the jobs' as well as the kernel's.
				// Limiting only the kernel (top 8 KB) was tried for SSX's audio and cost NHL 12 its
				// 60 fps (50) and part of the saving (12-15). SSX, which mixes its audio in jobs on
				// these threads, turns the limit off in its database entry (Preferred SPU Threads 6).
				if (!max_concurrent_instructions && spu_poll_park_thread(spu))
				{
					max_concurrent_instructions = 2;

					static atomic_t<bool> s_logged{false};

					if (!s_logged.exchange(true))
					{
						spu_log.notice("EA job manager threads: at most 2 at one DMA instruction at a time (Preferred SPU Threads is Auto; first seen on '%s')", spu.get_name());
					}
				}

				if (max_concurrent_instructions)
				{
					acquire_pc_address(spu, pc, g_cfg.core.spu_delay_penalty, max_concurrent_instructions);
					active = true;
				}
			}

			~concurrent_execution_watchdog()
			{
				if (active)
					release_pc_address(pc);
			}
		};
	}
}

// The Killzone 3 releases the physics KD-tree guards apply to: US (BCUS98234) and EU (BCES01007),
// which run the same SPU job. Asked each time rather than cached in a static: a static is set by the
// first game to reach it in the app's lifetime, so a game booted before Killzone 3 in the same
// session turned the guards off for it. Callers test the cheap address and opcode conditions first.
bool spu_is_killzone3()
{
	const std::string& id = Emu.GetTitleID();
	return id == "BCUS98234" || id == "BCES01007";
}

std::array<u32, 2> op_branch_targets(u32 pc, spu_opcode_t op)
{
	std::array<u32, 2> res{spu_branch_target(pc + 4), umax};

	// Killzone 3 physics KD-tree traversal guard. The recompiler turns the EA-forming `a` at LS
	// 0x21238 (a r80,r108,r26 = 0x1806b650) into a two-way branch: fall through when the formed
	// address is backed, or jump to the tree's own no-work terminator 0x21458 when it is not. The
	// analyser has to see that extra edge so the terminator block and this predecessor exist. Gated
	// hard on the title and the exact opcode at the exact address. See A() in SPULLVMRecompiler.cpp.
	if (pc == 0x21238 && op.opcode == 0x1806b650) [[unlikely]]
	{
		if (spu_is_killzone3())
		{
			res[1] = 0x21458;
			return res;
		}
	}

	switch (const auto type = g_spu_itype.decode(op.opcode))
	{
	case spu_itype::BR:
	case spu_itype::BRA:
	case spu_itype::BRNZ:
	case spu_itype::BRZ:
	case spu_itype::BRHNZ:
	case spu_itype::BRHZ:
	case spu_itype::BRSL:
	case spu_itype::BRASL:
	{
		const int index = (type == spu_itype::BR || type == spu_itype::BRA || type == spu_itype::BRSL || type == spu_itype::BRASL ? 0 : 1);
		res[index] = (spu_branch_target(type == spu_itype::BRASL || type == spu_itype::BRA ? 0 : pc, op.i16));

		if (res[0] == res[1])
		{
			res[1] = umax;
		}
		else if (index == 1)
		{
			std::swap(res[0], res[1]);
		}

		break;
	}
	case spu_itype::IRET:
	case spu_itype::BI:
	case spu_itype::BISLED:
	case spu_itype::BISL:
	case spu_itype::BIZ:
	case spu_itype::BINZ:
	case spu_itype::BIHZ:
	case spu_itype::BIHNZ: // TODO (detect constant address branches, such as for interrupts enable/disable pattern)

	case spu_itype::UNK:
	{
		res[0] = umax;
		break;
	}
	default: break;
	}

	return res;
}

std::tuple<u32, std::array<u32, 3>, u32> op_register_targets(u32 /*pc*/, spu_opcode_t op)
{
	std::tuple<u32, std::array<u32, 3>, u32> result{u32{umax}, std::array<u32, 3>{128, 128, 128}, op.opcode};

	const auto type = g_spu_itype.decode(op.opcode);

	if (type & spu_itype::zregmod)
	{
		std::get<2>(result) = 0;
		return result;
	}

	std::get<0>(result) = type & spu_itype::_quadrop ? op.rt4 : op.rt;

	spu_opcode_t op_masked = op;

	if (type & spu_itype::_quadrop)
	{
		op_masked.rt4 = 0;
	}
	else
	{
		op_masked.rt = 0;
	}

	std::get<2>(result) = op_masked.opcode;

	if (auto iflags = g_spu_iflag.decode(op.opcode))
	{
		if (+iflags & +spu_iflag::use_ra)
		{
			std::get<1>(result)[0] = op.ra;
		}

		if (+iflags & +spu_iflag::use_rb)
		{
			std::get<1>(result)[1] = op.rb;
		}

		if (+iflags & +spu_iflag::use_rc)
		{
			std::get<1>(result)[2] = op.rc;
		}
	}

	return result;
}

void spu_int_ctrl_t::set(u64 ints)
{
	// leave only enabled interrupts
	ints &= mask;

	// notify if at least 1 bit was set
	if (ints && ~stat.fetch_or(ints) & ints)
	{
		std::shared_lock rlock(id_manager::g_mutex);

		if (lv2_obj::check(tag))
		{
			if (auto handler = tag->handler; lv2_obj::check(handler))
			{
				rlock.unlock();
				thread_ctrl::notify(*handler->thread);
			}
		}
	}
}

const spu_imm_table_t g_spu_imm;

spu_imm_table_t::scale_table_t::scale_table_t()
{
	for (s32 i = -155; i < 174; i++)
	{
		m_data[i + 155] = v128::fromf32p(static_cast<float>(std::exp2(i)));
	}
}

spu_imm_table_t::spu_imm_table_t()
{
	for (u32 i = 0; i < std::size(sldq_pshufb); i++)
	{
		for (u32 j = 0; j < 16; j++)
		{
			sldq_pshufb[i]._u8[j] = static_cast<u8>(j - i);
		}
	}

	for (u32 i = 0; i < std::size(srdq_pshufb); i++)
	{
		const u32 im = (0u - i) & 0x1f;

		for (u32 j = 0; j < 16; j++)
		{
			srdq_pshufb[i]._u8[j] = (j + im > 15) ? 0xff : static_cast<u8>(j + im);
		}
	}

	for (u32 i = 0; i < std::size(rldq_pshufb); i++)
	{
		for (u32 j = 0; j < 16; j++)
		{
			rldq_pshufb[i]._u8[j] = static_cast<u8>((j - i) & 0xf);
		}
	}
}

void spu_thread::dump_regs(std::string& ret, std::any& /*custom_data*/) const
{
	const system_state emu_state = Emu.GetStatus(false);
	const bool is_stopped_or_frozen = state & cpu_flag::exit || emu_state == system_state::frozen || emu_state <= system_state::stopping;
	const spu_debugger_mode mode = debugger_mode.load();

	const bool floats_only = !is_stopped_or_frozen && mode == spu_debugger_mode::is_float;
	const bool is_decimal = !is_stopped_or_frozen && mode == spu_debugger_mode::is_decimal;

	SPUDisAsm dis_asm(cpu_disasm_mode::normal, ls);

	std::vector<v128> gpr_saved(128);
	be_t<u32> rdata_saved[32]{};
	be_t<u32> lsa_saved[32]{};
	spu_mfc_cmd mfc_regs_saved{};
	u32 saved_pc = umax;
	const u8* lsa_state_ptr = nullptr;

	// Load PC, GPRs and reservation data atomically
	// We may not load the entire context atomically, but there is importance their state being intact for debugging
	do
	{
		saved_pc = pc;

		// Account for list transfer: record EAL instead
		mfc_regs_saved = ch_mfc_cmd;
		lsa_state_ptr = _ptr<const u8>(mfc_regs_saved.eal < SPU_LS_SIZE && mfc_regs_saved.eal % 8 == 0 ? mfc_regs_saved.eal : mfc_regs_saved.lsa);

		std::memcpy(gpr_saved.data(), gpr.data(), sizeof(v128) * gpr.size());
		std::memcpy(rdata_saved, rdata, sizeof(rdata));
		std::memcpy(lsa_saved, lsa_state_ptr, std::min<usz>(128, SPU_LS_SIZE - (lsa_state_ptr - _ptr<u8>(0))));
		atomic_fence_acquire();
	}
	while (saved_pc != pc || std::memcmp(rdata_saved, rdata, sizeof(rdata)) != 0 || std::memcmp(gpr_saved.data(), gpr.data(), sizeof(v128) * gpr.size()) != 0
		|| std::memcmp(&mfc_regs_saved, &ch_mfc_cmd, sizeof(mfc_regs_saved)) != 0 || std::memcmp(lsa_saved, lsa_state_ptr, std::min<usz>(128, SPU_LS_SIZE - (lsa_state_ptr - _ptr<u8>(0)))) != 0);

	for (u32 i = 0; i < 128; i++, ret += '\n')
	{
		const auto r = gpr_saved[i];

		auto [is_const, const_value] = dis_asm.try_get_const_value(i, saved_pc & ~3);

		if (const_value != r)
		{
			// Expectation of predictable code path has not been met (such as a branch directly to the instruction)
			is_const = false;
		}

		fmt::append(ret, "%s%s ", spu_reg_name[i], is_const ? "©" : ":");

		if (auto [size, dst, src] = SPUDisAsm::try_get_insert_mask_info(r); size)
		{
			// Special: insertion masks

			const std::string_view type =
				size == 1 ? "byte" :
				size == 2 ? "half" :
				size == 4 ? "word" :
				size == 8 ? "dword" : "error";

			if ((size >= 4u && !src) || (size == 2u && src == 1u) || (size == 1u && src == 3u))
			{
				fmt::append(ret, "insert -> %s[%u]", type, dst);
				continue;
			}
		}

		auto to_f64 = [](u32 bits)
		{
			const u32 abs = bits & 0x7fff'ffff;
			constexpr u32 scale = (1 << 23);
			return std::copysign(abs < scale ? 0 : std::ldexp((scale + (abs % scale)) / f64{scale}, static_cast<int>(abs >> 23) - 127), bits >> 31 ? -1 : 1);
		};

		const double array[]{to_f64(r.u32r[0]), to_f64(r.u32r[1]), to_f64(r.u32r[2]), to_f64(r.u32r[3])};

		const u32 i3 = r._u32[3];
		const bool is_packed = v128::from32p(i3) == r;

		if (floats_only)
		{
			fmt::append(ret, "%g, %g, %g, %g", array[0], array[1], array[2], array[3]);
			continue;
		}

		if (is_packed)
		{
			bool printed_error = false;

			if (i3 >> 31)
			{
				const usz old_size = ret.size();

				fmt::append(ret, "%s (0x%x)", CellError{i3}, i3);

				// Test if failed to format (appended " 0x8".. in such case)
				if (ret[old_size] == '0')
				{
					// Failed
					ret.resize(old_size);
				}
				else
				{
					printed_error = true;
				}
			}

			if (!printed_error)
			{
				// Shortand formatting
				if (is_decimal)
				{
					fmt::append(ret, "%-11d", i3);
				}
				else
				{
					fmt::append(ret, "%08x", i3);
				}
			}
		}
		else
		{
			if (is_decimal)
			{
				fmt::append(ret, "%-11d %-11d %-11d %-11d", r.u32r[0], r.u32r[1], r.u32r[2], r.u32r[3]);
			}
			else
			{
				fmt::append(ret, "%08x %08x %08x %08x", r.u32r[0], r.u32r[1], r.u32r[2], r.u32r[3]);
			}
		}

		if (i3 >= 0x80 && is_exec_code(i3, { ls, SPU_LS_SIZE }))
		{
			dis_asm.disasm(i3);
			fmt::append(ret, " -> %s", dis_asm.last_opcode);
		}

		if (std::any_of(std::begin(array), std::end(array), [](f64 v){ return v != 0; }))
		{
			if (is_packed)
			{
				fmt::append(ret, " (%g)", array[0]);
			}
			else
			{
				fmt::append(ret, " (%g, %g, %g, %g)", array[0], array[1], array[2], array[3]);
			}
		}
	}

	const auto events = ch_events.load();

	fmt::append(ret, "\nEvent Stat: 0x%x\n", events.events);
	fmt::append(ret, "Event Mask: 0x%x\n", events.mask);
	fmt::append(ret, "Event Count: %u\n", events.count);
	fmt::append(ret, "SRR0: 0x%05x\n", srr0);
	fmt::append(ret, "Stall Stat: %s\n", ch_stall_stat);
	fmt::append(ret, "Stall Mask: 0x%x\n", ch_stall_mask);
	fmt::append(ret, "Tag Stat: %s\n", ch_tag_stat);
	fmt::append(ret, "Tag Update: %s\n", mfc_tag_update{ch_tag_upd});
	fmt::append(ret, "Atomic Stat: %s\n", ch_atomic_stat); // TODO: use mfc_atomic_status formatting
	fmt::append(ret, "Interrupts: %s\n", interrupts_enabled ? "Enabled" : "Disabled");
	fmt::append(ret, "Inbound Mailbox: %s\n", ch_in_mbox);
	fmt::append(ret, "Out Mailbox: %s\n", ch_out_mbox);
	fmt::append(ret, "Out Interrupts Mailbox: %s\n", ch_out_intr_mbox);
	fmt::append(ret, "SNR config: 0x%llx\n", snr_config);
	fmt::append(ret, "SNR1: %s\n", ch_snr1);
	fmt::append(ret, "SNR2: %s\n", ch_snr2);
	fmt::append(ret, "Last WrDec: %-9d (0x%08x) (%s)\n", ch_dec_value, ch_dec_value, is_dec_frozen ? "suspend" : "running");

	if (get_type() != spu_type::threaded)
	{
		for (usz i = 0; i < int_ctrl.size(); i++)
		{
			fmt::append(ret, "Int Ctrl[%u]: stat=0x%x, mask=0x%x\n", i, +int_ctrl[i].stat, +int_ctrl[i].mask);
		}

		fmt::append(ret, "MFC Prxy Cmd: [%s written: %x]\n", mfc_prxy_cmd, mfc_prxy_write_state.all);
		fmt::append(ret, "MFC Prxy Mask: 0x%x\n", +mfc_prxy_mask);
	}

	const u32 addr = raddr;
	const u64 rtime0 = rtime;

	if (vm::check_addr(addr))
	{
		fmt::append(ret, "Reservation Addr: 0x%x\n", addr);
		fmt::append(ret, "Reservation Time: 0x%x\n", rtime0 & 0xff'ff'ff);
	}
	else if (addr)
	{
		fmt::append(ret, "Reservation Addr: 0x%x (unmapped)\n", addr);
		fmt::append(ret, "Reservation Time: 0x%x\n", rtime0 & 0xff'ff'ff);
	}
	else
	{
		fmt::append(ret, "Reservation Addr: N/A\n");
		fmt::append(ret, "Reservation Time: N/A\n");
	}

	fmt::append(ret, "Reservation Data:\n");

	for (usz i = 0; i < std::size(rdata_saved); i += 4)
	{
		fmt::append(ret, "[0x%02x] %08x %08x %08x %08x\n", i * sizeof(rdata_saved[0])
			, rdata_saved[i + 0], rdata_saved[i + 1], rdata_saved[i + 2], rdata_saved[i + 3]);
	}

	fmt::append(ret, "\nLSA Data:\n");

	for (usz i = 0; i < std::size(lsa_saved); i += 4)
	{
		fmt::append(ret, "[0x%02x] %08x %08x %08x %08x\n", i * sizeof(lsa_saved[0])
			, lsa_saved[i + 0], lsa_saved[i + 1], lsa_saved[i + 2], lsa_saved[i + 3]);
	}
}

std::string spu_thread::dump_callstack() const
{
	std::string ret;

	fmt::append(ret, "Call stack:\n=========\n0x%08x (0x0) called\n", pc);

	for (const auto& sp : dump_callstack_list())
	{
		// TODO: function addresses too
		fmt::append(ret, "> from 0x%08x (sp=0x%08x)\n", sp.first, sp.second);
	}

	return ret;
}

std::vector<std::pair<u32, u32>> spu_thread::dump_callstack_list() const
{
	std::vector<std::pair<u32, u32>> call_stack_list;

	bool first = true;

	const v128 gpr0 = gpr[0];
	const u32 _pc = pc;

	// Declare first 128-bytes as invalid for stack (common values such as 0 do not make sense here)
	for (u32 sp = gpr[1]._u32[3]; (sp & 0xF) == 0u && sp >= 0x80u && sp <= 0x3FFE0u; first = false)
	{
		v128 lr = _ref<v128>(sp + 16);

		auto is_invalid = [this](v128 v)
		{
			const u32 addr = v._u32[3] & 0x3FFFC;

			if (v != v128::from32r(addr))
			{
				// 1) Non-zero lower words are invalid (because BRSL-like instructions generate only zeroes)
				// 2) Bits normally masked out by indirect branches are considered invalid
				return true;
			}

			return !addr || !is_exec_code(addr, { ls, SPU_LS_SIZE });
		};

		if (first && lr._u32[3] != gpr0._u32[3] && !is_invalid(gpr0))
		{
			// Detect functions with no stack or before LR has been stored
			std::vector<bool> passed(_pc / 4);

			// Start with PC
			std::vector<u32> start_points{_pc};

			bool is_ok = false;
			bool all_failed = false;

			for (usz start = 0; !all_failed && start < start_points.size(); start++)
			{
				for (u32 i = start_points[start]; i < SPU_LS_SIZE;)
				{
					if (i / 4 >= passed.size())
					{
						passed.resize(i / 4 + 1);
					}
					else if (passed[i / 4])
					{
						// Already passed
						break;
					}

					passed[i / 4] = true;

					const spu_opcode_t op{_ref<u32>(i)};
					const auto type = g_spu_itype.decode(op.opcode);

					if (start == 0 && type == spu_itype::STQD && op.ra == 1u && op.rt == 0u)
					{
						// Saving LR to stack: this is indeed a new function (ok because LR has not been saved yet)
						is_ok = true;
						break;
					}

					if (type == spu_itype::LQD && op.rt == 0u)
					{
						// Loading LR from stack: this is not a leaf function
						all_failed = true;
						break;
					}

					if (type == spu_itype::UNK)
					{
						// Ignore for now
						break;
					}

					if ((type == spu_itype::BRSL || type == spu_itype::BRASL || type == spu_itype::BISL) && op.rt == 0u)
					{
						// Gave up on link before saving
						all_failed = true;
						break;
					}

					if (type & spu_itype::branch && type >= spu_itype::BI && op.ra == 0u)
					{
						// Returned
						is_ok = true;
						break;
					}

					const auto results = op_branch_targets(i, op);

					bool proceeded = false;
					for (usz res_i = 0; res_i < results.size(); res_i++)
					{
						const u32 route_pc = results[res_i];

						if (route_pc >= SPU_LS_SIZE)
						{
							continue;
						}

						if (route_pc / 4 >= passed.size())
						{
							passed.resize(route_pc / 4 + 1);
						}

						if (!passed[route_pc / 4])
						{
							if (proceeded)
							{
								// Remember next route start point
								start_points.push_back(route_pc);
							}
							else
							{
								// Next PC
								i = route_pc;
								proceeded = true;
							}
						}
					}
				}
			}

			if (is_ok && !all_failed)
			{
				// Same stack as far as we know (for now)
				call_stack_list.emplace_back(gpr0._u32[3], sp);
			}
		}

		if (!is_invalid(lr))
		{
			// TODO: function addresses too
			call_stack_list.emplace_back(lr._u32[3], sp);
		}
		else if (!first)
		{
			break;
		}

		const u32 temp_sp = _ref<u32>(sp);

		if (temp_sp <= sp)
		{
			// Ensure ascending stack frame pointers
			break;
		}

		sp = temp_sp;
	}

	return call_stack_list;
}

void spu_thread::dump_misc(std::string& ret, std::any& custom_data) const
{
	cpu_thread::dump_misc(ret, custom_data);

	struct dump_misc_data_t
	{
		u32 cpu_id = umax;
		u64 last_read_time = umax;
		u64 last_block_counter = umax;
		u64 update_count = 0;

		std::pair<u64, u64> update(u64 current_block_counter, u64 current_timestamp = get_system_time())
		{
			const u64 diff_time = current_timestamp <= last_read_time ? 0 : current_timestamp - last_read_time;
			const u64 diff_block = current_block_counter <= last_block_counter ? 0 : current_block_counter - last_block_counter;

			if (last_read_time == umax || update_count >= 1000)
			{
				last_read_time = current_timestamp;
				last_block_counter = current_block_counter;
				update_count = 0;
			}
			else if (diff_time >= 100000 && diff_block >= 100)
			{
				// Update values to measure rate (but not fully so rate can be measured later)
				last_read_time += diff_time / 10 * 9;
				last_block_counter += diff_block / 10 * 9;
				update_count++;
			}

			return {diff_time, diff_block};
		}
	};

	dump_misc_data_t* func_data = std::any_cast<dump_misc_data_t>(&custom_data);

	if (!func_data)
	{
		custom_data.reset();
		custom_data = std::make_any<dump_misc_data_t>();
		func_data = ensure(std::any_cast<dump_misc_data_t>(&custom_data));
	}

	if (func_data->cpu_id != this->id)
	{
		*func_data = {};
		func_data->cpu_id = this->id;
	}

	const u64 current_block_hash = atomic_storage<u64>::load(block_hash);
	const u64 current_block_counter = atomic_storage<u64>::load(block_counter);
	const u64 current_block_failure = atomic_storage<u64>::load(block_failure);
	const u64 current_start_time = atomic_storage<u64>::load(start_time);
	const u32 current_ch_tag_mask = atomic_storage<u32>::load(ch_tag_mask);
	const spu_mfc_cmd current_ch_mfc_cmd = ch_mfc_cmd;
	const u32 current_mfc_size = atomic_storage<u32>::load(mfc_size);
	const std::vector<spu_mfc_cmd> current_mfc_queue(mfc_queue, mfc_queue + std::min<u32>(std::size(mfc_queue), current_mfc_size));

	const auto [diff_time, diff_block] = func_data->update(current_block_counter);

	const u64 rate_of_diff = diff_block ? std::max<u64>(1, utils::rational_mul<u64>(diff_block, 1'000'000, std::max<u64>(diff_time, 1))) : 0;

	fmt::append(ret, "Block Weight: log10(%u/second): %.1f (Retreats: %u)", rate_of_diff, std::log10(std::max<u64>(rate_of_diff, 10)), current_block_failure);

	if (current_block_hash)
	{
		// Get short function hash and position in chunk
		fmt::append(ret, "\nCurrent block: %s", spu_block_hash{current_block_hash});
	}
	else if (g_cfg.core.spu_prof || g_cfg.core.spu_debug)
	{
		fmt::append(ret, "\nCurrent block: N/A");
	}

	const u32 offset = group ? SPU_FAKE_BASE_ADDR + (id & 0xffffff) * SPU_LS_SIZE : RAW_SPU_BASE_ADDR + index * RAW_SPU_OFFSET;

	fmt::append(ret, "\n[%s]", current_ch_mfc_cmd);
	fmt::append(ret, "\nLocal Storage: 0x%08x..0x%08x", offset, offset + 0x3ffff);

	// ARMSX3_SPU_LS_DUMP=1: the whole local store to a file, one per SPU per dump.
	//
	// The dump prints 128 bytes around the pc, which is enough when the code is intact and no use
	// at all when it is the thing that broke. The image says where the policy module ends, what
	// the bad transfer landed on, and what the descriptors around it hold. 256 KB per SPU, so it
	// is asked for rather than always written.
	if (const char* env = std::getenv("ARMSX3_SPU_LS_DUMP"); env && *env && *env != '0')
	{
		static atomic_t<u32> s_seq{0};

		const std::string path = fs::get_config_dir() + fmt::format("spu_ls_%x_%u.bin", id, s_seq++);

		if (fs::file out{path, fs::rewrite}; out && out.write(ls, SPU_LS_SIZE) == SPU_LS_SIZE)
		{
			fmt::append(ret, "\nLocal store written to '%s'", path);
		}
		else
		{
			fmt::append(ret, "\nLocal store could not be written to '%s' (%s)", path, fs::g_tls_error);
		}

		// And the guest memory ranges named by ARMSX3_DUMP_BIN, which otherwise only the
		// dump_threads trigger writes -- useless for a crash, which is over before anyone can
		// touch a trigger file.
		//
		// The question these answer: an SPU that dies following a pointer either read that
		// pointer from guest memory, in which case the corruption happened before it and
		// somewhere else, or computed it, in which case it is ours. The local store alone cannot
		// tell the two apart once the buffer that carried it has been recycled.
		//
		// Once per crash, not once per SPU: a dump prints every thread, and five copies of the
		// same 100 MB would be five times the wait and the same bytes.
		static atomic_t<u64> s_last_mem_dump{0};

		const u64 now = get_system_time();

		if (const u64 last = s_last_mem_dump.load(); now - last > 5'000'000 && s_last_mem_dump.compare_and_swap_test(last, now))
		{
			const char* ranges = std::getenv("ARMSX3_DUMP_BIN");
			std::string_view rest{ranges ? ranges : ""};

			while (!rest.empty())
			{
				const usz comma = rest.find(',');
				const std::string_view item = rest.substr(0, comma);
				rest = comma == umax ? std::string_view{} : rest.substr(comma + 1);

				const usz dash = item.find('-');
				u32 start = 0, end = 0;

				if (dash == umax ||
					std::from_chars(item.data(), item.data() + dash, start, 16).ec != std::errc() ||
					std::from_chars(item.data() + dash + 1, item.data() + item.size(), end, 16).ec != std::errc() ||
					end <= start)
				{
					fmt::append(ret, "\nDUMP_BIN: could not read '%s', expected start-end in hex", std::string(item));
					continue;
				}

				// Sequence in the name, like the local stores: a session hits several faults and
				// the later ones used to overwrite the memory behind the first, which is the one
				// whose local store you are reading.
				const std::string mem_path = fs::get_config_dir() + fmt::format("crash_mem_%u_%x-%x.bin", s_seq.load(), start, end);
				fs::file mem{mem_path, fs::rewrite};

				if (!mem)
				{
					fmt::append(ret, "\nDUMP_BIN: cannot write '%s' (%s)", mem_path, fs::g_tls_error);
					continue;
				}

				// Mapped pages only, each with its guest address in front of it:
				//
				//   "SPRS", then for every mapped page { u32 address, u32 length, length bytes }
				//
				// A flat image with holes for the unmapped parts only works for a range that is
				// mostly mapped. The question these dumps answer -- is the address an SPU died on
				// written down anywhere in the game's memory, or did we invent it -- needs EVERY
				// region searched, and the game holds most of its data in three 256 MB areas it
				// maps into sparsely. Flat, that is a gigabyte of mostly zeroes; this way it is
				// the few hundred MB a PS3 can actually hold.
				//
				// Read through the sudo mapping, not vm::base: a page can be readable to the
				// guest and still unreadable to us in the user mapping (locked for the RSX, under
				// a write watch), and the first one of those made write() fail with EFAULT, which
				// ensure() turns into a second fatal error -- killing the crash report for the
				// fault we were trying to record. Copy the page out first for the same reason: a
				// short read is then ours to notice rather than the kernel's to refuse.
				std::vector<u8> page_buf(0x1000);
				u32 pages_written = 0;

				mem.write("SPRS", 4);

				for (u32 page = start & ~0xfffu; page < end; page += 0x1000)
				{
					const u32 from = std::max(page, start);
					const u32 to = std::min(page + 0x1000, end);

					if (!vm::check_addr(page, vm::page_readable, 0x1000))
					{
						continue;
					}

					std::memcpy(page_buf.data(), vm::get_super_ptr<u8>(from), to - from);

					const le_t<u32> header[2]{from, to - from};
					mem.write(&header, sizeof(header));
					mem.write(page_buf.data(), to - from);
					pages_written++;
				}

				fmt::append(ret, "\nGuest memory 0x%x..0x%x: %u mapped pages (%u KB) written to '%s'",
					start, end, pages_written, pages_written * 4, mem_path);
			}
		}
	}

	if (current_start_time)
	{
		if (const auto func = current_func)
		{
			ret += "\nIn function: ";
			ret += func;
		}
		else
		{
			ret += '\n';
		}

		fmt::append(ret, "\nWaiting: %fs", (get_system_time() - current_start_time) / 1000000.);
	}
	else
	{
		ret += "\n\n";
	}

	fmt::append(ret, "\nTag Mask: 0x%08x", current_ch_tag_mask);
	fmt::append(ret, "\nMFC Queue Size: %u (max: %u)", current_mfc_size, std::size(mfc_queue));

	for (u32 i = 0; i < current_mfc_queue.size(); i++)
	{
		fmt::append(ret, "\n%s", current_mfc_queue[i]);
	}
}

void spu_thread::cpu_on_stop()
{
	if (current_func && is_stopped(state - cpu_flag::stop))
	{
		if (start_time)
		{
			ppu_log.warning("'%s' aborted (%fs)", current_func, (get_system_time() - start_time) / 1000000.);
		}
		else
		{
			ppu_log.warning("'%s' aborted", current_func);
		}

		current_func = {};
	}

	// TODO: More conditions
	if (Emu.IsStopped() && g_cfg.core.spu_debug)
	{
		std::string ret;
		dump_all(ret);
		spu_log.notice("thread context: %s", ret);
	}

	if (is_stopped(state - cpu_flag::stop))
	{
		if (stx == 0 && ftx == 0 && last_succ == 0 && last_fail == 0)
		{
			perf_log.notice("SPU thread perf stats are not available.");
		}
		else
		{
			perf_log.notice("Perf stats for transactions: success %u, failure %u", stx, ftx);
			perf_log.notice("Perf stats for PUTLLC reload: success %u, failure %u", last_succ, last_fail);
		}
	}
}

void spu_thread::cpu_init()
{
	std::memset(gpr.data(), 0, gpr.size() * sizeof(gpr[0]));
	fpscr.Reset();

	ch_mfc_cmd = {};

	srr0 = 0;
	mfc_size = 0;
	mfc_barrier = 0;
	mfc_fence = 0;
	ch_tag_upd = 0;
	ch_tag_mask = 0;
	ch_tag_stat.data.raw() = {};
	ch_stall_mask = 0;
	ch_stall_stat.data.raw() = {};
	ch_atomic_stat.data.raw() = {};

	ch_out_mbox.data.raw() = {};
	ch_out_intr_mbox.data.raw() = {};

	ch_events.raw() = {};
	interrupts_enabled = false;
	raddr = 0;

	ch_dec_start_timestamp = get_timebased_time();
	ch_dec_value = option & SYS_SPU_THREAD_OPTION_DEC_SYNC_TB_ENABLE ? ~static_cast<u32>(ch_dec_start_timestamp) : 0;
	is_dec_frozen = false;

	if (get_type() >= spu_type::raw)
	{
		ch_in_mbox.clear();
		ch_snr1.data.raw() = {};
		ch_snr2.data.raw() = {};

		snr_config = 0;

		mfc_prxy_mask.raw() = 0;
		mfc_prxy_write_state = {};
	}

	status_npc.raw() = {get_type() == spu_type::isolated ? SPU_STATUS_IS_ISOLATED : 0, 0};
	run_ctrl.raw() = 0;

	spurs_last_task_timestamp = 0;
	spurs_wait_duration_last = 0;
	spurs_average_task_duration = 0;
	spurs_waited = false;
	spurs_entered_wait = false;

	int_ctrl[0].clear();
	int_ctrl[1].clear();
	int_ctrl[2].clear();

	gpr[1]._u32[3] = 0x3FFF0; // initial stack frame pointer
}

void spu_thread::cpu_return()
{
	if (get_type() >= spu_type::raw)
	{
		if (status_npc.fetch_op([this](status_npc_sync_var& state)
		{
			if (state.status & SPU_STATUS_RUNNING)
			{
				// Save next PC and current SPU Interrupt Status
				// Used only by RunCtrl stop requests
				state.status &= ~SPU_STATUS_RUNNING;
				state.npc = pc | +interrupts_enabled;
				return true;
			}

			return false;
		}).second)
		{
			status_npc.notify_one();
		}
	}
	else if (is_stopped())
	{
		ch_in_mbox.clear();

		if (ensure(group->running)-- == 1)
		{
			u32 last_stop = 0;
			{
				lv2_obj::notify_all_t notify;
				std::lock_guard lock(group->mutex);
				group->run_state = SPU_THREAD_GROUP_STATUS_INITIALIZED;

				if (!group->join_state)
				{
					group->join_state = SYS_SPU_THREAD_GROUP_JOIN_ALL_THREADS_EXIT;
				}

				for (const auto& thread : group->threads)
				{
					if (thread && thread.get() != this && thread->status_npc.load().status >> 16 == SYS_SPU_THREAD_STOP_THREAD_EXIT)
					{
						// Wait for all threads to have error codes if exited by sys_spu_thread_exit
						for (u32 status; !thread->exit_status.try_read(status)
							|| status != thread->last_exit_status;)
						{
							utils::pause();
						}
					}
				}

				if (status_npc.load().status >> 16 == SYS_SPU_THREAD_STOP_THREAD_EXIT)
				{
					// Set exit status now, in conjunction with group state changes
					exit_status.set_value(last_exit_status);
				}

				last_stop = group->stop_count.fetch_op([&](u32& count)
				{
					if (count == umax)
					{
						// Restart with some high count to preserve some meaning
						count = 1000;
					}
					else
					{
						count++;
					}
				});

				if (const auto ppu = std::exchange(group->waiter, nullptr))
				{
					// Send exit status directly to the joining thread
					ppu->gpr[4] = group->join_state;
					ppu->gpr[5] = group->exit_status;
					group->join_state.release(0);
					lv2_obj::awake(ppu);
				}
			}

			// Notify on last thread stopped
			group->stop_count.notify_all();

			// Wait for terminators manually if needed (ensuring they quit before value-wrapping)
			while (last_stop == umax && group->wait_term_count)
			{
				std::this_thread::yield();
			}
		}
		else if (status_npc.load().status >> 16 == SYS_SPU_THREAD_STOP_THREAD_EXIT)
		{
			exit_status.set_value(last_exit_status);
		}
	}
}

extern thread_local std::string(*g_tls_log_prefix)();

void spu_thread::cpu_task()
{
#if defined(__APPLE__) && !TARGET_OS_IPHONE && !defined(ARCH_ARM64)
	pthread_jit_write_protect_np(true);
#endif
	start_time = 0;

	// Get next PC and SPU Interrupt status
	pc = status_npc.load().npc;

	// Note: works both on RawSPU and threaded SPU!
	set_interrupt_status((pc & 1) != 0);

	pc &= 0x3fffc;

	std::fesetround(FE_TOWARDZERO);

	gv_set_zeroing_denormals();

	g_tls_log_prefix = []
	{
		const auto cpu = static_cast<spu_thread*>(get_current_cpu_thread());

		static thread_local shared_ptr<std::string> name_cache;

		if (!cpu->spu_tname.is_equal(name_cache)) [[unlikely]]
		{
			cpu->spu_tname.peek_op([&](const shared_ptr<std::string>& ptr)
			{
				if (ptr != name_cache)
				{
					name_cache = ptr;
				}
			});
		}

		const auto type = cpu->get_type();

		if (u64 hash = cpu->block_hash)
		{
			return fmt::format("%sSPU[0x%07x] Thread (%s) [0x%05x: %s]", type >= spu_type::raw ? type == spu_type::isolated ? "Iso" : "Raw" : "", cpu->lv2_id, *name_cache.get(), cpu->pc, spu_block_hash_short{atomic_storage<u64>::load(hash)});
		}

		return fmt::format("%sSPU[0x%07x] Thread (%s) [0x%05x]", type >= spu_type::raw ? type == spu_type::isolated ? "Iso" : "Raw" : "", cpu->lv2_id, *name_cache.get(), cpu->pc);
	};

	if (get_type() == spu_type::threaded)
	{
		// Update thread name (spu_thread::lv2_id update)
		thread_ctrl::set_name(*group->threads[group->threads_map[index]], thread_name);
	}

	constexpr u32 invalid_spurs = 0u - 0x80;

	if (spurs_addr == 0)
	{
		// Evaluate it
		if (!group)
		{
			spurs_addr = invalid_spurs; // Some invalid non-0 address
		}
		else
		{
			const u32 arg = static_cast<u32>(group->args[group->threads_map[index]][1]);

			if (group->name.ends_with("CellSpursKernelGroup"sv) && vm::check_addr(arg))
			{
				spurs_addr = arg;
				group->spurs_running++;
			}
			else
			{
				spurs_addr = invalid_spurs;
			}
		}
	}

	if (jit)
	{
		while (true)
		{
			dbg_loops++;
			dbg_where = spu_at_loop_top;

			if (state) [[unlikely]]
			{
				dbg_where = spu_at_check_state;

				if (check_state())
					break;
			}

			if (_ref<u32>(pc) == 0x0u)
			{
				dbg_where = spu_at_stop_signal;

				if (spu_thread::stop_and_signal(0x0))
					pc += 4;
				continue;
			}

			// A block that cannot be compiled is interpreted by spu_run_interp_fallback, which
			// runs inside the gateway call below rather than out here.
			//
			// It used to run here, after dispatch had escaped. The interpreter is self-contained
			// and that part worked, but guest code then executed outside any gateway invocation
			// while spu_runtime::g_escape resumes through the gateway epilogue recorded in
			// hv_ctx -- belonging to a call that had already returned. A guest HALT, an MFC
			// interrupt or cpu_work escaping from inside the interpreter restored a stack pointer
			// into a dead frame.
			//
			// Note the fallback is NOT spu_runtime::g_interpreter: that is the LLVM-built
			// interpreter used when a recompiler is selected, and on ARM64 calling it for this
			// purpose executes nothing -- measured a million consecutive calls on Sonic
			// Unleashed's stuck SPURS kernel without pc moving once.
			//
			// Both flags are cleared here rather than by the code that sets them. An escape taken
			// from inside the fallback interpreter jumps to the gateway epilogue and abandons the
			// frames that would have cleared them, so a thread that met one uncompilable block
			// would otherwise run every later JIT block with interrupt servicing enabled and
			// report itself as interpreting for the rest of its life. This is the one point every
			// escape returns through.
			interp_fallback = false;
			allow_interrupts_in_cpu_work = false;

			dbg_where = spu_at_gateway_enter;
			spu_runtime::g_gateway(*this, _ptr<u8>(0), nullptr);
			dbg_where = spu_at_gateway_exit;
		}

		if (unsavable && is_stopped(state - cpu_flag::stop))
		{
			spu_log.warning("Aborting unsaveable state");
		}

		// Print some stats
		(!group || group->stop_count < 5 ? spu_log.notice : spu_log.trace)("Stats: Block Weight: %u (Retreats: %u);", block_counter, block_failure);
	}
	else
	{
		ensure(spu_runtime::g_interpreter);

		allow_interrupts_in_cpu_work = true;

		while (true)
		{
			if (state) [[unlikely]]
			{
				if (check_state())
					break;
			}

			spu_runtime::g_interpreter(*this, _ptr<u8>(0), nullptr);
		}

		allow_interrupts_in_cpu_work = false;
	}

	if (spurs_addr != invalid_spurs)
	{
		if (group->spurs_running.exchange(0))
		{
			group->spurs_running.notify_all();
		}
	}
}

void spu_thread::cpu_work()
{
	if (std::exchange(in_cpu_work, true))
	{
		return;
	}

	// Only calls that may take an interrupt advance the count. Compiled code alternates checks
	// where it may (every register in memory) with checks where it may not, and counting both
	// could park the every-16th interrupt check below on the second kind for good.
	const u32 old_iter_count = allow_interrupts_in_cpu_work ? cpu_work_iteration_count++ : cpu_work_iteration_count;

	bool work_left = false;

	if (has_active_local_bps)
	{
		const u32 pos_at = pc / 4;
		const u32 pos_bit = 1u << (pos_at % 8);

		if (local_breakpoints[pos_at / 8] & pos_bit)
		{
			// Ignore repeatations until a different instruction is issued
			if (pc != current_bp_pc)
			{
				// Breakpoint hit
				state += cpu_flag::dbg_pause;
			}
		}

		current_bp_pc = pc;
		work_left = true;
	}
	else
	{
		current_bp_pc = umax;
	}

	u32 shuffle_count = g_cfg.core.mfc_transfers_shuffling;

	if (shuffle_count)
	{
		// If either MFC size exceeds limit or timeout has been reached execute pending MFC commands
		if (!mfc_queued_ops_timeout)
		{
			work_left = do_mfc(false, false);
			mfc_queued_ops_timeout = work_left ? g_cfg.core.mfc_shuffling_instructions : 0;
		}
		else
		{
			work_left = mfc_size != 0; // TODO: Optimize
			mfc_queued_ops_timeout--;
		}
	}

	bool gen_interrupt = false;

	const u32 busy_mask = ch_events.load().mask & SPU_EVENT_INTR_BUSY_CHECK;

	// The decrementer has underflowed with interrupts on (spu_dec_intr_timer raised ::pending):
	// take it at the first check that may, not the next 16th
	const bool dec_due = interrupts_enabled && (busy_mask & SPU_EVENT_TM) && read_dec().second;

	// Check interrupts every 16 iterations
	if ((!(old_iter_count % 16) || dec_due) && allow_interrupts_in_cpu_work)
	{
		if (u32 mask = busy_mask)
		{
			// LR check is expensive, do it once in a while
			if (old_iter_count /*% 256*/)
			{
				mask &= ~SPU_EVENT_LR;
			}

			get_events(mask);
		}

		gen_interrupt = check_mfc_interrupts(pc);
		work_left |= interrupts_enabled;
	}

	// Busy checking has to keep going while an interrupt can still be taken. Only the line above
	// kept ::pending, and only on every 16th call, so the next call with no MFC work cleared it
	// and the busy check stopped after one round. Reservation loss and signals are polled for as
	// long as they are enabled; the decrementer only once it has underflowed.
	if (interrupts_enabled && ((busy_mask & ~SPU_EVENT_TM) || dec_due))
	{
		work_left = true;
	}

	in_cpu_work = false;

	if (!work_left)
	{
		// No more pending work
		state.atomic_op([](bs_t<cpu_flag>& flags)
		{
			if (flags & cpu_flag::pending_recheck)
			{
				// Do not really remove ::pending because external thread may have pushed more pending work
				flags -= cpu_flag::pending_recheck;
			}
			else
			{
				flags -= cpu_flag::pending;
			}
		});
	}

	if (gen_interrupt)
	{
		// Interrupt! escape everything and restart execution
		spu_runtime::g_escape(this);
	}
}

struct raw_spu_cleanup
{
	raw_spu_cleanup() = default;

	raw_spu_cleanup(const raw_spu_cleanup&) = delete;

	raw_spu_cleanup& operator =(const raw_spu_cleanup&) = delete;

	~raw_spu_cleanup()
	{
		std::memset(spu_thread::g_raw_spu_id, 0, sizeof(spu_thread::g_raw_spu_id));
		spu_thread::g_raw_spu_ctr = 0;
		g_fxo->get<raw_spu_cleanup>(); // Register destructor
	}
};

void spu_thread::cleanup()
{
	// Deallocate local storage
	ensure(vm::dealloc(vm_offset(), vm::spu, &shm));

	// Deallocate RawSPU ID
	if (get_type() >= spu_type::raw)
	{
		g_raw_spu_id[index] = 0;
		g_raw_spu_ctr--;
	}

	// Free range lock (and signals cleanup was called to the destructor)
	vm::free_range_lock(range_lock);

	// Terminate and join thread
	static_cast<named_thread<spu_thread>&>(*this) = thread_state::finished;
}

enum : s64
{
	SIGNED_LS_SIZE = SPU_LS_SIZE
};

spu_thread::~spu_thread()
{

	// Unmap LS and its mirrors
	for (s64 ls_offs = 0 - SIGNED_LS_SIZE * 2; ls_offs <= SIGNED_LS_SIZE * 2; ls_offs += SIGNED_LS_SIZE)
	{
		shm->unmap(ls + ls_offs);
	}

	utils::memory_release(ls - SIGNED_LS_SIZE * 3, SIGNED_LS_SIZE * 7);
}

// The code-trust table sits in the reserved slot below the mirrors (see spu_ls_trust). Every new
// reservation needs it: the JIT's program entries and stores read it for every thread type.
void spu_thread::init_ls_trust(u8* ls)
{
	if (!spu_trust_enabled())
	{
		return;
	}

	utils::memory_commit(ls - SIGNED_LS_SIZE * 3, sizeof(spu_ls_trust));
	// The reserved slot above the mirrors holds each marked granule's bytes as they were checked
	utils::memory_commit(ls + SIGNED_LS_SIZE * 3, SPU_LS_SIZE);
	// On by default: every trusted entry still compares; a mismatch is logged and runs correctly
	static const bool s_shadow = [] { const char* v = std::getenv("ARMSX3_SPU_TRUST_VERIFY"); return !(v && v[0] == '0'); }();
	reinterpret_cast<spu_ls_trust*>(ls - SIGNED_LS_SIZE * 3)->shadow = s_shadow;
}

u8* spu_thread::map_ls(utils::shm& shm, void* ptr)
{
	const auto ls = ptr ? static_cast<u8*>(ptr) : static_cast<u8*>(ensure(utils::memory_reserve(SIGNED_LS_SIZE * 7, nullptr, true))) + SIGNED_LS_SIZE * 3;

	if (!ptr)
	{
		init_ls_trust(ls);
	}

	vm::writer_lock mlock;

	for (s64 ls_offs = 0 - SIGNED_LS_SIZE * 2; ls_offs <= SIGNED_LS_SIZE * 2; ls_offs += SIGNED_LS_SIZE)
	{
		const auto [ptr_ret, str] = shm.map_critical(ls + ls_offs);

		if (!ptr_ret)
		{
			fmt::throw_exception("spu_thread::map_ls() failed: map_critical returned error (error=%s) [ls_offs=0x%x]", str, ls_offs);
		}

		if (ptr_ret != ls + ls_offs)
		{
			fmt::throw_exception("spu_thread::map_ls() failed: map_critical returned a different address: 0x%llx vs 0x%llx (error=%s) [ls_offs=0x%x]", ptr_ret, ls + ls_offs, str, ls_offs);
		}

		if (!str.empty())
		{
			fmt::throw_exception("spu_thread::map_ls() failed: map_critical returned unexpected error (error=%s) [ls_offs=0x%x]", str, ls_offs);
		}
	}

	return ls;
}

bool g_spu_trust_on = false;

bool spu_safe_plus_enabled()
{
#if defined(__ANDROID__) && defined(ARCH_ARM64)
	static const bool s_on = []
	{
		// Off by default; ARMSX3_SPU_SAFE_PLUS=1 turns it on
		const char* v = std::getenv("ARMSX3_SPU_SAFE_PLUS");
		const bool on = v && v[0] == '1' && spu_trust_enabled();
		spu_log.notice("SPU Safe+: %s", on ? "on (Safe programs return into the code after their calls)" : "off");
		return on;
	}();
	return s_on && g_cfg.core.spu_block_size == spu_block_size_type::safe && g_cfg.core.spu_verification;
#else
	return false;
#endif
}

bool spu_safe_plus_recheck_enabled()
{
#if defined(__ANDROID__) && defined(ARCH_ARM64)
	static const bool s_on = []
	{
		const char* v = std::getenv("ARMSX3_SPU_SAFE_PLUS_RECHECK");
		const bool on = !(v && v[0] == '0');
		spu_log.notice("SPU Safe+ recheck: %s", on ? "on (a return that misses its trust slot compares the program instead of leaving)" : "off");
		return on;
	}();
	return s_on && spu_safe_plus_enabled();
#else
	return false;
#endif
}

bool spu_ret_chunks()
{
	return g_cfg.core.spu_block_size != spu_block_size_type::safe || spu_safe_plus_enabled();
}

bool spu_trust_enabled()
{
#if defined(__ANDROID__) && defined(ARCH_ARM64)
	static const bool s_on = []
	{
		const char* v = std::getenv("ARMSX3_SPU_TRUST");
		const bool on = !(v && v[0] == '0');
		const char* sv = std::getenv("ARMSX3_SPU_TRUST_VERIFY");
		spu_log.notice("SPU code trust: %s%s", on ? "on" : "off (ARMSX3_SPU_TRUST=0)", on && !(sv && sv[0] == '0') ? ", shadow compare on" : "");
		g_spu_trust_on = on;
		return on;
	}();
	return s_on;
#else
	return false;
#endif
}

static inline u8 trust_map_load(const u8* p)
{
	return __atomic_load_n(p, __ATOMIC_RELAXED);
}

void spu_thread::note_ls_write_slow(u32 lsa, u32 size, bool remote)
{
	if (!size || !g_spu_trust_on)
	{
		return;
	}

	lsa &= SPU_LS_SIZE - 1;

	if (size >= SPU_LS_SIZE)
	{
		lsa = 0;
		size = SPU_LS_SIZE;
	}
	else if (lsa + size > SPU_LS_SIZE)
	{
		// Wraps around the end of local storage
		const u32 first = SPU_LS_SIZE - lsa;
		note_ls_write(lsa, first, remote);
		note_ls_write(0, size - first, remote);
		return;
	}

	auto& t = *trust();

	if (remote)
	{
		// The data is in place; order it before reading which granules hold checked code. The owner
		// marks granules, fences, then compares local storage, so one of the two sides sees the other.
		std::atomic_thread_fence(std::memory_order_seq_cst);
	}

	const u32 last = lsa + size - 1;
	const u32 p0 = lsa >> 12, p1 = last >> 12;
	const u64 pages = (p1 == 63 ? ~0ull : (2ull << p1) - 1) & ~((1ull << p0) - 1);

	if (!(__atomic_load_n(&t.code_pages, __ATOMIC_RELAXED) & pages))
	{
		return;
	}

	// Only a real change counts. SPURS loads the same job code into the same place over and over;
	// a write that leaves every marked granule as it was when its code was checked changes nothing.
	// Each marked granule kept a copy of its bytes from that moment (spu_trust_mark).
	const u32 g0 = lsa >> 7, g1 = (last >> 7) + 1;
	const u8* const code_copy = ls + 3 * SPU_LS_SIZE;
	bool hit = false;

	for (u32 g = g0; g < g1;)
	{
		if (!(g & 7) && g + 8 <= g1)
		{
			// Skip 8 unmarked granules at once (plain load: the marker's fence covers the race)
			u64 word;
			std::memcpy(&word, &t.code_map[g], sizeof(word));

			if (!word)
			{
				g += 8;
				continue;
			}
		}

		// One bit per quadword of the granule: only checked code that this write overlaps counts
		if (u32 m = trust_map_load(&t.code_map[g]))
		{
			const u32 q0 = g == g0 ? (lsa >> 4) & 7 : 0;
			const u32 q1 = g + 1 == g1 ? (last >> 4) & 7 : 7;
			m &= (0x1ffu << q0) & ((2u << q1) - 1);

			for (; m; m &= m - 1)
			{
				const u32 q = std::countr_zero(m);

				if (std::memcmp(ls + g * 128 + q * 16, code_copy + g * 128 + q * 16, 16) != 0)
				{
					hit = true;
					break;
				}
			}

			if (hit)
			{
				break;
			}
		}

		g++;
	}

	if (!hit)
	{
		t.same_writes++;
		return;
	}

	for (u32 z = lsa >> 14; z <= last >> 14; z++)
	{
		__atomic_fetch_add(&t.zone_gen[z], 1, __ATOMIC_RELEASE);
	}

	if (remote)
	{
		__atomic_fetch_add(&t.bumps_remote, 1, __ATOMIC_RELAXED);
		return;
	}

	t.bumps_local++;

	// Only the owner clears, and only after the bump: a granule marked by a program checked before
	// this write now belongs to a stale generation
	u32 c = g0;

	for (; c < g1 && (c & 7); c++)
	{
		__atomic_store_n(&t.code_map[c], u8{0}, __ATOMIC_RELAXED);
	}

	for (; c + 8 <= g1; c += 8)
	{
		std::memset(&t.code_map[c], 0, 8);
	}

	for (; c < g1; c++)
	{
		__atomic_store_n(&t.code_map[c], u8{0}, __ATOMIC_RELAXED);
	}
}

void spu_thread::note_ls_reset()
{
	if (!spu_trust_enabled())
	{
		return;
	}

	auto& t = *trust();

	for (auto& g : t.zone_gen)
	{
		__atomic_fetch_add(&g, 1, __ATOMIC_RELEASE);
	}

	__atomic_store_n(&t.code_pages, 0, __ATOMIC_RELAXED);
	std::memset(t.code_map, 0, sizeof(t.code_map));
}

// Called from a program's entry stub when its slot missed: mark its code, then return the generation
// snapshot the stub stores after its full compare passes (~0 = do not record)
extern "C" u64 spu_trust_mark(spu_thread* spu, u32 start, u32 size)
{
	if (spu->get_type() != spu_type::threaded)
	{
		return ~0ull;
	}

	auto& t = *spu->trust();

	if (t.fill_off)
	{
		// Throttled: the stub calls in now and then (1 in 1024 entries); re-arm after 2 seconds, so
		// boot-time compile floods and level loads do not switch trust off for the whole session
		if (get_system_time() - t.window_start_us < 2'000'000)
		{
			return ~0ull;
		}

		t.fill_off = 0;
		t.window_fills = 0;
		t.window_start_us = get_system_time();
	}

	t.fills++;

	if (++t.window_fills >= 4096)
	{
		// Throttle: a thread whose code changes all the time (constant job swaps) would pay for
		// recording without ever trusting anything. 4096 fills inside 2 ms is about 2 million a second.
		const u64 now = get_system_time();

		if (t.window_start_us && now - t.window_start_us < 2000)
		{
			t.fill_off = 1;
			t.window_start_us = now;

			if (t.throttles++ < 5)
			{
				spu_log.notice("SPU code trust: %s replaces code too often, trust paused for 2 seconds", *spu->spu_tname.load());
			}

			return ~0ull;
		}

		t.window_fills = 0;
		t.window_start_us = now;
	}

	start &= SPU_LS_SIZE - 1;
	const u32 last = start + size - 1;

	u8* const code_copy = spu->ls + 3 * SPU_LS_SIZE;

	for (u32 g = start >> 7; g <= last >> 7; g++)
	{
		// The bytes this check is about to accept: a later write that leaves them so is no change.
		// Mark only the quadwords the program covers (one bit each).
		const u32 q0 = g == start >> 7 ? (start >> 4) & 7 : 0;
		const u32 q1 = g == last >> 7 ? (last >> 4) & 7 : 7;
		std::memcpy(code_copy + (g & 2047) * 128, spu->ls + (g & 2047) * 128, 128);
		__atomic_fetch_or(&t.code_map[g & 2047], static_cast<u8>((0xffu << q0) & ((2u << q1) - 1)), __ATOMIC_RELAXED);
		__atomic_fetch_or(&t.code_pages, 1ull << ((g >> 5) & 63), __ATOMIC_RELAXED);
	}

	std::atomic_thread_fence(std::memory_order_seq_cst);

	const u32 z0 = (start >> 14) & 15, z1 = (last >> 14) & 15;
	return __atomic_load_n(&t.zone_gen[z0], __ATOMIC_ACQUIRE) + __atomic_load_n(&t.zone_gen[z1], __ATOMIC_ACQUIRE);
}

// Safe+ recheck (spu_safe_plus_recheck_enabled): a return missed its program's trust slot. Mark the
// program first when trust is recording (as an entry does: mark, fence, then compare, so a racing
// write is either seen by the compare or bumps the generation after the snapshot), then compare every
// word of the program with local storage; zero words are holes, skipped as at entry.
// Returns ~1 when the code changed (leave through the dispatcher), ~0 when it matches but no slot may
// be recorded, else the generation snapshot to record with the program's tag.
extern "C" u64 spu_safe_plus_recheck(spu_thread* spu, u32 start, const u32* data, u32 words, u32 trust_size)
{
	u64 snap = ~0ull;

	// While trust is throttled the entry stubs re-arm it (they still call in now and then); a return
	// only compares
	if (trust_size && !spu->trust()->fill_off)
	{
		snap = spu_trust_mark(spu, start, trust_size);
	}

	const u8* const ls = spu->_ptr<u8>(0);
	start &= SPU_LS_SIZE - 4;
	u32 bad = 0;

	if (start + u64{words} * 4 <= SPU_LS_SIZE)
	{
		for (u32 i = 0; i < words; i++)
		{
			u32 v;
			std::memcpy(&v, ls + start + i * 4, 4);
			const u32 d = data[i];
			bad |= (v ^ d) & (d ? ~0u : 0u);
		}
	}
	else
	{
		for (u32 i = 0; i < words; i++)
		{
			u32 v;
			std::memcpy(&v, ls + ((start + i * 4) & (SPU_LS_SIZE - 4)), 4);
			const u32 d = data[i];
			bad |= (v ^ d) & (d ? ~0u : 0u);
		}
	}

	return bad ? ~1ull : snap;
}

// A trusted entry failed its shadow compare: a write reached its code without being reported
extern "C" void spu_trust_stale(spu_thread* spu)
{
	auto& t = *spu->trust();
	t.shadow_pending = 0;

	if (t.stale++ < 20)
	{
		spu_log.error("SPU code trust STALE: %s pc=0x%05x ran trusted code that no longer matches local storage", *spu->spu_tname.load(), spu->pc);
	}
}

extern "C" void spu_trust_store(spu_thread* spu, u32 lsa)
{
	spu->trust()->store_calls++;
	spu->note_ls_write(lsa, 16);
}

extern "C" void spu_trust_get(spu_thread* spu, u32 lsa, u32 size)
{
	spu->trust()->get_calls++;
	spu->note_ls_write(lsa, size);
}

void spu_thread::init_spu_decoder()
{
	ensure(!jit);

#if !defined(ARCH_X64) && !defined(ARCH_ARM64)
#error "Unimplemented"
#else
	// ARMSX3_SPU_INTERP=1 forces the SPU interpreter regardless of the stored setting.
	//
	// SPU codegen is the last component in Black Flag's hang that has never been cleanly tested,
	// and testing it has been blocked on the decoder living behind a settings screen. Forcing it
	// here keeps the control independent of whatever a device has saved, which matters after a
	// stale experimental setting on this one sat unnoticed through an entire investigation.
	static const bool s_force_spu_interp = []()
	{
		const char* env = std::getenv("ARMSX3_SPU_INTERP");
		const bool on = env && *env && *env != '0';

		if (on)
		{
			spu_log.success("ARMSX3_SPU_INTERP: forcing the SPU interpreter");
		}

		return on;
	}();

	const spu_decoder_type spu_decoder = s_force_spu_interp ? spu_decoder_type::_static : g_cfg.core.spu_decoder.get();

#if defined(ARCH_X64)
	if (spu_decoder == spu_decoder_type::asmjit)
	{
		jit = spu_recompiler_base::make_asmjit_recompiler();
	}
	else
#endif
	if (spu_decoder == spu_decoder_type::llvm)
	{
#if defined(ARCH_X64)
		jit = spu_recompiler_base::make_fast_llvm_recompiler();
#elif defined(ARCH_ARM64)
		jit = spu_recompiler_base::make_llvm_recompiler();
#endif
	}
	else if (spu_decoder == spu_decoder_type::_static || spu_decoder == spu_decoder_type::dynamic)
	{
		//
	}
	else
	{
		fmt::throw_exception("Unsupported spu decoder '%s'", g_cfg.core.spu_decoder);
	}
#endif
}

spu_thread::spu_thread(lv2_spu_group* group, u32 index, std::string_view name, u32 lv2_id, bool is_isolated, u32 option)
	: cpu_thread(idm::last_id<spu_thread>())
	, group(group)
	, index(index)
	, thread_type(group ? spu_type::threaded : is_isolated ? spu_type::isolated : spu_type::raw)
	, shm(std::make_shared<utils::shm>(SPU_LS_SIZE))
	, ls(static_cast<u8*>(utils::memory_reserve(SPU_LS_SIZE * 7, nullptr, true)) + SPU_LS_SIZE * 3)
	, option(option)
	, lv2_id(lv2_id)
	, spu_tname(make_single<std::string>(name))
{
	init_ls_trust(ls);
	init_spu_decoder();

#if defined(ARCH_ARM64)
	g_spu_getllar_settle = spu_getllar_settle_title(Emu.GetTitleID());
#endif


	g_spu_noop_putllc_keeps_reservation = spu_noop_putllc_keeps_reservation_title(Emu.GetTitleID());
	g_spu_light_putlluc = spu_light_putlluc_title(Emu.GetTitleID());
	g_spu_poll_park_title = spu_poll_park_title(Emu.GetTitleID());
	g_spu_arcade_idle = arcade_log::is_game(Emu.GetTitleID());
	spu_ea_cache_forget(id);

	if (g_cfg.core.mfc_debug)
	{
		utils::memory_commit(vm::g_stat_addr + vm_offset(), SPU_LS_SIZE);
		mfc_history.resize(max_mfc_dump_idx);
	}

	if (g_cfg.core.spu_decoder == spu_decoder_type::asmjit || g_cfg.core.spu_decoder == spu_decoder_type::llvm)
	{
		if (spu_ret_chunks())
		{
			// Initialize stack mirror
			std::memset(stack_mirror.data(), 0xff, sizeof(stack_mirror));
		}
	}

	if (get_type() >= spu_type::raw)
	{
		cpu_init();
	}

	range_lock = vm::alloc_range_lock();

	memset(&hv_ctx, 0, sizeof(hv_ctx));
}

void spu_thread::serialize_common(utils::serial& ar)
{
	ar(gpr, pc, ch_mfc_cmd, mfc_size, mfc_barrier, mfc_fence, mfc_prxy_cmd, mfc_prxy_mask, mfc_prxy_write_state.all
		, srr0, ch_tag_upd, ch_tag_mask, ch_tag_stat.data, ch_stall_mask, ch_stall_stat.data, ch_atomic_stat.data
		, ch_out_mbox.data, ch_out_intr_mbox.data, snr_config, ch_snr1.data, ch_snr2.data, ch_events.raw().all, interrupts_enabled
		, run_ctrl, exit_status.data, status_npc.raw().status, ch_dec_start_timestamp, ch_dec_value, is_dec_frozen);

	ensure(mfc_size <= std::size(mfc_queue));
	ar(std::span(mfc_queue, mfc_size));

	u32 vals[4]{};

	if (ar.is_writing())
	{
		const u8 count = ch_in_mbox.try_read(vals);
		ar(count, std::span(vals, count));
	}
	else
	{
		const u8 count{ar};
		ensure(count <= std::size(vals));
		ar(std::span(vals, count));
		ch_in_mbox.set_values(count, vals[0], vals[1], vals[2], vals[3]);
	}
}

spu_thread::spu_thread(utils::serial& ar, lv2_spu_group* group)
	: cpu_thread(idm::last_id<spu_thread>())
	, group(group)
	, index(ar)
	, thread_type(group ? spu_type::threaded : ar.pop<u8>() ? spu_type::isolated : spu_type::raw)
	, shm(ensure(vm::get(vm::spu)->peek(vm_offset()).second))
	, ls(map_ls(*this->shm))
	, option(ar)
	, lv2_id(ar)
	, spu_tname(make_single<std::string>(ar.operator std::string()))
{
	init_spu_decoder();

#if defined(ARCH_ARM64)
	g_spu_getllar_settle = spu_getllar_settle_title(Emu.GetTitleID());
#endif


	g_spu_noop_putllc_keeps_reservation = spu_noop_putllc_keeps_reservation_title(Emu.GetTitleID());
	g_spu_light_putlluc = spu_light_putlluc_title(Emu.GetTitleID());
	g_spu_poll_park_title = spu_poll_park_title(Emu.GetTitleID());
	g_spu_arcade_idle = arcade_log::is_game(Emu.GetTitleID());
	spu_ea_cache_forget(id);

	if (g_cfg.core.mfc_debug)
	{
		utils::memory_commit(vm::g_stat_addr + vm_offset(), SPU_LS_SIZE);
		mfc_history.resize(max_mfc_dump_idx);
	}

	if (g_cfg.core.spu_decoder != spu_decoder_type::_static && g_cfg.core.spu_decoder != spu_decoder_type::dynamic)
	{
		if (spu_ret_chunks())
		{
			// Initialize stack mirror
			std::memset(stack_mirror.data(), 0xff, sizeof(stack_mirror));
		}
	}

	range_lock = vm::alloc_range_lock();

	serialize_common(ar);

#ifdef __APPLE__
	// The shuffle countdown is not saved, and without it a queued command never runs after a load
	if (mfc_size && g_cfg.core.mfc_transfers_shuffling)
	{
		mfc_queued_ops_timeout = g_cfg.core.mfc_shuffling_instructions;

		if (g_cfg.core.spu_decoder != spu_decoder_type::llvm)
		{
			state += cpu_flag::pending;
		}
	}
#endif

	raddr = ::narrow<u32>(ar.pop<u64>());

	if (raddr)
	{
		// Acquire reservation
		if (!vm::check_addr(raddr))
		{
			fmt::throw_exception("SPU Serialization: Reservation address is not accessible! (addr=0x%x)", raddr);
		}

		rtime = vm::reservation_acquire(raddr);
		mov_rdata(rdata, *vm::get_super_ptr<spu_rdata_t>(raddr));
	}

	status_npc.raw().npc = pc | u8{interrupts_enabled};

	if (get_type() == spu_type::threaded)
	{
		for (auto& pair : spuq)
		{
			ar(pair.first);
			pair.second = idm::get_unlocked<lv2_obj, lv2_event_queue>(ar.pop<u32>());
		}

		for (auto& q : spup)
		{
			q = idm::get_unlocked<lv2_obj, lv2_event_queue>(ar.pop<u32>());
		}
	}
	else
	{
		for (spu_int_ctrl_t& ctrl : int_ctrl)
		{
			ar(ctrl.mask, ctrl.stat);
			ctrl.tag = idm::get_unlocked<lv2_obj, lv2_int_tag>(ar.pop<u32>());
		}

		g_raw_spu_ctr++;
		g_raw_spu_id[index] = id;
	}

	ar(stop_flag_removal_protection);
}

void spu_thread::save(utils::serial& ar)
{
	USING_SERIALIZATION_VERSION(spu);

	if (raddr)
	{
		// Last check for reservation-lost event
		get_events(SPU_EVENT_LR);
	}

	ar(index);

	if (get_type() != spu_type::threaded)
	{
		ar(u8{get_type() == spu_type::isolated});
	}

	ar(option, lv2_id, *spu_tname.load());

	serialize_common(ar);

	// Let's save it as u64 for future proofing
	ar(u64{raddr});

	if (get_type() == spu_type::threaded)
	{
		for (const auto& [key, q] : spuq)
		{
			ar(key);
			ar(lv2_obj::check(q) ? q->id : 0);
		}

		for (auto& p : spup)
		{
			ar(lv2_obj::check(p) ? p->id : 0);
		}
	}
	else
	{
		for (const spu_int_ctrl_t& ctrl : int_ctrl)
		{
			ar(ctrl.mask, ctrl.stat, lv2_obj::check(ctrl.tag) ? ctrl.tag->id : 0);
		}
	}

	ar(!!(state & cpu_flag::stop));
}

void spu_thread::push_snr(u32 number, u32 value)
{
	// Get channel
	const auto channel = number & 1 ? &ch_snr2 : &ch_snr1;

	// Prepare some data
	const u32 event_bit = SPU_EVENT_S1 >> (number & 1);
	const bool bitor_bit = !!((snr_config >> number) & 1);

	// Upstream gives the SPU time to react to a signal (Elad, d86d677f2 and 3a3ba6139): after a push
	// to an SPU that was waiting it spin-yields until that SPU wakes, up to 500 us, and then waits 3 us
	// more on every push. Cheap on a desktop, where a thread wakes in a few microseconds. Not on a
	// phone, where a wake takes tens of microseconds and longer when the cores are clocked down or
	// hot: Sonic '06 signals its SPUs about 2,900 times a second, and the main PPU thread spent that
	// waiting, holding the game under 60 fps (Odin 3, 11-05).
	//
	// What the waiting protects against is the game's flicker, RPCS3 #4122: an overwrite-mode SNR
	// written again while it still holds a value the SPU has not read, so the SPU job feeding the
	// geometry loses its signal. That needs waiting only then. Before an overwrite-mode push into a
	// register that is still full, the SPU gets the same 500 us to read it; a register that is already
	// empty, the usual case, costs nothing. This is the in-code form of WaitForSPUsToEmptySNRs, Elad's
	// own canary patch for the game, which canary_patches.yml bundles for the US dump; here it covers
	// every dump and every game.
	//
	// ARMSX3_SNR_WAKE_WAIT=1 in driver_env.txt restores upstream's waits instead, for an A/B. Read on
	// first use, during a game, after driver_env.txt has been applied.
	static const bool s_wake_wait = []
	{
		const char* env = std::getenv("ARMSX3_SNR_WAKE_WAIT");
		return env && *env == '1';
	}();

	if (!s_wake_wait && !bitor_bit && channel->get_count())
	{
		for (u64 time = get_system_time(), current = time; channel->get_count() && !is_stopped() && current - time < 500; current = get_system_time())
		{
			std::this_thread::yield();
		}
	}

	// Lock event channel in case it needs event notification
	ch_events.atomic_op([](ch_events_t& ev)
	{
		ev.locks++;
	});

	// Check corresponding SNR register settings
	const u32 old_spu_pc = this->pc;
	auto push_state = channel->push(value, bitor_bit);

	if (push_state.old_count < push_state.count)
	{
		set_events(event_bit);

		// Wait until the thread wakes up (SPU wakes up immediately on realhW): see s_wake_wait
		if (s_wake_wait && push_state.notify)
		{
			for (u64 time = get_system_time(), current = time; state & cpu_flag::wait && old_spu_pc == atomic_storage<u32>::load(this->pc) && current - time < 500; current = get_system_time())
			{
				std::this_thread::yield();
			}
		}
	}
	else if (!push_state.op_done)
	{
		ensure(is_stopped());

		if (auto cpu = cpu_thread::get_current())
		{
			cpu->state += cpu_flag::again;
		}
	}

	ch_events.atomic_op([](ch_events_t& ev)
	{
		ev.locks--;
	});

	// Configueable SPU head start (compnesation)
	// SPU wakes up immediately on realhW and is faster than PPU
	// Only where a game's settings ask for the MMIO delay (Blitz: The League II's database entry, for
	// one), or with upstream's waits back on: see s_wake_wait.
	if (g_cfg.core.spu_mmio_delay_enabled)
	{
		thread_ctrl::wait_for_accurate(+g_cfg.core.spu_mmio_delay);
	}
	else if (s_wake_wait)
	{
		thread_ctrl::wait_for_accurate(3);
	}
}

void spu_thread::push_in_mbox(u32 value)
{
	shared_mutex dummy_m{};

	// Lock event channel in case it needs event notification
	ch_events.atomic_op([](ch_events_t& ev)
	{
		ev.locks++;
	});

	std::unique_lock lock(group ? group->mutex : dummy_m, std::defer_lock);

	if (group)
	{
		lock.lock();
	}

	const u32 old_spu_pc = this->pc; 
	const auto push_state = ch_in_mbox.push(value, true);

	if (lock)
	{
		lock.unlock();
	}

	if (push_state.notify)
	{
		ch_in_mbox.notify();
	}

	if (push_state.old_count == 0)
	{
		set_events(SPU_EVENT_MB);

		// Wait until the thread wakes up (SPU wakes up immediately on realhw)
		if (push_state.notify)
		{
			for (u64 time = get_system_time(), current = time; state & cpu_flag::wait && old_spu_pc == atomic_storage<u32>::load(this->pc) && current - time < 500; current = get_system_time())
			{
				std::this_thread::yield();
			}
		}
	}
	else if (!push_state.op_done)
	{
		ensure(is_stopped());

		if (auto cpu = cpu_thread::get_current())
		{
			cpu->state += cpu_flag::again;
		}
	}

	ch_events.atomic_op([](ch_events_t& ev)
	{
		ev.locks--;
	});

	// Configurable SPU head start (compensation)
	// SPU wakes up immediately on realhw and is faster than PPU
	thread_ctrl::wait_for_accurate(g_cfg.core.spu_mmio_delay_enabled ? +g_cfg.core.spu_mmio_delay : 3);
}

#ifndef ARMSX3_WATCH_HOOKS
#define ARMSX3_WATCH_HOOKS 0
#endif

extern int ppu_watch_slot(u32 addr, u32 size);
extern bool ppu_watch_should_log(u32 count);

struct ppu_watch_stat_t
{
	atomic_t<u32> ppu_store;
	atomic_t<u32> ppu_stcx;
	atomic_t<u32> spu_put;
	atomic_t<u32> spu_ll_ok;
	atomic_t<u32> spu_ll_fail;
	atomic_t<u32> last_value;
};

extern ppu_watch_stat_t g_ppu_watch_stats[4];
extern atomic_t<u32> g_ppu_watch[4];
extern atomic_t<u32> g_ppu_watch_size[4];
extern void ppu_watch_record(int slot, u32 addr, u32 value, u32 who, u16 size, u16 kind);

// ARMSX3_WATCH_LS=start-end, in hex LS offsets: log every transfer that writes into that window
// of a local store, with the pc that issued it and the effective address it came from.
//
// A crash dump says which instruction ran and what was around it. When the code itself has been
// replaced -- Killzone 3 runs garbage at LS 0x28e0 on four SPUs within 10ms, one word of it a PPU
// epilogue, so it arrived from main memory through a bad pointer -- the dump cannot say which
// transfer wrote it, because that happened long before. This can.
//
// Kept out of the compile-time ARMSX3_WATCH_HOOKS switch above: that one guards hooks in the PPU
// interpreter's every store, this is two loads and a compare per DMA, next to the copy itself.
static std::pair<u32, u32> spu_ls_watch_range()
{
	static const std::pair<u32, u32> s_range = []() -> std::pair<u32, u32>
	{
		const char* env = std::getenv("ARMSX3_WATCH_LS");

		if (!env || !*env)
		{
			return {0, 0};
		}

		const std::string_view item{env};
		const usz dash = item.find('-');
		u32 start = 0, end = 0;

		if (dash == umax ||
			std::from_chars(item.data(), item.data() + dash, start, 16).ec != std::errc() ||
			std::from_chars(item.data() + dash + 1, item.data() + item.size(), end, 16).ec != std::errc() ||
			end <= start || end > SPU_LS_SIZE)
		{
			spu_log.error("ARMSX3_WATCH_LS: could not read '%s', expected start-end in hex", env);
			return {0, 0};
		}

		spu_log.success("ARMSX3_WATCH_LS: watching local store 0x%05x..0x%05x", start, end);
		return {start, end};
	}();

	return s_range;
}

bool spu_ls_watch_enabled()
{
	return spu_ls_watch_range().second != 0;
}

// The last 32 transfers into the watched window on this SPU, UNSAMPLED, dumped when the unbacked-DMA
// guard fires. The log below samples per pc, so a site that runs once per job -- a job fetching its
// own context -- is decimated within seconds, and "the last write the log shows" is then not the
// last write. Asking which transfer put Killzone 3's empty job context at LS 0x30580 needs every
// one of them, in order, with the bytes that actually landed there.
struct spu_ls_ring_entry
{
	u64 seq; // the n of the WATCH_LS[n] log line, whether or not that line was printed
	u64 time;
	u32 pc; // block address, not the issuing instruction
	u32 lsa;
	u32 size;
	u32 eal;
	u32 src; // guest address of the bytes that reached the first watched quadword
	u8 cmd;
	u8 tag;
	bool mapped;
	u8 landed[16];
};

static thread_local std::array<spu_ls_ring_entry, 32> t_ls_ring{};
static thread_local u32 t_ls_ring_pos = 0;

// The producer side. The LS ring above answers "what did the failing job read into its context",
// and it read an empty descriptor {ptr0, ptr1, sentinel, count} with the two pointer words null and
// count positive. This ring answers "who wrote that descriptor in main memory, in what order, and
// did the consumer's GET slice in between the pointer writes and the count write". Killzone 3's
// descriptors are filled field by field with 8-byte PUTs from more than one SPU, so a global,
// unsampled ring of every small PUT, replayed for the addresses around the descriptor the failing
// job read, is what shows the partial publish as it happened. Cross-SPU, so it cannot be
// thread_local.
struct spu_put_ring_entry
{
	u64 time;
	u32 eal;
	u32 pc;
	u16 spu;   // low 16 bits of the SPU thread id, enough to tell producers apart
	u16 size;
	u8 bytes[16]; // the value written (first 16 bytes of the source local store)
};

static std::array<spu_put_ring_entry, 1024> g_put_ring{};
static atomic_t<u32> g_put_ring_pos{0};

// Record a PUT. Cheap and only armed with ARMSX3_WATCH_LS, so it never ships cost to a normal run.
static void spu_put_ring_record(const spu_thread* spu, const spu_mfc_cmd& args, const u8* src)
{
	if (!spu_ls_watch_enabled() || !args.size || args.size > 0x40) [[likely]]
	{
		return;
	}

	auto& e = g_put_ring[g_put_ring_pos++ % g_put_ring.size()];
	e.time = get_system_time();
	e.eal = args.eal;
	e.pc = spu ? spu->pc : 0;
	e.spu = spu ? static_cast<u16>(spu->id) : 0;
	e.size = static_cast<u16>(args.size);
	std::memcpy(e.bytes, src, std::min<u32>(args.size, 16));
}

static void spu_ls_ring_dump(const spu_thread* spu, const char* why)
{
	if (!spu_ls_watch_enabled())
	{
		return;
	}

	static atomic_t<u32> s_dumps{0};

	if (s_dumps++ >= 4)
	{
		return;
	}

	const auto hex16 = [](const u8* p)
	{
		return fmt::format("%02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x %02x%02x%02x%02x",
			p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], p[8], p[9], p[10], p[11], p[12], p[13], p[14], p[15]);
	};

	const u64 now = get_system_time();
	std::string out;

	for (u32 i = 0; i < t_ls_ring.size(); i++)
	{
		const auto& e = t_ls_ring[(t_ls_ring_pos + i) % t_ls_ring.size()];

		if (!e.seq)
		{
			continue;
		}

		// What memory holds at the same address now, to tell a source that was filled late from
		// one that never was.
		std::string later = "<unmapped>";

		if (vm::check_addr(e.src, vm::page_readable, 16))
		{
			later = hex16(vm::_ptr<u8>(e.src));
		}

		fmt::append(out, "\n  [%u] -%6uus pc=0x%05x LS 0x%05x..0x%05x EA 0x%08x cmd 0x%02x tag %2u | landed %s | now %s",
			e.seq, now - e.time, e.pc, e.lsa, e.lsa + e.size, e.eal, e.cmd, e.tag,
			e.mapped ? hex16(e.landed) : std::string("<unmapped>"), later);
	}

	spu_log.error("WATCH_LS ring for '%s' at %s, oldest first:%s", spu ? *spu->spu_tname.load() : "?", why, out);

	// The descriptor's main-memory address is the EA the consumer's context GET read from: the most
	// recent LS-ring entry's source EA. Replay every PUT that landed in the 0x60 bytes around it, in
	// time order, to show who published the descriptor and whether a pointer write is missing or
	// arrived after the consumer had already read it.
	u32 desc_ea = 0;
	u64 desc_t = 0;

	for (const auto& e : t_ls_ring)
	{
		if (e.seq && e.time >= desc_t)
		{
			desc_t = e.time;
			desc_ea = e.eal;
		}
	}

	if (!desc_ea)
	{
		return;
	}

	const u32 lo = desc_ea > 0x40 ? desc_ea - 0x40 : 0;
	const u32 hi = desc_ea + 0x60;

	std::vector<const spu_put_ring_entry*> hits;

	for (const auto& e : g_put_ring)
	{
		if (e.eal && e.eal >= lo && e.eal < hi)
		{
			hits.push_back(&e);
		}
	}

	std::sort(hits.begin(), hits.end(), [](auto* a, auto* b) { return a->time < b->time; });

	std::string prod;

	for (const auto* e : hits)
	{
		const int rel = static_cast<int>(e->eal) - static_cast<int>(desc_ea);
		fmt::append(prod, "\n  -%6uus SPU %04x pc=0x%05x EA 0x%08x (desc%+d) size %2u = %s",
			now - e->time, e->spu, e->pc, e->eal, rel, e->size, hex16(e->bytes));
	}

	spu_log.error("PUT ring for descriptor EA 0x%08x (read by the failing job), oldest first:%s",
		desc_ea, prod.empty() ? std::string("\n  <no PUT within 0x60 of it was recorded>") : prod);
}

// Called for GETs, which are the transfers that can land on code, and for the atomic reads, whose
// 128 bytes land in local store the same way but never pass through do_dma_transfer.
static void spu_watch_ls_write(const spu_thread* spu, const spu_mfc_cmd& args, u32 lsa)
{
	const auto [start, end] = spu_ls_watch_range();

	if (!end || lsa >= end || lsa + args.size <= start) [[likely]]
	{
		return;
	}

	// Every hit at first, then a sample -- but sampled PER PC, not globally. A job area being
	// reloaded legitimately fills the log in a second, and one global 1-in-64 sample lets that
	// flood hide a rare transfer from a different site entirely: a cache refill that happens
	// three times in a session competes with a stream that happens 155,000 times, and "this SPU
	// never refilled" then reports absence that is really just decimation. Keeping a per-pc
	// budget means a rare site is always logged in full.
	static atomic_t<u64> s_hits{0};

	const u64 n = ++s_hits;
	const u32 site = spu ? spu->pc : 0;

	{
		auto& e = t_ls_ring[t_ls_ring_pos++ % t_ls_ring.size()];
		const u32 first = std::max(start, lsa) & ~15u;

		e.seq = n;
		e.time = get_system_time();
		e.pc = site;
		e.lsa = lsa;
		e.size = args.size;
		e.eal = args.eal;
		e.src = args.eal + (first - lsa);
		e.cmd = static_cast<u8>(args.cmd);
		e.tag = static_cast<u8>(args.tag);
		e.mapped = vm::check_addr(e.src, vm::page_readable, 16);

		if (e.mapped)
		{
			std::memcpy(e.landed, vm::_ptr<u8>(e.src), 16);
		}
	}

	{
		static atomic_t<u32> s_pc[16]{};
		static atomic_t<u32> s_pc_hits[16]{};

		u32 slot = 16;

		for (u32 i = 0; i < 16; i++)
		{
			const u32 have = s_pc[i].load();

			if (have == site) { slot = i; break; }

			if (!have && s_pc[i].compare_and_swap_test(0, site)) { slot = i; break; }
		}

		// Known site with budget left, or a site we could not track: log it.
		const u32 seen = slot < 16 ? ++s_pc_hits[slot] : 0;

		if (slot < 16 && seen > 64 && n % 64)
		{
			return;
		}
	}

	std::string head = "<unmapped>";

	if (vm::check_addr(args.eal, vm::page_readable, 16))
	{
		head = fmt::format("%08x %08x %08x %08x", vm::read32(args.eal), vm::read32(args.eal + 4),
			vm::read32(args.eal + 8), vm::read32(args.eal + 12));
	}

	spu_log.error("WATCH_LS[%u]: '%s' writes LS 0x%05x..0x%05x from EA 0x%08x (cmd 0x%x, tag %u) at pc 0x%05x: %s",
		n, spu ? *spu->spu_tname.load() : "?", lsa, lsa + args.size, args.eal, +args.cmd, args.tag,
		spu ? spu->pc : 0, head);
}

// A plain transfer over a watched word.
static void ppu_watch_dma(u32 eal, u32 size, u32 spu_id)
{
#if !ARMSX3_WATCH_HOOKS
	static_cast<void>(eal), static_cast<void>(size), static_cast<void>(spu_id);
	return;
#endif
	const int slot = ppu_watch_slot(eal, size);

	if (slot < 0)
	{
		return;
	}

	ppu_watch_record(slot, eal, vm::read32(g_ppu_watch[slot].load()), spu_id, static_cast<u16>(size), 2);

	if (ppu_watch_should_log(++g_ppu_watch_stats[slot].spu_put))
	{
		spu_log.error("WATCH[%d] 0x%x covered by an SPU PUT (eal=0x%x size=0x%x) from SPU 0x%x",
			slot, g_ppu_watch[slot].load(), eal, size, spu_id);
	}
}

// An atomic 128-byte store, which is how an SPU updates a line it shares with the PPU, and how
// this game's jobs report completion. Neither of these goes near do_dma_transfer.
//
// Whether it would take is the whole question: a store that keeps failing is a race nobody wins,
// one that keeps taking while the word stays zero is a job writing the wrong thing, and no store
// at all is work that was never queued. All three look identical from the waiting side.
// Whether the store would take has to be read before it runs; what it left behind has to be
// read after. Capture the first in the constructor, print the second from the destructor.
struct ppu_watch_putll_report
{
	const spu_thread& spu;
	const char* kind;
	int slot = -1;
	bool wrong_line = false;
	bool lost = false;
	u64 res = 0;

	ppu_watch_putll_report(const spu_thread& spu, u32 eal, const char* kind)
		: spu(spu), kind(kind), slot(ARMSX3_WATCH_HOOKS ? ppu_watch_slot(eal, 128) : -1)
	{
		if (slot < 0)
		{
			return;
		}

		const u32 line = eal & -128;
		res = vm::reservation_acquire(line);
		wrong_line = spu.raddr != line;
		lost = !wrong_line && spu.rtime != (res & -128);
	}

	~ppu_watch_putll_report()
	{
		if (slot < 0)
		{
			return;
		}

		const u32 w = g_ppu_watch[slot].load();
		auto& st = g_ppu_watch_stats[slot];

		if (wrong_line || lost)
		{
			ppu_watch_record(slot, w, vm::read32(w), spu.id, 128, 4);

		if (ppu_watch_should_log(++st.spu_ll_fail))
			{
				spu_log.error("WATCH[%d] 0x%x: SPU %s could not take from SPU 0x%x: rtime=0x%llx res=0x%llx %s",
					slot, w, kind, spu.id, spu.rtime, res, wrong_line ? "WRONG-LINE" : "LOST");
			}

			return;
		}

		const u32 after = vm::read32(w);
		const bool became_set = after && !st.last_value.exchange(after);

		ppu_watch_record(slot, w, after, spu.id, 128, 3);

		if (ppu_watch_should_log(++st.spu_ll_ok) || became_set)
		{
			spu_log.error("WATCH[%d] 0x%x: SPU %s took from SPU 0x%x, word now 0x%x%s",
				slot, w, kind, spu.id, after, became_set ? "  <-- SET" : "");
		}
	}
};

void spu_thread::do_dma_transfer(spu_thread* _this, const spu_mfc_cmd& args, u8* ls)
{
	// Per DMA transfer; only the destructor reads it, and only under perf_report.
	perf_meter<"DMA"_u32> perf_(nullptr);

	const bool is_get = (args.cmd & ~(MFC_BARRIER_MASK | MFC_FENCE_MASK | MFC_START_MASK)) == MFC_GET_CMD;

	u32 eal = args.eal;
	u32 lsa = args.lsa & 0x3ffff;

	// Code trust: report the local-storage write once the copy is done, whichever way this returns.
	// remote_dst is set when a PUT/SDCRZ lands in another SPU's local storage instead.
	struct trust_note
	{
		spu_thread* owner = nullptr;
		u32 lsa = 0, size = 0;
		bool remote = false;

		~trust_note()
		{
			if (owner)
			{
				owner->note_ls_write(lsa, size, remote);
			}
		}
	} trust_note_;

	if (is_get && _this && args.size)
	{
		trust_note_ = {_this, lsa, args.size, false};
	}

	// The SPU half of the PPU store watch. A SPURS job signals completion by writing a flag in
	// main memory, which reaches it as a PUT and through none of the paths a PPU store takes,
	// so a field with no PPU writer is expected to turn up here.
	if (!is_get) [[likely]]
	{
		ppu_watch_dma(eal, args.size, _this ? _this->id : 0);
		spu_put_ring_record(_this, args, ls + lsa);
	}
	else
	{
		spu_watch_ls_write(_this, args, lsa);

		// Killzone 3 builder-vs-traversal sync probe: log the SPU job's context GET (0x50 bytes into
		// the job context slot LS 0x30580). Correlated by EA with the "KZ3 CLEAR" line from the PPU
		// teardown to measure the GET->clear gap on ARM (x86 min is 7.6 ms). Off unless
		// ARMSX3_KZ3_SYNC=1; kz3_sync_probe_enabled() also confirms the title is right via the paired
		// PPU hook, but gate cheaply here on the exact shape first.
		if (args.size == 0x50 && lsa == 0x30580 && kz3_sync_probe_enabled()) [[unlikely]]
		{
			spu_log.error("KZ3 GET ea=0x%08x t=%llu spu=0x%x", eal, get_system_time(), _this ? _this->id : 0);
		}
	}

	// Registers at the last DMA both hosts issue in common.
	//
	// The overlay loader at pc=0x0451c pulls a job in as ten chunks, byte-identical on both hosts,
	// ending with lsa=0x30c00 eal=0x01381680 size=0x820. x86 then issues an ELEVENTH DMA
	// (lsa=0x31800 eal=0x0133ab80 size=0x890) whose code signals the wake-up; we issue nothing and
	// the game deadlocks. Both hosts execute pc=0x0451c constantly, the polled descriptors are
	// byte-identical, and the SPURS control block matches -- so whatever decides the eleventh
	// transfer is loop state held in REGISTERS at this instant, not in memory we have compared.
	// Dump them here and diff against the same moment on x86: the differing register is the
	// segment count, index, or table pointer that terminates the loop early.
	if (_this && is_get && lsa == 0x30c00 && args.size == 0x820) [[unlikely]]
	{
		static atomic_t<u32> s_regs_done{0};

		if (s_regs_done.fetch_add(1) < 2)
		{
			std::string regs;

			for (u32 i = 0; i < 128; i++)
			{
				const auto& r = _this->gpr[i];

				// Preformatted four words per register, 4 per line.
				fmt::append(regs, "%s r%-3u = %08x %08x %08x %08x", (i % 4 == 0 ? "\n    " : "   "),
					i, r._u32[3], r._u32[2], r._u32[1], r._u32[0]);
			}

			spu_log.warning("SPU regs at chunk-10 GET (lsa=0x30c00 eal=0x%08x size=0x%x) pc=0x%05x thread='%s':%s",
				eal, args.size, _this->pc, *_this->spu_tname.load(), regs);
		}
	}

	// GETs only, and one line per DISTINCT (lsa, size) shape.
	//
	// Third time a budget here has been eaten by a single repeating pattern: first the 0x80
	// descriptor polls, then 96 identical PUTs of 0x2800 from lsa 0x2ef80/0x31780 out to the
	// mapped 0x60000000 region, all inside 100ms. Volume is not the signal. Code ARRIVES, so only
	// GETs can be a workload load, and what matters is the VARIETY of destinations -- ARM executes
	// nothing above 0x29b48 while x86 runs the port-20 job at 0x32038, so the question is purely
	// which local-store addresses ever receive a code-sized fetch.
	// Any size once the destination is high, because the interesting transfer is the SHORT one.
	//
	// PhysWISE loads its workload as nine contiguous 0x4000 chunks, LS 0x0cc00 <- EA 0x0135d680
	// ending at LS 0x30c00. The next chunk in that sequence is issued as
	// `GETF 0x30c00:0x01381680 0x820` -- 0x820, not 0x4000 -- so the image stops at LS 0x31420,
	// and x86 throws the port-20 wake-up from 0x32038, which is 0xC18 bytes further in. A
	// `size >= 0x1000` filter cannot see that final short chunk, which is exactly the transfer
	// that matters. Log every GET landing at or past the tail of the image instead.
	if (_this && is_get && (args.size >= 0x1000 || lsa >= 0x2c000)) [[unlikely]]
	{
		static atomic_t<u32> s_shapes{0};
		static shared_mutex s_shape_mtx;
		static std::array<u64, 64> s_shape{};

		// Key on the destination alone, not (lsa, size).
		//
		// Keying on both let CompPatch's variable-size streaming into lsa=0x0c480 produce ~50
		// distinct shapes and eat the budget -- the fourth time a cap here has been consumed by one
		// repeating pattern. The question is only WHICH local-store addresses ever receive code, so
		// one line per destination is exactly the right resolution: ARM loads its PhysWISE workload
		// to 0x0b000..0x1c9d0 and its CompPatch workload to 0x03000..0x0c350, while x86 runs the
		// port-20 job at 0x32038, which is in neither range.
		const u64 shape = lsa;

		// Look without the lock first: entries are only appended, each written before the count
		// that publishes it, so the first `seen` are safe to read. Only a destination not seen yet
		// takes the lock. Taking it on every GET that passed the filter queued the SPU threads on it.
		const u32 seen = s_shapes.load();

		if (seen < 64 && std::find(s_shape.begin(), s_shape.begin() + seen, shape) == s_shape.begin() + seen)
		{
			bool fresh = false;
			{
				std::lock_guard lock(s_shape_mtx);

				const u32 n = s_shapes.load();

				if (n < 64 && std::find(s_shape.begin(), s_shape.begin() + n, shape) == s_shape.begin() + n)
				{
					s_shape[n] = shape;
					s_shapes.store(n + 1);
					fresh = true;
				}
			}

			if (fresh)
			{
				spu_log.warning("SPU code-sized GET: lsa=0x%05x eal=0x%08x size=0x%x tag=%u thread='%s'",
					lsa, eal, args.size, +args.tag, *_this->spu_tname.load());
			}
		}
	}

	// Keep src point to const
	u8* dst = nullptr;
	const u8* src = nullptr;

	std::tie(dst, src) = [&]() -> std::pair<u8*, const u8*>
	{
		u8* dst = vm::_ptr<u8>(eal);
		u8* src = ls + lsa;

		if (is_get)
		{
			std::swap(src, dst);
		}

		return {dst, src};
	}();

	// SPU Thread Group MMIO (LS and SNR) and RawSPU MMIO
	if (_this && eal >= RAW_SPU_BASE_ADDR)
	{
		if (g_cfg.core.mfc_debug && _this)
		{
			// TODO
		}

		const u32 index = (eal - SYS_SPU_THREAD_BASE_LOW) / SYS_SPU_THREAD_OFFSET; // thread number in group
		const u32 offset = (eal - SYS_SPU_THREAD_BASE_LOW) % SYS_SPU_THREAD_OFFSET; // LS offset or MMIO register

		if (eal < SYS_SPU_THREAD_BASE_LOW)
		{
			// RawSPU MMIO
			auto thread = idm::get_unlocked<named_thread<spu_thread>>(find_raw_spu((eal - RAW_SPU_BASE_ADDR) / RAW_SPU_OFFSET));

			if (!thread)
			{
				// Access Violation
			}
			else if ((eal - RAW_SPU_BASE_ADDR) % RAW_SPU_OFFSET + args.size - 1 < SPU_LS_SIZE) // LS access
			{
			}
			else if (u32 value; args.size == 4 && is_get && thread->read_reg(eal, value))
			{
				_this->_ref<u32>(lsa) = value;
				return;
			}
			else if (args.size == 4 && !is_get && thread->write_reg(eal, args.cmd != MFC_SDCRZ_CMD ? + _this->_ref<u32>(lsa) : 0))
			{
				return;
			}
			else if (!spu_is_killzone3())
			{
				fmt::throw_exception("Invalid RawSPU MMIO offset (cmd=[%s])", args);
			}
			// else Killzone 3: a garbage EA computed during the builder-vs-traversal race reaches
			// here; fall through so the unbacked guard below zero-fills it instead of killing the SPU
			// thread. Pairs with the graceful-bail in A(); other titles keep the original throw.
		}
		else if (_this->get_type() >= spu_type::raw)
		{
			// Access Violation
		}
		else if (_this->group && _this->group->threads_map[index] != -1)
		{
			auto& spu = static_cast<spu_thread&>(*_this->group->threads[_this->group->threads_map[index]]);

#ifdef __APPLE__
			if (offset < SPU_LS_SIZE) // LS access
			{
				if (offset + args.size > SPU_LS_SIZE)
				{
					fmt::throw_exception("MMIO DMA out of range! (cmd=[%s])", args);
				}

#else
			if (offset + args.size <= SPU_LS_SIZE) // LS access
			{
#endif
				// redirect access
				if (auto ptr = spu.ls + offset; is_get)
					src = ptr;
				else
				{
					dst = ptr;

					trust_note_ = {&spu, offset, args.size, &spu != _this};
				}
			}
			else if (!is_get && args.size == 4 && (offset == SYS_SPU_THREAD_SNR1 || offset == SYS_SPU_THREAD_SNR2))
			{
				spu.push_snr(SYS_SPU_THREAD_SNR2 == offset, args.cmd != MFC_SDCRZ_CMD ? +_this->_ref<u32>(lsa) : 0);
				return;
			}
			else if (!spu_is_killzone3())
			{
				fmt::throw_exception("Invalid MMIO offset (cmd=[%s])", args);
			}
			// else Killzone 3: same as above, a garbage EA from the race reaches here (e.g. a 0x50
			// descriptor refill to an MMIO-range address at pc 0x1ac40). Fall through to the unbacked
			// guard so it is zero-filled and survived rather than throwing and killing the thread.
		}
		else
		{
			// Access Violation
		}
	}

	// A transfer whose guest side is not backed by anything kills the SPU thread: the copy below
	// faults in the host and the access-violation handler stops it mid-transfer. Hardware does not
	// do that. On a real MFC an invalid effective address raises a class-2 DMA segment/alignment
	// interrupt against the SPU, which the running code can survive.
	//
	// Killzone 3's Havok KD-tree traversal reaches this roughly once per run out of ~14,600 cache
	// refills. Everything about that one refill is correct, and was measured rather than assumed:
	// the line it read is byte for byte identical to guest memory captured at the same instant, in
	// the cache set most exposed to being overwritten by other transfers; the guard at LS 0x21200
	// evaluates correctly; `shli` does what the CBEA says. The node simply holds a value where a
	// packed pointer belongs, and the job multiplies it by 16 with no range check of its own -- a
	// valid packed pointer must be below 0x10000000 for `value * 16` to stay inside 32 bits.
	//
	// Zeros are what let the guest recover rather than merely survive: the traversal's own
	// terminator is `word1 <= 0` (`cgti`/`brz` at LS 0x21220), so a zero-filled line ends that
	// branch, pops the worklist and carries on.
	//
	// This sits AFTER the MMIO block on purpose. The bad effective addresses land on both sides of
	// RAW_SPU_BASE_ADDR -- 0x300 below it, 0xffff9e81 above -- and the ones above reach the three
	// "Access Violation" fall-throughs there, which leave src/dst still pointing at
	// vm::_ptr<u8>(eal). Testing for "the MMIO path never redirected it" catches all of them
	// without duplicating that resolution logic. An earlier version of this guard sat before the
	// block with an `eal < RAW_SPU_BASE_ADDR` condition and missed exactly those cases.
	//
	// Loud, not silent: this masks a genuine guest error, so every distinct pc says so once. A game
	// printing these in a loop means the transfer is not its problem and the log is the lead.
	if (args.size && args.cmd != MFC_SDCRZ_CMD) [[likely]]
	{
		const u8* const guest = vm::_ptr<u8>(eal);

		// Raw SPU local storage is ordinary vm memory, mapped at its MMIO address for as long as
		// that raw SPU exists -- which is why the RawSPU branch above leaves those transfers to the
		// plain copy instead of redirecting them. So it is checked like any other address. Taking
		// "not redirected" as "unbacked" here zero-filled Ratchet & Clank: Tools of Destruction's
		// raw SPU 0 reading its partner's local store (GET from 0xe0124200); the SPU then chased
		// the zeros to address 0 and died, and the game sat on a black screen after its first
		// cutscene. A raw SPU that does not exist has nothing mapped, so it still counts as unbacked.
		const bool raw_spu_ls = eal >= RAW_SPU_BASE_ADDR && eal < SYS_SPU_THREAD_BASE_LOW &&
			(eal - RAW_SPU_BASE_ADDR) % RAW_SPU_OFFSET + args.size - 1 < SPU_LS_SIZE;

		const bool unbacked = eal >= RAW_SPU_BASE_ADDR && !raw_spu_ls
			? (is_get ? src == guest : dst == guest) // the MMIO block declined to redirect it
			: !vm::check_addr(eal, is_get ? vm::page_readable : vm::page_writable, args.size);

		// A game that pages its own memory (sys_mmapper_enable_page_fault_notification) expects a
		// transfer into a page it has not mapped yet to fault: the kernel tells the game's handler
		// thread, which maps the page, and the transfer then goes through. Dropping or zero-filling
		// it instead loses the data. Gran Turismo 6 (BCES01893, issue #187) unpacks its save that
		// way: an SPU job PUTs 16KB of it to 0x61200000 before that page is mapped, this guard
		// dropped it, and the game deserialised a save with a hole in it and read a null pointer
		// on every boot once the save held its first race. 0.9.9, before the guard, was fine.
		// Leave those transfers to fault like any other access, as upstream does.
		const auto game_handles_faults = [&]() -> bool
		{
#if defined(__APPLE__) || defined(__ANDROID__)
			// A raw SPU command issued by a PPU over MMIO has no spu_thread, and vm::get would throw
			if (!_this)
			{
				return false;
			}

#endif
			const auto area = vm::get(vm::any, eal);

			if (!area)
			{
				return false;
			}

			auto& pf_entries = g_fxo->get<page_fault_notification_entries>();
			reader_lock lock(pf_entries.mutex);

			for (const auto& entry : pf_entries.entries)
			{
				if (entry.start_addr == area->addr)
				{
					return true;
				}
			}

			return false;
		};

		if (unbacked && !game_handles_faults()) [[unlikely]]
		{
			const u32 at = _this ? _this->pc : 0;

			static atomic_t<u32> s_seen[16]{};
			static atomic_t<u32> s_count{0};

			bool first = true;

			for (auto& slot : s_seen)
			{
				if (slot == at)
				{
					first = false;
					break;
				}

				if (u32 expected = 0; slot.compare_exchange(expected, at))
				{
					break;
				}
			}

			if (first && s_count++ < 16)
			{
				spu_log.error("DMA %s unbacked 0x%x (size 0x%x, lsa 0x%x) at pc 0x%05x: %s instead "
					"of killing the thread", is_get ? "GET from" : "PUT to", eal, args.size, lsa, at,
					is_get ? "zero-filling" : "dropping");
			}

			spu_ls_ring_dump(_this, "unbacked DMA");

			if (is_get)
			{
				std::memset(ls + lsa, 0, std::min<u32>(args.size, SPU_LS_SIZE - lsa));
			}

			return;
		}
	}

	// Cleanup: if PUT or GET happens after PUTLLC failure, it's too complicated and it's easier to just give up
	if (_this)
	{
		_this->last_faddr = 0;
	}

	// It is so rare that optimizations are not implemented (TODO)
	alignas(64) static constexpr u8 zero_buf[0x10000]{};

	if (args.cmd == MFC_SDCRZ_CMD)
	{
		src = zero_buf;
	}

	rsx::reservation_lock<false, 1> rsx_lock(eal, args.size, !is_get && (g_cfg.video.strict_rendering_mode || (g_cfg.core.rsx_fifo_accuracy && !g_cfg.core.spu_accurate_dma && eal < rsx::constants::local_mem_base)));

#ifdef __APPLE__
	// Make 128-byte GET & PUT atomic by default (fast check)
	if (!is_get || g_cfg.core.spu_accurate_dma || u64{eal & 127} + args.size - 128 == 0)  [[unlikely]]
#else
	if (!is_get || g_cfg.core.spu_accurate_dma)  [[unlikely]]
#endif
	{
		perf_meter<"ADMA_GET"_u64> perf_get = perf_;
		perf_meter<"ADMA_PUT"_u64> perf_put = perf_;

		cpu_thread* _cpu = _this ? _this : get_current_cpu_thread();

		atomic_t<u64, 128>* range_lock = nullptr;

		if (!_this) [[unlikely]]
		{
			if (_cpu->get_class() == thread_class::spu)
			{
				// Use range_lock of current SPU thread for range locks
				range_lock = static_cast<spu_thread*>(_cpu)->range_lock;
			}
			else
			{
				goto plain_access;
			}
		}
		else
		{
			range_lock = _this->range_lock;
		}

		utils::prefetch_write(range_lock);

		for (u32 size = args.size, size0; is_get; size -= size0, dst += size0, src += size0, eal += size0)
		{
			size0 = std::min<u32>(128 - (eal & 127), size);

			for (u64 i = 0;; [&]()
			{
				if (_cpu->state)
				{
					_cpu->check_state();
				}
				else if (++i < 25) [[likely]]
				{
					busy_wait(300);
				}
				else
				{
					_cpu->state += cpu_flag::wait + cpu_flag::temp;
					std::this_thread::yield();
					_cpu->check_state();
				}
			}())
			{
				const u64 time0 = vm::reservation_acquire(eal);

				if (time0 & 127)
				{
					continue;
				}

				const auto cpu = get_current_cpu_thread<spu_thread>();

				alignas(64) u8 temp[128];
				u8* dst0 = cpu && (eal & -128) == cpu->raddr ? temp : dst;

				if (dst0 == +temp && time0 != cpu->rtime)
				{
					// Validate rtime for read data
					cpu->set_events(SPU_EVENT_LR);
					cpu->raddr = 0;
				}

				switch (size0)
				{
				case 1:
				{
					*reinterpret_cast<u8*>(dst0) = *reinterpret_cast<const u8*>(src);
					break;
				}
				case 2:
				{
					*reinterpret_cast<u16*>(dst0) = *reinterpret_cast<const u16*>(src);
					break;
				}
				case 4:
				{
					*reinterpret_cast<u32*>(dst0) = *reinterpret_cast<const u32*>(src);
					break;
				}
				case 8:
				{
					*reinterpret_cast<u64*>(dst0) = *reinterpret_cast<const u64*>(src);
					break;
				}
				case 128:
				{
					mov_rdata(*reinterpret_cast<spu_rdata_t*>(dst0), *reinterpret_cast<const spu_rdata_t*>(src));
					break;
				}
				default:
				{
					auto dst1 = dst0;
					auto src1 = src;
					auto size1 = size0;

					while (size1)
					{
						*reinterpret_cast<v128*>(dst1) = *reinterpret_cast<const v128*>(src1);

						dst1 += 16;
						src1 += 16;
						size1 -= 16;
					}

					break;
				}
				}

				// Keep the copy above ahead of the timestamp check below
				atomic_fence_acquire();

				if (time0 != vm::reservation_acquire(eal) || (size0 == 128 && !cmp_rdata(*reinterpret_cast<spu_rdata_t*>(dst0), *reinterpret_cast<const spu_rdata_t*>(src))))
				{
					continue;
				}

				if (dst0 == +temp)
				{
					// Write to LS
					std::memcpy(dst, dst0, size0);

					// Validate data
					if (std::memcmp(dst0, &cpu->rdata[eal & 127], size0) != 0)
					{
						cpu->set_events(SPU_EVENT_LR);
						cpu->raddr = 0;
					}
				}

				break;
			}

			if (size == size0)
			{
				if (g_cfg.core.mfc_debug && _this)
				{
					auto& dump = _this->mfc_history[_this->mfc_dump_idx++ % spu_thread::max_mfc_dump_idx];
					dump.cmd = args;
					dump.cmd.eah = _this->pc;
					dump.block_hash = _this->block_hash;
					std::memcpy(dump.data, is_get ? dst : src, std::min<u32>(args.size, 128));
				}

				return;
			}
		}

#ifdef __APPLE__
		if (eal >= RAW_SPU_BASE_ADDR)
		{
			// Cannot use accurate DMA path
		}
		// Make 128 byte PUT atomic
		// Plus MGS4 specific accuracy improvement: this is not a hack, it is selective accuracy improvement
		else if (g_cfg.core.spu_accurate_dma || ((eal & 127) == 0 && (args.size == 128 || args.lsa == 0xb100) && ~args.cmd & MFC_LIST_MASK)) [[unlikely]]
#else
		if (g_cfg.core.spu_accurate_dma) [[unlikely]]
#endif
		{
			for (u32 size0, size = args.size;; size -= size0, dst += size0, src += size0, eal += size0)
			{
				size0 = std::min<u32>(128 - (eal & 127), size);

#ifdef __APPLE__
				if (size0 == 128u)
#else
				if (size0 == 128u && g_cfg.core.accurate_cache_line_stores)
#endif
				{
					// As atomic as PUTLLUC
					do_cell_atomic_128_store(eal, src, false);

					if (size == size0)
					{
						break;
					}

					continue;
				}

				// Lock each cache line
				auto& res = vm::reservation_acquire(eal);

				// Lock each bit corresponding to a byte being written, using some free space in reservation memory
#ifdef __APPLE__
				auto* bits = utils::bless<atomic_t<u128>>(vm::g_reservations + (vm::reservation_slot_offset(eal) + 16));
#else
				auto* bits = utils::bless<atomic_t<u128>>(vm::g_reservations + ((eal & 0xff80) / 2 + 16));
#endif

				// Get writing mask
				const u128 wmask = (~u128{} << (eal & 127)) & (~u128{} >> (127 - ((eal + size0 - 1) & 127)));
				//const u64 start = (eal & 127) / 2;
				//const u64 _end_ = ((eal + size0 - 1) & 127) / 2;
				//const u64 wmask = (UINT64_MAX << start) & (UINT64_MAX >> (63 - _end_));

				u128 old = 0;

				for (u64 i = 0; i != umax; [&]()
				{
					if (_cpu->state & cpu_flag::pause)
					{
						const bool ok = cpu_thread::if_suspended<0>(_cpu, {dst, dst + 64, &res}, [&]
						{
							std::memcpy(dst, src, size0);
							res += 128;
						});

						if (ok)
						{
							// Exit loop and function
							i = -1;
							bits = nullptr;
							return;
						}
					}

					if (true || ++i < 10)
					{
						busy_wait(500);
					}
					else
					{
						// Wait
						_cpu->state += cpu_flag::wait + cpu_flag::temp;
						// bits->wait(old, wmask);
						_cpu->check_state();
					}
				}())
				{
					// Completed in suspend_all()
					if (!bits)
					{
						break;
					}

					bool ok = false;

					std::tie(old, ok) = bits->fetch_op([&](u128& v)
					{
						if (v & wmask)
						{
							return false;
						}

						v |= wmask;
						return true;
					});

					if (ok) [[likely]]
					{
						break;
					}
				}

				if (!bits)
				{
					if (size == size0)
					{
						break;
					}

					continue;
				}

				// Lock reservation (shared)
				auto [_oldd, _ok] = res.fetch_op([&](u64& r)
				{
					if (r & vm::rsrv_unique_lock)
					{
						return false;
					}

					r += 1;
					return true;
				});

				if (!_ok)
				{
					vm::reservation_shared_lock_internal(res);
				}

				// Obtain range lock as normal store
				vm::range_lock(range_lock, eal, size0);

				switch (size0)
				{
				case 1:
				{
					*reinterpret_cast<u8*>(dst) = *reinterpret_cast<const u8*>(src);
					break;
				}
				case 2:
				{
					*reinterpret_cast<u16*>(dst) = *reinterpret_cast<const u16*>(src);
					break;
				}
				case 4:
				{
					*reinterpret_cast<u32*>(dst) = *reinterpret_cast<const u32*>(src);
					break;
				}
				case 8:
				{
					*reinterpret_cast<u64*>(dst) = *reinterpret_cast<const u64*>(src);
					break;
				}
				case 128:
				{
					mov_rdata(*reinterpret_cast<spu_rdata_t*>(dst), *reinterpret_cast<const spu_rdata_t*>(src));
					break;
				}
				default:
				{
					auto _dst = dst;
					auto _src = src;
					auto _size = size0;

					while (_size)
					{
						*reinterpret_cast<v128*>(_dst) = *reinterpret_cast<const v128*>(_src);

						_dst += 16;
						_src += 16;
						_size -= 16;
					}

					break;
				}
				}

				range_lock->release(0);

				res += 127;

				// Release bits and notify
				bits->atomic_op([&](u128& v)
				{
					v &= ~wmask;
				});

				// bits->notify_all(wmask);

				if (size == size0)
				{
					break;
				}
			}

			//atomic_fence_seq_cst();

			if (g_cfg.core.mfc_debug && _this)
			{
				auto& dump = _this->mfc_history[_this->mfc_dump_idx++ % spu_thread::max_mfc_dump_idx];
				dump.cmd = args;
				dump.cmd.eah = _this->pc;
				dump.block_hash = _this->block_hash;
				std::memcpy(dump.data, is_get ? dst : src, std::min<u32>(args.size, 128));
			}

			return;
		}
		else
		{
			perf_put.reset();
			perf_get.reset();
		}

		perf_meter<"DMA_PUT"_u64> perf2 = perf_;

		switch (u32 size = args.size)
		{
		case 1:
		{
			vm::range_lock<1>(range_lock, eal, 1);
			*reinterpret_cast<u8*>(dst) = *reinterpret_cast<const u8*>(src);
			range_lock->release(0);
			break;
		}
		case 2:
		{
			vm::range_lock<2>(range_lock, eal, 2);
			*reinterpret_cast<u16*>(dst) = *reinterpret_cast<const u16*>(src);
			range_lock->release(0);
			break;
		}
		case 4:
		{
			vm::range_lock<4>(range_lock, eal, 4);
			*reinterpret_cast<u32*>(dst) = *reinterpret_cast<const u32*>(src);
			range_lock->release(0);
			break;
		}
		case 8:
		{
			vm::range_lock<8>(range_lock, eal, 8);
			*reinterpret_cast<u64*>(dst) = *reinterpret_cast<const u64*>(src);
			range_lock->release(0);
			break;
		}
		default:
		{
			if (eal >> 28 == rsx::constants::local_mem_base >> 28)
			{
				if (size > s_rep_movsb_threshold)
				{
					__movsb(dst, src, size);
				}
				else
				{
					// Avoid unaligned stores in mov_rdata_avx
					if (reinterpret_cast<u64>(dst) & 0x10)
					{
						*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

						dst += 16;
						src += 16;
						size -= 16;
					}

					while (size >= 128)
					{
						mov_rdata(*reinterpret_cast<spu_rdata_t*>(dst), *reinterpret_cast<const spu_rdata_t*>(src));

						dst += 128;
						src += 128;
						size -= 128;
					}

					while (size)
					{
						*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

						dst += 16;
						src += 16;
						size -= 16;
					}
				}

				break;
			}

			if (((eal & 127) + size) <= 128)
			{
				vm::range_lock(range_lock, eal, size);

				while (size)
				{
					*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

					dst += 16;
					src += 16;
					size -= 16;
				}

				range_lock->release(0);
				break;
			}

			u32 range_addr = eal & -128;
			u32 range_end = utils::align(eal + size, 128);

			// Handle the case of crossing 64K page borders (TODO: maybe split in 4K fragments?)
			if (range_addr >> 16 != (range_end - 1) >> 16)
			{
				u32 nexta = range_end & -65536;
				u32 size0 = nexta - eal;
				size -= size0;

				// Split locking + transfer in two parts (before 64K border, and after it)
				vm::range_lock(range_lock, range_addr, size0);

				if (size > s_rep_movsb_threshold)
				{
					__movsb(dst, src, size0);
					dst += size0;
					src += size0;
				}
				else
				{
					// Avoid unaligned stores in mov_rdata_avx
					if (reinterpret_cast<u64>(dst) & 0x10)
					{
						*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

						dst += 16;
						src += 16;
						size0 -= 16;
					}

					while (size0 >= 128)
					{
						mov_rdata(*reinterpret_cast<spu_rdata_t*>(dst), *reinterpret_cast<const spu_rdata_t*>(src));

						dst += 128;
						src += 128;
						size0 -= 128;
					}

					while (size0)
					{
						*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

						dst += 16;
						src += 16;
						size0 -= 16;
					}
				}

				range_lock->release(0);
				range_addr = nexta;
			}

			vm::range_lock(range_lock, range_addr, range_end - range_addr);

			if (size > s_rep_movsb_threshold)
			{
				__movsb(dst, src, size);
			}
			else
			{
				// Avoid unaligned stores in mov_rdata_avx
				if (reinterpret_cast<u64>(dst) & 0x10)
				{
					*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

					dst += 16;
					src += 16;
					size -= 16;
				}

				while (size >= 128)
				{
					mov_rdata(*reinterpret_cast<spu_rdata_t*>(dst), *reinterpret_cast<const spu_rdata_t*>(src));

					dst += 128;
					src += 128;
					size -= 128;
				}

				while (size)
				{
					*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

					dst += 16;
					src += 16;
					size -= 16;
				}
			}

			range_lock->release(0);
			break;
		}
		}

		if (g_cfg.core.mfc_debug && _this)
		{
			auto& dump = _this->mfc_history[_this->mfc_dump_idx++ % spu_thread::max_mfc_dump_idx];
			dump.cmd = args;
			dump.cmd.eah = _this->pc;
			dump.block_hash = _this->block_hash;
			std::memcpy(dump.data, is_get ? dst : src, std::min<u32>(args.size, 128));
		}

		return;
	}

plain_access:

	switch (u32 size = args.size)
	{
	case 1:
	{
		*reinterpret_cast<u8*>(dst) = *reinterpret_cast<const u8*>(src);
		break;
	}
	case 2:
	{
		*reinterpret_cast<u16*>(dst) = *reinterpret_cast<const u16*>(src);
		break;
	}
	case 4:
	{
		*reinterpret_cast<u32*>(dst) = *reinterpret_cast<const u32*>(src);
		break;
	}
	case 8:
	{
		*reinterpret_cast<u64*>(dst) = *reinterpret_cast<const u64*>(src);
		break;
	}
	default:
	{
		if (size > s_rep_movsb_threshold)
		{
			__movsb(dst, src, size);
		}
		else
		{
			// Avoid unaligned stores in mov_rdata_avx
			if (reinterpret_cast<u64>(dst) & 0x10)
			{
				*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

				dst += 16;
				src += 16;
				size -= 16;
			}

			while (size >= 128)
			{
				mov_rdata(*reinterpret_cast<spu_rdata_t*>(dst), *reinterpret_cast<const spu_rdata_t*>(src));

				dst += 128;
				src += 128;
				size -= 128;
			}

			while (size)
			{
				*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

				dst += 16;
				src += 16;
				size -= 16;
			}
		}

		break;
	}
	}

#if defined(__APPLE__) && defined(ARCH_ARM64)
	// ARM lets later loads pass this GET's plain loads, which x86 never allows
	if (is_get)
	{
		atomic_fence_acquire();
	}

#endif
	if (g_cfg.core.mfc_debug && _this)
	{
		auto& dump = _this->mfc_history[_this->mfc_dump_idx++ % spu_thread::max_mfc_dump_idx];
		dump.cmd = args;
		dump.cmd.eah = _this->pc;
		dump.block_hash = _this->block_hash;
		std::memcpy(dump.data, is_get ? dst : src, std::min<u32>(args.size, 128));
	}
}

bool spu_thread::do_dma_check(const spu_mfc_cmd& args)
{
	const u32 mask = std::rotl<u32>(1, args.tag);

	if (mfc_barrier & mask || (args.cmd & (MFC_BARRIER_MASK | MFC_FENCE_MASK) && mfc_fence & mask)) [[unlikely]]
	{
		// Check for special value combination (normally impossible)
		if (false)
		{
			// Update barrier/fence masks if necessary
			mfc_barrier = 0;
			mfc_fence = 0;

			for (u32 i = 0; i < mfc_size; i++)
			{
				if ((mfc_queue[i].cmd & ~0xc) == MFC_BARRIER_CMD)
				{
					mfc_barrier |= -1;
					mfc_fence |= std::rotl<u32>(1, mfc_queue[i].tag);
					continue;
				}

				if (true)
				{
					const u32 _mask = std::rotl<u32>(1u, mfc_queue[i].tag);

					// A command with barrier hard blocks that tag until it's been dealt with
					if (mfc_queue[i].cmd & MFC_BARRIER_MASK)
					{
						mfc_barrier |= _mask;
					}

					// A new command that has a fence can't be executed until the stalled list has been dealt with
					mfc_fence |= _mask;
				}
			}

			if (mfc_barrier & mask || (args.cmd & MFC_FENCE_MASK && mfc_fence & mask))
			{
				return false;
			}

			return true;
		}

		return false;
	}

	return true;
}

bool spu_thread::do_list_transfer(spu_mfc_cmd& args)
{
	if (args.size == 0)
	{
		return true;
	}

	perf_meter<"MFC_LIST"_u64> perf0(nullptr);

	// Amount of elements to fetch in one go
	constexpr u32 fetch_size = 6;

	struct alignas(8) list_element
	{
		u8 sb; // Stall-and-Notify bit (0x80)
		u8 pad;
		be_t<u16> ts; // List Transfer Size
		be_t<u32> ea; // External Address Low
	};

	alignas(16) list_element items[fetch_size];
	static_assert(sizeof(v128) % sizeof(list_element) == 0);

	spu_mfc_cmd transfer;
	transfer.eah  = 0;
	transfer.tag  = args.tag;
	transfer.cmd  = MFC{static_cast<u8>(args.cmd & ~0xf)};

	u32 index = fetch_size;

	auto item_ptr = _ptr<const list_element>(args.eal & 0x3fff8);
	u32 arg_lsa = args.lsa & 0x3fff0;

	// Code trust: a GET list fills local storage from the first lsa onwards; report what it wrote
	struct list_trust_note
	{
		spu_thread* owner;
		const u32 start;
		const u32& cur;

		~list_trust_note()
		{
			if (owner && cur != start)
			{
				owner->note_ls_write(start, cur - start);
			}
		}
	} list_trust_note_{(args.cmd & MFC_GET_CMD) ? this : nullptr, arg_lsa, arg_lsa};
	u32 arg_size = args.size;

	u8 optimization_compatible = transfer.cmd & (MFC_GET_CMD | MFC_PUT_CMD);

	// The watch sits in do_dma_transfer, and the two inlined paths below never call it, so a
	// watched run takes the unoptimized one element at a time route. Slower, and only while
	// ARMSX3_WATCH_LS is set.
	if (spu_log.trace || g_cfg.core.spu_accurate_dma || g_cfg.core.mfc_debug || spu_ls_watch_enabled())
	{
		optimization_compatible = 0;
	}

	rsx::reservation_lock<false, 1> rsx_lock(0, 128, optimization_compatible == MFC_PUT_CMD && (g_cfg.video.strict_rendering_mode || (g_cfg.core.rsx_fifo_accuracy && !g_cfg.core.spu_accurate_dma)));

	constexpr u32 ts_mask = 0x7fff;

	// Assume called with size greater than 0
	while (true)
	{
		// Check if fetching is needed
		if (index == fetch_size)
		{
			const v128 data0 = v128::loadu(item_ptr, 0);
			const v128 data1 = v128::loadu(item_ptr, 1);
			const v128 data2 = v128::loadu(item_ptr, 2);

			// In a perfect world this would not be needed until after the if but relying on the compiler to keep the elements in SSE registers through it all is unrealistic
			std::memcpy(&items[sizeof(v128) / sizeof(list_element) * 0], &data0, sizeof(v128));
			std::memcpy(&items[sizeof(v128) / sizeof(list_element) * 1], &data1, sizeof(v128));
			std::memcpy(&items[sizeof(v128) / sizeof(list_element) * 2], &data2, sizeof(v128));

			u32 s_size = data0._u32[0];

			// We need to verify matching between odd and even elements (vector test is position independent)
			// 0-5 is the most unlikely couple match for many reasons so it skips the entire check very efficiently in most cases
			// Assumes padding bits should match
			if (optimization_compatible == MFC_GET_CMD && s_size == data0._u32[2] && arg_size >= fetch_size * 8)
			{
				const v128 ored = (data0 | data1 | data2) & v128::from64p(std::bit_cast<be_t<u64>>(1ull << 63 | (u64{ts_mask} << 32) | 0xe000'0000));
				const v128 anded = (data0 & data1 & data2) & v128::from64p(std::bit_cast<be_t<u64>>(0xe000'0000 | (u64{ts_mask} << 32)));

				// Tests:
				// 1. Unset stall-and-notify bit on all 6 elements
				// 2. Equality of transfer size across all 6 elements
				// 3. Be in the same 512mb region, this is because this case is not expected to be broken usually and we need to ensure MMIO is not involved in any of the transfers (assumes MMIO to be so rare that this is the last check)
				if (ored == anded && items[0].ea < RAW_SPU_BASE_ADDR && items[1].ea < RAW_SPU_BASE_ADDR)
				{
					// Execute the postponed byteswapping and masking
					s_size = std::bit_cast<be_t<u32>>(s_size) & ts_mask;

					u8* src = vm::_ptr<u8>(0);
					u8* dst = this->ls + arg_lsa;

					// Assume success, prepare the next elements
					arg_lsa += fetch_size * utils::align<u32>(s_size, 16);
					item_ptr += fetch_size;
					arg_size -= fetch_size * 8;

					// Type which is friendly for fused address calculations
					constexpr usz _128 = 128;

					// This whole function relies on many constraints to be met (crashes real MFC), we can a have minor optimization assuming EA alignment to be +16 with +16 byte transfers
#define MOV_T(type, index, _ea) { const usz ea = _ea; *reinterpret_cast<type*>(dst + index * utils::align<u32>(sizeof(type), 16) + ea % (sizeof(type) < 16 ? 16 : 1)) = *reinterpret_cast<const type*>(src + ea); } void()
#define MOV_128(index, ea) mov_rdata(*reinterpret_cast<decltype(rdata)*>(dst + index * _128), *reinterpret_cast<const decltype(rdata)*>(src + (ea)))

					switch (s_size)
					{
					case 0:
					{
						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 1:
					{
						MOV_T(u8, 0, items[0].ea);
						MOV_T(u8, 1, items[1].ea);
						MOV_T(u8, 2, items[2].ea);
						MOV_T(u8, 3, items[3].ea);
						MOV_T(u8, 4, items[4].ea);
						MOV_T(u8, 5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 2:
					{
						MOV_T(u16, 0, items[0].ea);
						MOV_T(u16, 1, items[1].ea);
						MOV_T(u16, 2, items[2].ea);
						MOV_T(u16, 3, items[3].ea);
						MOV_T(u16, 4, items[4].ea);
						MOV_T(u16, 5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 4:
					{
						MOV_T(u32, 0, items[0].ea);
						MOV_T(u32, 1, items[1].ea);
						MOV_T(u32, 2, items[2].ea);
						MOV_T(u32, 3, items[3].ea);
						MOV_T(u32, 4, items[4].ea);
						MOV_T(u32, 5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 8:
					{
						MOV_T(u64, 0, items[0].ea);
						MOV_T(u64, 1, items[1].ea);
						MOV_T(u64, 2, items[2].ea);
						MOV_T(u64, 3, items[3].ea);
						MOV_T(u64, 4, items[4].ea);
						MOV_T(u64, 5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 16:
					{
						MOV_T(v128, 0, items[0].ea);
						MOV_T(v128, 1, items[1].ea);
						MOV_T(v128, 2, items[2].ea);
						MOV_T(v128, 3, items[3].ea);
						MOV_T(v128, 4, items[4].ea);
						MOV_T(v128, 5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 32:
					{
						struct mem
						{
							v128 a[2];
						};

						MOV_T(mem, 0, items[0].ea);
						MOV_T(mem, 1, items[1].ea);
						MOV_T(mem, 2, items[2].ea);
						MOV_T(mem, 3, items[3].ea);
						MOV_T(mem, 4, items[4].ea);
						MOV_T(mem, 5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 48:
					{
						struct mem
						{
							v128 a[3];
						};

						MOV_T(mem, 0, items[0].ea);
						MOV_T(mem, 1, items[1].ea);
						MOV_T(mem, 2, items[2].ea);
						MOV_T(mem, 3, items[3].ea);
						MOV_T(mem, 4, items[4].ea);
						MOV_T(mem, 5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 64:
					{
						struct mem
						{
							v128 a[4];
						};

						// TODO: Optimize (4 16-bytes movings is bad)
						MOV_T(mem, 0, items[0].ea);
						MOV_T(mem, 1, items[1].ea);
						MOV_T(mem, 2, items[2].ea);
						MOV_T(mem, 3, items[3].ea);
						MOV_T(mem, 4, items[4].ea);
						MOV_T(mem, 5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 128:
					{
						MOV_128(0, items[0].ea);
						MOV_128(1, items[1].ea);
						MOV_128(2, items[2].ea);
						MOV_128(3, items[3].ea);
						MOV_128(4, items[4].ea);
						MOV_128(5, items[5].ea);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 256:
					{
						const usz ea0 = items[0].ea;
						MOV_128(0, ea0 + 0);
						MOV_128(1, ea0 + _128);
						const usz ea1 = items[1].ea;
						MOV_128(2, ea1 + 0);
						MOV_128(3, ea1 + _128);
						const usz ea2 = items[2].ea;
						MOV_128(4, ea2 + 0);
						MOV_128(5, ea2 + _128);
						const usz ea3 = items[3].ea;
						MOV_128(6, ea3 + 0);
						MOV_128(7, ea3 + _128);
						const usz ea4 = items[4].ea;
						MOV_128(8, ea4 + 0);
						MOV_128(9, ea4 + _128);
						const usz ea5 = items[5].ea;
						MOV_128(10, ea5 + 0);
						MOV_128(11, ea5 + _128);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					case 512:
					{
						const usz ea0 = items[0].ea;
						MOV_128(0 , ea0 + _128 * 0);
						MOV_128(1 , ea0 + _128 * 1);
						MOV_128(2 , ea0 + _128 * 2);
						MOV_128(3 , ea0 + _128 * 3);
						const usz ea1 = items[1].ea;
						MOV_128(4 , ea1 + _128 * 0);
						MOV_128(5 , ea1 + _128 * 1);
						MOV_128(6 , ea1 + _128 * 2);
						MOV_128(7 , ea1 + _128 * 3);
						const usz ea2 = items[2].ea;
						MOV_128(8 , ea2 + _128 * 0);
						MOV_128(9 , ea2 + _128 * 1);
						MOV_128(10, ea2 + _128 * 2);
						MOV_128(11, ea2 + _128 * 3);
						const usz ea3 = items[3].ea;
						MOV_128(12, ea3 + _128 * 0);
						MOV_128(13, ea3 + _128 * 1);
						MOV_128(14, ea3 + _128 * 2);
						MOV_128(15, ea3 + _128 * 3);
						const usz ea4 = items[4].ea;
						MOV_128(16, ea4 + _128 * 0);
						MOV_128(17, ea4 + _128 * 1);
						MOV_128(18, ea4 + _128 * 2);
						MOV_128(19, ea4 + _128 * 3);
						const usz ea5 = items[5].ea;
						MOV_128(20, ea5 + _128 * 0);
						MOV_128(21, ea5 + _128 * 1);
						MOV_128(22, ea5 + _128 * 2);
						MOV_128(23, ea5 + _128 * 3);

						if (!arg_size)
						{
							return true;
						}

						continue;
					}
					default:
					{
						// TODO: Are more cases common enough? (in the range of less than 512 bytes because for more than that the optimization is doubtful)
						break;
					}
					}
#undef MOV_T
#undef MOV_128
					// Optimization miss, revert changes
					arg_lsa -= fetch_size * utils::align<u32>(s_size, 16);
					item_ptr -= fetch_size;
					arg_size += fetch_size * 8;
				}
			}

			// Reset to elements array head
			index = 0;
		}

		const u32 size = items[index].ts & ts_mask;
		const u32 addr = items[index].ea;

		// Try to inline the transfer
		if (addr < RAW_SPU_BASE_ADDR && size && optimization_compatible == MFC_GET_CMD)
		{
			const u8* src = vm::_ptr<u8>(addr);
			u8* dst = this->ls + arg_lsa + (addr & 0xf);

			switch (u32 _size = size)
			{
			case 1:
			{
				*reinterpret_cast<u8*>(dst) = *reinterpret_cast<const u8*>(src);
				break;
			}
			case 2:
			{
				*reinterpret_cast<u16*>(dst) = *reinterpret_cast<const u16*>(src);
				break;
			}
			case 4:
			{
				*reinterpret_cast<u32*>(dst) = *reinterpret_cast<const u32*>(src);
				break;
			}
			case 8:
			{
				*reinterpret_cast<u64*>(dst) = *reinterpret_cast<const u64*>(src);
				break;
			}
			default:
			{
				if (_size > s_rep_movsb_threshold)
				{
					__movsb(dst, src, _size);
				}
				else
				{
					// Avoid unaligned stores in mov_rdata_avx
					if (reinterpret_cast<u64>(dst) & 0x10)
					{
						*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

						dst += 16;
						src += 16;
						_size -= 16;
					}

					while (_size >= 128)
					{
						mov_rdata(*reinterpret_cast<spu_rdata_t*>(dst), *reinterpret_cast<const spu_rdata_t*>(src));

						dst += 128;
						src += 128;
						_size -= 128;
					}

					while (_size)
					{
						*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

						dst += 16;
						src += 16;
						_size -= 16;
					}
				}

				break;
			}
			}

			arg_lsa += utils::align<u32>(size, 16);
		}
		// Avoid inlining huge transfers because it intentionally drops range lock unlock
		else if (optimization_compatible == MFC_PUT_CMD && ((addr >> 28 == rsx::constants::local_mem_base >> 28) || (addr < RAW_SPU_BASE_ADDR && size - 1 <= 0x400 - 1 && (addr % 0x10000 + (size - 1)) < 0x10000)))
		{
			if (addr >> 28 != rsx::constants::local_mem_base >> 28)
			{
				rsx_lock.update_if_enabled(addr, size, range_lock);

				vm::range_lock(range_lock, addr & -128, utils::align<u32>(addr + size, 128) - (addr & -128));
			}
			else
			{
				range_lock->release(0);
				rsx_lock.unlock();
			}

			// A list transfer's optimised put writes guest memory here and returns, without
			// ever reaching do_dma_transfer, so hooking transfers misses it entirely. This is
			// how a SPURS job writes its results back, which made the word it sets look as
			// though nothing in the machine ever wrote it.
			ppu_watch_dma(addr, size, id);

			u8* dst = vm::_ptr<u8>(addr);
			const u8* src = this->ls + arg_lsa + (addr & 0xf);

			switch (u32 _size = size)
			{
			case 1:
			{
				*reinterpret_cast<u8*>(dst) = *reinterpret_cast<const u8*>(src);
				break;
			}
			case 2:
			{
				*reinterpret_cast<u16*>(dst) = *reinterpret_cast<const u16*>(src);
				break;
			}
			case 4:
			{
				*reinterpret_cast<u32*>(dst) = *reinterpret_cast<const u32*>(src);
				break;
			}
			case 8:
			{
				*reinterpret_cast<u64*>(dst) = *reinterpret_cast<const u64*>(src);
				break;
			}
			default:
			{
				if (_size > s_rep_movsb_threshold)
				{
					__movsb(dst, src, _size);
				}
				else
				{
					// Avoid unaligned stores in mov_rdata_avx
					if (reinterpret_cast<u64>(dst) & 0x10)
					{
						*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

						dst += 16;
						src += 16;
						_size -= 16;
					}

					while (_size >= 128)
					{
						mov_rdata(*reinterpret_cast<spu_rdata_t*>(dst), *reinterpret_cast<const spu_rdata_t*>(src));

						dst += 128;
						src += 128;
						_size -= 128;
					}

					while (_size)
					{
						*reinterpret_cast<v128*>(dst) = *reinterpret_cast<const v128*>(src);

						dst += 16;
						src += 16;
						_size -= 16;
					}
				}

				break;
			}
			}

			arg_lsa += utils::align<u32>(size, 16);
		}
		else if (size)
		{
			range_lock->release(0);
			rsx_lock.unlock();

			spu_log.trace("LIST: item=0x%016x, lsa=0x%05x", std::bit_cast<be_t<u64>>(items[index]), arg_lsa | (addr & 0xf));

			transfer.eal  = addr;
			transfer.lsa  = arg_lsa | (addr & 0xf);
			transfer.size = size;

			arg_lsa += utils::align<u32>(size, 16);
			do_dma_transfer(this, transfer, ls);
		}

		arg_size -= 8;

		if (!arg_size)
		{
			// No more elements
			break;
		}

		item_ptr++;

		if (items[index].sb & 0x80) [[unlikely]]
		{
			range_lock->release(0);

			ch_stall_mask |= std::rotl<u32>(1, args.tag);

			if (!ch_stall_stat.get_count())
			{
				set_events(SPU_EVENT_SN);
			}

			ch_stall_stat.set_value(std::rotl<u32>(1, args.tag) | ch_stall_stat.get_value());

			args.tag |= 0x80; // Set stalled status
			args.eal = ::narrow<u32>(reinterpret_cast<const u8*>(item_ptr) - this->ls);
			args.lsa = arg_lsa;
			args.size = arg_size;
			return false;
		}

		index++;
	}

	range_lock->release(0);
	return true;
}

// SPU -> PPU event delivery outcomes, reported by the RSX profiler.
//
// Both SPU-side senders below are silent about failure in opposite directions: they retry
// forever on EAGAIN without logging, and on a full queue (EBUSY) they log at a level the SPU
// channel does not necessarily pass and then DROP the event. A SPURS kernel stuck cycling
// through these syscalls therefore looks identical, in a log, to one doing useful work.
atomic_t<u64> g_spu_event_throw_ok{0};
atomic_t<u64> g_spu_event_throw_drop{0};
atomic_t<u64> g_spu_event_throw_again{0};
atomic_t<u64> g_spu_event_setbit_ok{0};
atomic_t<u64> g_spu_event_setbit_again{0};

namespace
{
	// Which lines reach the barrier. At tens of thousands per frame this is a livelock, not
	// contention noise, and naming the line names the object that is livelocking. Deliberately
	// racy: a histogram does not need to be exact, and this runs about a million times a second,
	// so anything with a lock or a clock read here costs more than what it measures.
	struct putllc_site_t
	{
		atomic_t<u32> addr;
		atomic_t<u32> count;
		// The SPU PC of the store that reached the barrier. Without it the site histogram says
		// WHERE the barriers land but not WHICH loop issues them, and the PUTLLC16 whitelist is
		// keyed by loop, not by address -- so the histogram alone cannot aim a fix. Last writer
		// wins; these sites are dominated by a single loop each, so a sample is enough.
		atomic_t<u32> pc;
	};

	std::array<putllc_site_t, 64> g_putllc_sites{};
}

void record_putllc_barrier_site(u32 addr, u32 pc)
{
	const u32 line = addr & -128;

	for (u32 probe = 0; probe < 8; probe++)
	{
		auto& slot = g_putllc_sites[((line >> 7) + probe) % g_putllc_sites.size()];
		const u32 have = slot.addr.load();

		if (have == line)
		{
			slot.count++;
			slot.pc.release(pc);
			return;
		}

		if (!have && slot.addr.compare_and_swap_test(0, line))
		{
			slot.count++;
			slot.pc.release(pc);
			return;
		}
	}
}

std::string spu_putllc_barrier_sites()
{
	std::vector<std::pair<u32, u32>> v;
	std::unordered_map<u32, u32> pcs;

	for (auto& slot : g_putllc_sites)
	{
		if (const u32 c = slot.count.load())
		{
			v.emplace_back(c, slot.addr.load());
			pcs[slot.addr.load()] = slot.pc.load();
		}
	}

	std::sort(v.begin(), v.end(), [](auto& a, auto& b) { return a.first > b.first; });

	std::string out;

	for (usz i = 0; i < v.size() && i < 8; i++)
	{
		fmt::append(out, " 0x%08x:%u@pc%05x", v[i].second, v[i].first, pcs[v[i].second]);
	}

	return out;
}

bool spu_thread::do_putllc(const spu_mfc_cmd& args)
{
	const ppu_watch_putll_report watch_report_{*this, args.eal, "PUTLLC"};

	perf_meter<"PUTLLC-"_u64> perf0(nullptr);
	perf_meter<"PUTLLC+"_u64> perf1 = perf0;

	putllc_calls++;

	// Store conditionally
	const u32 addr = args.eal & -128;

	if ([&]()
	{
		perf_meter<"PUTLLC."_u64> perf2 = perf0;

		if (raddr != addr)
		{
			return false;
		}

		const auto& to_write = _ref<spu_rdata_t>(args.lsa & 0x3ff80);
		auto& res = vm::reservation_acquire(addr);

		// TODO: Limit scope!!
		rsx::reservation_lock rsx_lock(addr, 128);

		if (rtime != res)
		{
			if (!g_cfg.core.spu_accurate_reservations && cmp_rdata(to_write, rdata))
			{
				raddr = 0;
				return true;
			}

			return false;
		}

		if (cmp_rdata(to_write, rdata))
		{
			if (!g_cfg.core.spu_accurate_reservations)
			{
				raddr = 0;
				return true;
			}

			// Writeback of unchanged data. Only check memory change
			// For the comparison, load twice for atomicity
			if (cmp_rdata(rdata, vm::_ref<spu_rdata_t>(addr)))
			{
				// Keep the first comparison's loads ahead of the timestamp check below
				atomic_fence_acquire();

				if (g_spu_noop_putllc_keeps_reservation.observe())
				{
					// Nothing is stored, so an unchanged timestamp after the second comparison is enough
					if (res == rtime && cmp_rdata(rdata, vm::_ref<spu_rdata_t>(addr)) && rdata_fence() && res == rtime)
					{
						raddr = 0; // Disable notification
						return true;
					}

					return false;
				}

				if (res == rtime && cmp_rdata(rdata, vm::_ref<spu_rdata_t>(addr)) && res.compare_and_swap_test(rtime, rtime + 128))
				{
					raddr = 0; // Disable notification
					return true;
				}
			}

			return false;
		}


		static const auto cast_as = [](void* ptr, usz pos){ return reinterpret_cast<u128*>(ptr) + pos; };
		static const auto cast_as_const = [](const void* ptr, usz pos){ return reinterpret_cast<const u128*>(ptr) + pos; };

		const usz diff16_pos = scan16_rdata(to_write, rdata);

		auto [_oldd, _ok] = res.fetch_op([&](u64& r)
		{
			if ((r & -128) != rtime || (r & 127))
			{
				return false;
			}

			r += vm::rsrv_unique_lock;
			return true;
		});

		if (!_ok)
		{
			// Already locked or updated: give up
			return false;
		}

		// EXPERIMENT (ARMSX3_NO_SPURS_SHORTCUT=1): take the normal path for the SPURS block.
		//
		// Here res advances by 64 rather than 128, half a step, so a waiter
		// comparing rtime against (res & -128) cannot see a single one of these writes: exactly
		// what Black Flag's hang looks like, with every SPU asleep reading "still current" on a
		// line that was being written.
		static const bool s_no_spurs_shortcut = []()
		{
			const char* env = std::getenv("ARMSX3_NO_SPURS_SHORTCUT");
			return env && *env && *env != '0';
		}();

		if (!g_cfg.core.spu_accurate_reservations && !s_no_spurs_shortcut)
		{
			if (addr - spurs_addr <= 0x80)
			{
				// The reservation is locked, which keeps atomics out but not plain PPU stores, and libsre
				// makes those on these two lines: cellSpursAddWorkload marks a new workload runnable with a
				// single stb. Copying all 128 bytes here put the old state back over it, the workload never
				// ran, and whoever waited for it waited forever (Skyrim, black screen while loading).
				// So: the line must still hold what GETLLAR read, and only the changed chunks are written,
				// each with a compare-and-swap.
				auto& line = *vm::get_super_ptr<spu_rdata_t>(addr);

				const auto swap_chunk = [&](usz pos, const spu_rdata_t& from, const spu_rdata_t& to)
				{
					u128 expected = *cast_as_const(from, pos);
					return atomic_storage<u128>::compare_exchange(*cast_as(line, pos), expected, *cast_as_const(to, pos));
				};

				bool ok = cmp_rdata(rdata, line);
				u32 written = 0;

				for (usz i = 0; ok && i < 8; i++)
				{
					if (*cast_as_const(to_write, i) != *cast_as_const(rdata, i))
					{
						ok = swap_chunk(i, rdata, to_write);
						written |= ok ? 1u << i : 0u;
					}
				}

				if (!ok)
				{
					// A store got in between: take back what was written, the SPU reads the line again
					for (usz i = 0; i < 8; i++)
					{
						if (written & (1u << i))
						{
							swap_chunk(i, to_write, rdata);
						}
					}
				}

				res += ok ? 64 : 0 - 64;
				return ok;
			}
		}
		else
		{
			utils::trigger_write_page_fault(vm::base(addr));
		}

		auto& super_data = *vm::get_super_ptr<spu_rdata_t>(addr);

		// How many conditional stores actually reach the barrier below. Counted, not timed: this
		// is not the same question as how many PUTLLCs run -- vm::writer_lock is not a lock on this
		// address, it stamps cpu_flag::memory on every registered PPU thread and spins until each
		// reaches cpu_flag::wait. Its cost therefore scales with how many PPU threads exist and what
		// they are doing, not with contention on the line -- so a call count alone, even at a 0%
		// failure rate, cannot say whether a title is being starved by its own atomics.
		//
		// It was briefly timed with steady_clock here. Do not put that back: at ~2M conditional
		// stores a second, the two clock reads became the single hottest symbol in the SPU thread
		// (__kernel_clock_gettime, 7.9%, above vm::writer_lock itself at 7.3%), so the measurement
		// outweighed what it measured. Use simpleperf for the cost and this counter for the rate.
		putllc_barrier++;

		// Of those, the ones landing on this thread's own SPURS control block -- the exact case the
		// fast path above exists to keep OUT of here. If this tracks putllc_barrier, then the barrier
		// storm is the SPURS kernel's own atomics and the fast path is not engaging.
		if (addr - spurs_addr <= 0x80)
		{
			putllc_barrier_spurs++;
		}

		// Diagnostics only, and OFF by default.
		//
		// record_putllc_barrier_site does an atomic increment on a shared, falsely-shared global
		// slot for EVERY barrier-taking conditional store. Soulcalibur V issues those at over a
		// million a second, so leaving this on ships a measurable cost to every user for a
		// histogram nobody is reading -- and it inflates the very thing it was added to measure.
		//
		// ARMSX3_PUTLLC_SITES=1 in files/driver_env.txt turns it and the loop dump below back on.
		// Function-local: at namespace scope this reads the environment before driver_env.txt is
		// parsed and comes back unset.
		static const bool s_putllc_sites = []
		{
			const char* v = std::getenv("ARMSX3_PUTLLC_SITES");
			return v && v[0] == '1' && v[1] == '\0';
		}();

		if (s_putllc_sites) [[unlikely]]
		{
			record_putllc_barrier_site(addr, pc);
		}

		// One-shot disassembly of the loop actually issuing the barriers.
		//
		// The site histogram named a single PC responsible for ~99% of them, and no refused-loop
		// dump covered it -- the refused dump caps at 16 hashes and skips loops longer than 256
		// bytes, so "not in that list" does not mean "not a pattern". Without the code there is no
		// way to tell whether PUTLLC16 could ever apply here or whether the fix lies elsewhere.
		// Fires once per PC, at most four PCs, only after a site is clearly hot.
		if (s_putllc_sites && putllc_barrier > 1000000) [[unlikely]]
		{
			static atomic_t<u32> s_dumped_pcs[4]{};

			for (auto& slot : s_dumped_pcs)
			{
				const u32 have = slot.load();

				if (have == pc)
				{
					break;
				}

				if (!have && slot.compare_and_swap_test(0, pc))
				{
					SPUDisAsm dis_asm(cpu_disasm_mode::normal, reinterpret_cast<const u8*>(ls), 0);

					std::string body;
					const u32 lo = pc > 0x80 ? pc - 0x80 : 0u;

					for (u32 i = lo; i <= pc + 0x10 && i < 0x40000; i += 4)
					{
						dis_asm.disasm(i);
						std::string_view op = dis_asm.last_opcode;

						while (!op.empty() && (op.back() == '\n' || op.back() == ' ' || op.back() == '\t'))
						{
							op.remove_suffix(1);
						}

						fmt::append(body, "\n    0x%05x  %s%s", i, op, i == pc ? "   <<<< PUTLLC" : "");
					}

					spu_log.error("PUTLLC barrier hot loop at pc 0x%05x (addr 0x%08x):%s", pc, addr, body);
					break;
				}
			}
		}

		const bool success = [&]()
		{
			// With Accurate SPU Reservations off, a store that changes only one 16-byte chunk of the
			// line commits with a 16-byte compare-and-swap under a range lock, not the full lock
			// below. The full lock stops every running PPU thread until it parks, for every store;
			// the SPURS kernel stores to its control block constantly, often to change a single
			// counter, and in Web of Shadows those stores are most of the logged stalls. The range
			// lock still carries the page-protection protocol, and the store goes through the
			// always-writable super pointer. Contributed by Yahfz (RPCS3 PR #19568).
			if (!g_cfg.core.spu_accurate_reservations && diff16_pos != umax)
			{
				vm::range_lock<128>(range_lock, addr, 128);
				const bool ok = cmp_rdata(rdata, super_data) && atomic_storage<u128>::compare_exchange(*cast_as(super_data, diff16_pos), *cast_as(rdata, diff16_pos), *cast_as_const(to_write, diff16_pos));
				range_lock->release(0);
				return ok;
			}

			// A store that changes one 16-byte chunk commits with a 16-byte compare-and-swap under the
			// range lock, then rereads the line. Any other chunk changed since the comparison means a
			// plain store raced it, so the swap is undone and the store fails as the full lock would.
			// Apple platforms always; on Android Sonic Unleashed too (its SPURS kernels took
			// the full lock ~26,000 times a frame at the hub, each one stopping every PPU thread).
#ifdef __APPLE__
			constexpr bool chunk_cas_platform = true;
#else
			constexpr bool chunk_cas_platform = false;
#endif
			if (diff16_pos != umax && (chunk_cas_platform || g_spu_light_putlluc.observe()))
			{
				vm::range_lock<128>(range_lock, addr, 128);

				u128 expected = *cast_as_const(rdata, diff16_pos);

				if (!cmp_rdata(rdata, super_data) || !atomic_storage<u128>::compare_exchange(*cast_as(super_data, diff16_pos), expected, *cast_as_const(to_write, diff16_pos)))
				{
					range_lock->release(0);
					return false;
				}

				if (cmp_rdata(to_write, super_data))
				{
					range_lock->release(0);
					return true;
				}

				u128 committed = *cast_as_const(to_write, diff16_pos);
				const bool undone = atomic_storage<u128>::compare_exchange(*cast_as(super_data, diff16_pos), committed, *cast_as_const(rdata, diff16_pos));
				range_lock->release(0);

				// Not undone means a later store already replaced the chunk, so the commit stood
				return !undone;
			}

			// Sonic Unleashed: a store that changes several chunks commits under the range lock
			// with this line's reservation already held (res is locked above), so other SPU and PPU atomics on
			// the line wait for it, as on the reservations-off SPURS path. Only plain PPU accesses to the line
			// are not stopped; at the hub the full lock below ran ~40,000 times a frame, each one stopping
			// every PPU thread.
			if (g_spu_light_putlluc.observe())
			{
				vm::range_lock<128>(range_lock, addr, 128);
				const bool ok = cmp_rdata(rdata, super_data);

				if (ok)
				{
					mov_rdata(super_data, to_write);
				}

				range_lock->release(0);
				return ok;
			}

			// Full lock (heavyweight)
			// TODO: vm::check_addr
			vm::writer_lock lock(addr, range_lock);

			if (cmp_rdata(rdata, super_data))
			{
				if (diff16_pos != umax)
				{
					// Do it with CMPXCHG16B if possible, this allows to improve accuracy whenever "RSX Accurate Reservations" is off 
					if (atomic_storage<u128>::compare_exchange(*cast_as(super_data, diff16_pos), *cast_as(rdata, diff16_pos), *cast_as_const(to_write, diff16_pos)))
					{
						return true;
					}
				}
				else
				{
#ifdef __APPLE__
					mov_rdata_ordered(super_data, to_write);
#else
					mov_rdata(super_data, to_write);
#endif
					return true;
				}
			}

			return false;
		}();

		res += success ? 64 : 0 - 64;
		return success;
	}())
	{
		if (raddr)
		{
			// Always notify.
			//
			// Upstream (bc22df8ba, "SPU: Optimize cellSpurs reservations") skips waking waiters
			// after a SUCCESSFUL conditional store when the SPU is at pc 0x11e4 with the SPURS
			// control block reserved, unless byte 0x73 of that block shows this thread going
			// running->idle. It is a throughput optimisation: the SPURS kernel stores to that
			// block constantly and waking every waiter each time is a thundering herd.
			//
			// Both constants are guesses about one specific SPURS kernel build. 0x11e4 is a
			// guest code address and 0x73 an offset inside the guest's own control block, and
			// SPURS ships in many versions across titles. On a kernel whose layout differs, the
			// running->idle test reads the wrong byte, answers 'no' forever, and the store then
			// succeeds while every waiter stays asleep -- with nothing anywhere reporting it.
			//
			// Tales of Xillia (BLUS31006) hangs with all five graphics SPUs reserving this block
			// and each of them suppressing ~100,000 notifications, and its SPURS kernel then
			// executes its own HALT because two workload masks that must be disjoint both claim
			// the same workload. Whether the missed wakeups cause that inconsistency or merely
			// accompany it is not established -- but notifying is the correct behaviour and
			// suppressing is the optimisation, so the optimisation goes and correctness stays.
			//
			// The counter is kept, now measuring how often the heuristic WOULD have suppressed,
			// so the cost of this is visible in a log rather than guessed at.
			if (raddr == spurs_addr && pc == 0x11e4)
			{
				const u32 thread_bit_mask = (1u << index);
				constexpr usz SPU_IDLE = 0x73;

				if ((static_cast<u8>(rdata[SPU_IDLE]) & thread_bit_mask) != 0 || (_ref<u8>(0x100 + SPU_IDLE) & thread_bit_mask) == 0)
				{
					putllc_suppressed++;
				}
			}

			putllc_notify++;
			vm::reservation_notifier_notify(addr, rtime);

			raddr = 0;
		}


		perf0.reset();
		return true;
	}
	else
	{
		putllc_fails++;

		if (raddr)
		{
			// Last check for event before we clear the reservation
			if (~ch_events.load().events & SPU_EVENT_LR)
			{
				if (raddr == addr)
				{
					set_events(SPU_EVENT_LR);
				}
				else
				{
					get_events(SPU_EVENT_LR);
				}
			}
		}

		if (!vm::check_addr(addr, vm::page_writable))
		{
			utils::trigger_write_page_fault(vm::base(addr));
		}

		raddr = 0;
		perf1.reset();
		return false;
	}
}

void do_cell_atomic_128_store(u32 addr, const void* to_write, bool lock_rsx)
{
	perf_meter<"STORE128"_u64> perf0;

	const auto cpu = get_current_cpu_thread();
	rsx::reservation_lock rsx_lock(addr, 128, lock_rsx && g_cfg.core.rsx_accurate_res_access);

	u64 shared_mem = vm::g_shmem[addr >> 16];

	if (!shared_mem)
	{
		shared_mem = addr;
	}

	{
		auto& sdata = *vm::get_super_ptr<spu_rdata_t>(addr);
#ifdef __APPLE__
		auto& res = *utils::bless<atomic_t<u128>>(vm::g_reservations + vm::reservation_slot_offset(addr));
#else
		auto& res = *utils::bless<atomic_t<u128>>(vm::g_reservations + (addr & 0xff80) / 2);
#endif

		if (std::memcmp(static_cast<const u8*>(to_write), &sdata, 16) == 0 && std::memcmp(static_cast<const u8*>(to_write) + 64, &sdata[64], 16) == 0)
		{
			const auto& write_data = *static_cast<const spu_rdata_t*>(to_write);
			const u64 at_read_time = vm::reservation_acquire(addr);

			if (!(at_read_time & 127))
			{
				if (cmp_rdata(sdata, write_data))
				{
					// Keep the first comparison's loads ahead of the timestamp check below
					atomic_fence_acquire();

					if (at_read_time == vm::reservation_acquire(addr) && cmp_rdata(sdata, write_data))
					{
						// Write of the same data (verified atomically)
						vm::try_reservation_update(addr);
						return;
					}
				}
			}
		}

		for (u64 j = 0;; j++)
		{
			auto [_oldd, _ok] = res.fetch_op([&](u128& r)
			{
				if (r & 127)
				{
					return false;
				}

				r &= static_cast<u64>(r);
				r |= u128{shared_mem} << 64;
				r |= u128{vm::rsrv_unique_lock | vm::rsrv_putunc_flag};
				return true;
			});

			if (_ok)
			{
				break;
			}

			if (static_cast<u64>(_oldd) & vm::rsrv_putunc_flag && static_cast<u64>(_oldd >> 64) == shared_mem)
			{
				// Abandon store
				for (u64 k = 0;; k++)
				{
					if (res ^ _oldd)
					{
						break;
					}

					if (auto cpu = get_current_cpu_thread(); cpu && cpu->state)
					{
						cpu->check_state();
					}
					else if (k < 15)
					{
						busy_wait(500);
					}
					else
					{
						std::this_thread::yield();
					}
				}

				return static_cast<void>(cpu->test_stopped());
			}

			if (auto cpu = get_current_cpu_thread(); cpu && cpu->state)
			{
				cpu->check_state();
			}
			else if (j < 15)
			{
				busy_wait(500);
			}
			else
			{
				std::this_thread::yield();
			}
		}

		u64 result = 1;

		if (!g_cfg.core.spu_accurate_reservations || g_spu_light_putlluc.observe())
		{
#ifdef __APPLE__
			mov_rdata_ordered(sdata, *static_cast<const spu_rdata_t*>(to_write));
#else
			mov_rdata(sdata, *static_cast<const spu_rdata_t*>(to_write));
#endif
			vm::reservation_acquire(addr) += 32;
		}
		else if (cpu->state & cpu_flag::pause)
		{
			result = 0;
		}
		else
		{
			// Provoke page fault
			utils::trigger_write_page_fault(vm::base(addr));

			// Hard lock
			auto spu = cpu ? cpu->try_get<spu_thread>() : nullptr;

			if (!spu && cpu)
			{
				// For vm::writer_lock
				cpu->state += cpu_flag::wait;
			}

			vm::writer_lock lock(addr, spu ? spu->range_lock : nullptr);
#ifdef __APPLE__
			mov_rdata_ordered(sdata, *static_cast<const spu_rdata_t*>(to_write));
#else
			mov_rdata(sdata, *static_cast<const spu_rdata_t*>(to_write));
#endif
			vm::reservation_acquire(addr) += 32;
		}

		if (result == 0)
		{
			cpu_thread::suspend_all<+2>(cpu, {}, [&]
			{
#ifdef __APPLE__
				mov_rdata_ordered(sdata, *static_cast<const spu_rdata_t*>(to_write));
#else
				mov_rdata(sdata, *static_cast<const spu_rdata_t*>(to_write));
#endif
			});

			vm::reservation_acquire(addr) += 32;
			result = utils::get_tsc() - perf0.get();
		}

		if (result > 20000 && g_cfg.core.perf_report) [[unlikely]]
		{
			perf_log.warning("STORE128: took too long: %.3fus (%u c) (addr=0x%x)", result / (utils::get_tsc_freq() / 1000'000.), result, addr);
		}

		static_cast<void>(cpu->test_stopped());
	}
}

void spu_thread::do_putlluc(const spu_mfc_cmd& args)
{
	const ppu_watch_putll_report watch_report_{*this, args.eal, "PUTLLUC"};

// Android and Apple: no counter read per PUTLLUC; the reading is only used by the perf report.
#if defined(__APPLE__) || defined(__ANDROID__)
	perf_meter<"PUTLLUC"_u64> perf0(nullptr);
#else
	perf_meter<"PUTLLUC"_u64> perf0;
#endif

	const u32 addr = args.eal & -128;

	if (raddr && addr == raddr && g_cfg.core.spu_accurate_reservations)
	{
		// Try to process PUTLLUC using PUTLLC when a reservation is active:
		// If it fails the reservation is cleared, LR event is set and we fallback to the main implementation
		// All of this is done atomically in PUTLLC
		if (!(ch_events.load().events & SPU_EVENT_LR) && do_putllc(args))
		{
			// Success, return as our job was done here
			return;
		}

		// Failure, fallback to the main implementation
		raddr = 0;
	}

	do_cell_atomic_128_store(addr, _ptr<spu_rdata_t>(args.lsa & 0x3ff80));

	// Cover all waiters (TODO: Get reservation time atomically)
	const u64 rtime = vm::reservation_acquire(addr);
	vm::reservation_notifier_notify(addr, rtime - 128);
	vm::reservation_notifier_notify(addr, rtime - 256);
}

bool spu_thread::do_mfc(bool can_escape, bool must_finish)
{
	u32 removed = 0;
	u32 barrier = 0;
	u32 fence = 0;
	u16 exec_mask = 0;
	bool pending = false;

	auto process_command = [&](spu_mfc_cmd& args)
	{
		// Select tag bit in the tag mask or the stall mask
		const u32 mask = std::rotl<u32>(1, args.tag);

		if ((args.cmd & ~0xc) == MFC_BARRIER_CMD)
		{
			if (&args - mfc_queue <= removed)
			{
				// Remove barrier-class command if it's the first in the queue
				atomic_fence_seq_cst();
				removed++;
				return true;
			}

			// Block all tags
			barrier |= -1;
			fence |= mask;
			return false;
		}

		if (barrier & mask)
		{
			fence |= mask;
			return false;
		}

		if (args.cmd & (MFC_BARRIER_MASK | MFC_FENCE_MASK) && fence & mask)
		{
			if (args.cmd & MFC_BARRIER_MASK)
			{
				barrier |= mask;
			}

			return false;
		}

		// If command is not enabled in execution mask, execute it later
		if (!(exec_mask & (1u << (&args - mfc_queue))))
		{
			if (args.cmd & MFC_BARRIER_MASK)
			{
				barrier |= mask;
			}

			// Fence is set for any command
			fence |= mask;
			pending = true;
			return false;
		}

		if (args.cmd & MFC_LIST_MASK)
		{
			if (!(args.tag & 0x80))
			{
				if (do_list_transfer(args))
				{
					removed++;
					return true;
				}
			}

			if (args.cmd & MFC_BARRIER_MASK)
			{
				barrier |= mask;
			}

			fence |= mask;
			return false;
		}

		if (args.cmd == MFC_PUTQLLUC_CMD)
		{
			if (fence & mask)
			{
				return false;
			}

			do_putlluc(args);
		}
		else if (args.size)
		{
			do_dma_transfer(this, args, ls);
		}

		removed++;
		return true;
	};

	auto get_exec_mask = [&size = mfc_size]
	{
		// Get commands' execution mask
		// Mask bits are always set when mfc_transfers_shuffling is 0
		return static_cast<u16>((0 - (1u << std::min<u32>(g_cfg.core.mfc_transfers_shuffling, size))) | utils::get_tsc());
	};

	// Process enqueued commands
	while (true)
	{
		removed = 0;
		barrier = 0;
		fence = 0;

		// Shuffle commands execution (if enabled), explicit barriers are obeyed
		pending = false;
		exec_mask = get_exec_mask();

		static_cast<void>(std::remove_if(mfc_queue + 0, mfc_queue + mfc_size, process_command));

		mfc_size -= removed;
		mfc_barrier = barrier;
		mfc_fence = fence;

		if (removed && ch_tag_upd)
		{
			const u32 completed = get_mfc_completed();

			if (completed && ch_tag_upd == MFC_TAG_UPDATE_ANY)
			{
				ch_tag_stat.set_value(completed);
				ch_tag_upd = MFC_TAG_UPDATE_IMMEDIATE;
			}
			else if (completed == ch_tag_mask && ch_tag_upd == MFC_TAG_UPDATE_ALL)
			{
				ch_tag_stat.set_value(completed);
				ch_tag_upd = MFC_TAG_UPDATE_IMMEDIATE;
			}
		}

		if (can_escape && check_mfc_interrupts(pc + 4))
		{
			spu_runtime::g_escape(this);
		}

		if (!pending)
		{
			break;
		}

		if (!must_finish && g_cfg.core.mfc_shuffling_in_steps)
		{
			// Exit early, not all pending commands have to be executed at a single iteration
			// Update last timestamp so the next MFC timeout check will use the current time
			mfc_queued_ops_timeout = g_cfg.core.mfc_shuffling_instructions;
			return true;
		}
	}

	return false;
}

bool spu_thread::check_mfc_interrupts(u32 next_pc)
{
	if (ch_events.load().count && std::exchange(interrupts_enabled, false))
	{
		srr0 = next_pc;

		// Test for BR/BRA instructions (they are equivalent at zero pc)
		const u32 br = _ref<u32>(0);
		pc = (br & 0xfd80007f) == 0x30000000 ? (br >> 5) & 0x3fffc : 0;
		return true;
	}

	return false;
}

bool spu_thread::is_exec_code(u32 addr, std::span<const u8> ls_ptr, u32 base_addr, bool avoid_dead_code, bool is_range_limited)
{
	bool had_conditional = false;

	for (u32 i = 0; i < 40; i++)
	{
		if (addr & ~0x3FFFC)
		{
			return is_range_limited;
		}

		if (addr < base_addr || addr >= base_addr + ls_ptr.size())
		{
			return is_range_limited;
		}

		const u32 addr0 = spu_branch_target(addr);
		const spu_opcode_t op{read_from_ptr<be_t<u32>>(ls_ptr, addr0 - base_addr)};
		const auto type = g_spu_itype.decode(op.opcode);

		if (type == spu_itype::UNK || !op.opcode)
		{
			return false;
		}

		if (type == spu_itype::STOP)
		{
			if (op.rb)
			{
				return false;
			}

			if (avoid_dead_code)
			{
				switch (op.opcode)
				{
				case SYS_SPU_THREAD_STOP_YIELD:
				case SYS_SPU_THREAD_STOP_GROUP_EXIT:
				case SYS_SPU_THREAD_STOP_THREAD_EXIT:
				case SYS_SPU_THREAD_STOP_RECEIVE_EVENT:
				case SYS_SPU_THREAD_STOP_TRY_RECEIVE_EVENT:
				case SYS_SPU_THREAD_STOP_SWITCH_SYSTEM_MODULE:
				{
					break;
				}
				default:
				{
					return false;
				}
				}
			}
		}

		if (type == spu_itype::STOPD && !had_conditional)
		{
			return !avoid_dead_code;
		}

		if (i != 0 && type == spu_itype::STOPD)
		{
			return true;
		}
		if (type & spu_itype::branch)
		{
			if (type == spu_itype::BR && op.rt && op.rt != 127u)
			{
				return false;
			}

			auto results = op_branch_targets(addr, op);

			if (results[0] == umax)
			{
				switch (type)
				{
				case spu_itype::BIZ:
				case spu_itype::BINZ:
				case spu_itype::BIHZ:
				case spu_itype::BIHNZ:
				{
					results[0] = addr + 4;
					break;
				}
				default:
				{
					break;
				}
				}

				if (results[0] == umax)
				{
					break;
				}
			}
			else
			{
				switch (type)
				{
				case spu_itype::BR:
				case spu_itype::BRNZ:
				case spu_itype::BRZ:
				case spu_itype::BRHNZ:
				case spu_itype::BRHZ:
				case spu_itype::BRSL:
				{
					const s32 rel = bf_t<s32, 0, 18>::extract(static_cast<s32>(u32{op.i16} << 2));

					if (rel == 0 && !had_conditional && avoid_dead_code)
					{
						// Infinite loop 100%, detect that as invalid code
						return false;
					}

					// Detect "invalid" relative branches
					// Branch offsets that, although are the only way to get X code address using relative address
					// Rely on overflow/underflow of SPU memory bounds
					// Thus they would behave differently if SPU LS memory size was to increase (evolving the CELL architecture was the original plan)
					// Making them highly unlikely to be valid code

					if (rel < 0)
					{
						if (addr < 0u - rel)
						{
							return is_range_limited;
						}
					}
					else if (SPU_LS_SIZE - addr <= rel + 0u)
					{
						return is_range_limited;
					}

					if (type == spu_itype::BRSL && op.rt == 0)
					{
						// Insert a virtual return-to-next, because it is usually a call
						results[1] = addr + 4;
						std::swap(results[1], results[0]);
					}

					break;
				}
				default:
				{
					break;
				}
				}
			}

			for (usz res_i = 1; res_i < results.size(); res_i++)
			{
				const u32 route_pc = results[res_i];

				if (route_pc >= SPU_LS_SIZE)
				{
					continue;
				}

				if (route_pc < base_addr || route_pc >= base_addr + ls_ptr.size())
				{
					return is_range_limited;
				}

				// Test the validity of a single instruction of the optional target
				// This function can't be too slow and is unlikely to improve results by a great deal
				const u32 op0 = read_from_ptr<be_t<u32>>(ls_ptr, route_pc - base_addr);
				const spu_itype::type type0 = g_spu_itype.decode(op0);

				if (type0 == spu_itype::UNK || !op0)
				{
					return false;
				}

				had_conditional = true;
			}

			addr = spu_branch_target(results[0]);
			continue;
		}

		addr += 4;
	}

	return true;
}

u32 spu_thread::get_mfc_completed() const
{
	return ch_tag_mask & ~mfc_fence;
}

// How long an SPU busy-waits on an unchanged reservation line before it is made to sleep in the
// OS instead (the "Don't be stubborn" check in the GETLLAR path).
//
// Upstream's limit is 400'000 timer ticks, written for x86, whose TSC runs near 3 GHz: about
// 0.13 ms. perf_meter reads cntvct_el0 on ARM, and every device in our logs runs that counter far
// slower: 19.2 MHz on every Snapdragon, 13 MHz on every MediaTek. Read raw, 400'000 ticks is 21 ms on
// a Snapdragon and 31 ms on a Dimensity, so an SPU that chose to spin on an idle line kept a core
// busy that long before it slept, and with SPURS handing out work every frame (16-33 ms) an idle SPU
// on a phone could spin from one job to the next without ever sleeping. busy_wait() already
// converts its cycle counts for this counter (util/asm.hpp); this limit was missed. Converted here
// to the ~0.13 ms it means on x86.
//
// ARMSX3_GETLLAR_RAW_TICKS=1 in driver_env.txt keeps the raw 400'000, for an A/B. Read on first use,
// which is during a game, after driver_env.txt has been applied.
static u64 getllar_spin_limit_ticks()
{
	static const u64 s_ticks = []() -> u64
	{
		constexpr u64 x86_ticks = 400'000;
		constexpr u64 x86_tsc_hz = 3'000'000'000;

		const char* env = std::getenv("ARMSX3_GETLLAR_RAW_TICKS");

		if (env && *env && *env != '0')
		{
			spu_log.notice("GETLLAR: an SPU spins at most the raw %u ticks before sleeping (ARMSX3_GETLLAR_RAW_TICKS)", x86_ticks);
			return x86_ticks;
		}

#ifdef ARCH_ARM64
		const u64 freq = utils::get_tsc_freq();

		if (freq && freq < x86_tsc_hz)
		{
			const u64 ticks = std::max<u64>(x86_ticks * freq / x86_tsc_hz, 1);
			spu_log.notice("GETLLAR: an SPU spins at most %u ticks (%u us at %u Hz) before sleeping", ticks, ticks * 1'000'000 / freq, freq);
			return ticks;
		}
#endif

		return x86_ticks;
	}();

	return s_ticks;
}

// How close together two GETLLARs of one unchanged line must come for the spin detection in the
// GETLLAR path to call them a loop at all, rather than a poll between pieces of real work.
//
// Upstream's window is 5'000 timer ticks ("large time window is intentional"), the same x86 unit
// as getllar_spin_limit_ticks: about 1.7 us on a 3 GHz TSC, but 260 us read on cntvct_el0 at
// 19.2 MHz and 385 us at 13 MHz. That counted an SPU polling a line between hundreds of
// microseconds of real work as spinning. While the spin limit was also read raw (21 ms) such a loop
// was rarely made to sleep, so it hardly mattered; with the limit converted to 0.13 ms, it is
// sent to sleep in the middle of its work, which costs the game that SPU's throughput. Converted
// after testers on the 8 Elite saw some games run 5-10% slower with the converted limit while
// others gained (Web of Shadows halved its CPU).
//
// Converted the same way, with a 5 us floor: one pass of a genuine spin is slower on a phone than on
// a desktop, so the bare conversion would risk missing real spins, and work between polls runs to
// tens of microseconds at least. ARMSX3_GETLLAR_RAW_TICKS=1 keeps the raw window too.
static u64 getllar_loop_window_ticks()
{
	static const u64 s_ticks = []() -> u64
	{
		constexpr u64 x86_ticks = 5'000;
		constexpr u64 x86_tsc_hz = 3'000'000'000;
		constexpr u64 floor_us = 5;

		const char* env = std::getenv("ARMSX3_GETLLAR_RAW_TICKS");

		if (env && *env && *env != '0')
		{
			return x86_ticks;
		}

#ifdef ARCH_ARM64
		const u64 freq = utils::get_tsc_freq();

		if (freq && freq < x86_tsc_hz)
		{
			const u64 ticks = std::max<u64>({x86_ticks * freq / x86_tsc_hz, freq * floor_us / 1'000'000, 1});
			spu_log.notice("GETLLAR: GETLLARs of one line count as a spin when they come within %u ticks (%u us at %u Hz)", ticks, ticks * 1'000'000 / freq, freq);
			return ticks;
		}
#endif

		return x86_ticks;
	}();

	return s_ticks;
}

// Counts the spins the limit above ends, for a line in the log every ten seconds or more.
static atomic_t<u32> s_getllar_spins_ended{0};
static atomic_t<u64> s_getllar_spins_report_us{0};

static void note_getllar_spin_ended()
{
	s_getllar_spins_ended++;

	const u64 now = get_system_time();
	const u64 last = s_getllar_spins_report_us.load();

	if (!last)
	{
		s_getllar_spins_report_us.compare_and_swap(0, now);
		return;
	}

	if (now - last >= 10'000'000 && s_getllar_spins_report_us.compare_and_swap_test(last, now))
	{
		spu_log.notice("GETLLAR: %u spins on an unchanged line gave way to sleep in %.1f s", s_getllar_spins_ended.exchange(0), (now - last) / 1'000'000.);
	}
}

u32 evaluate_spin_optimization(std::span<u8> stats, u64 evaluate_time, const cfg::uint<0, 100>& wait_percent, bool inclined_for_responsiveness = false)
{
	ensure(stats.size() >= 2 && stats.size() <= 16);

	const u32 percent = wait_percent;

	// Predict whether or not to use operating system sleep based on history

	std::array<u8, 16> old_stats{};
	std::copy_n(stats.data(), stats.size(), old_stats.data());

	// Rotate history (prepare newest entry)
	stats[0] = 0;
	std::copy_n(old_stats.data(), stats.size() - 1, stats.data() + 1);

	u32 total_wait = 0;
	u32 zero_count = 0; // Try to ignore major inconsistencies
	u32 consecutive_zero = 0;
	u32 consecutive_zero_or_one = 0;
	u32 consecutive_zero_or_one_tally = 0;

	usz index = umax;

	for (u8 val : old_stats)
	{
		index++;

		if (index == stats.size())
		{
			break;
		}

		total_wait += val;

		if (val == 0)
		{
			if (consecutive_zero == index)
			{
				consecutive_zero++;
				consecutive_zero_or_one++;
				//consecutive_zero_or_one_tally += 0;
			}

			++zero_count;
		}

		if (val == 1)
		{
			if (consecutive_zero_or_one == index)
			{
				consecutive_zero_or_one++;
				consecutive_zero_or_one_tally++;
			}
		}
	}

	if (inclined_for_responsiveness)
	{
		total_wait /= 2;
	}

	// Add to chance if previous wait was long enough
	u32 add_count = 0;

	if (stats.size() == 4)
	{
		add_count = zero_count == 3 && total_wait >= 9 ? (total_wait - 8) * 40
			: zero_count == 2 && total_wait >= 8 ? (total_wait - 7) * 40 
			: zero_count == 1 && total_wait >= 7 ? (total_wait - 6) * 40
			: zero_count == 0 && total_wait >= 4 ? (total_wait - 3) * 40
			: 0;
	}
	else
	{
		add_count = zero_count >= 12 && total_wait >= 80 ? (total_wait - 80) * 30
			: zero_count >= 7 && total_wait >= 30 ? (total_wait - 30) * 10 
			: zero_count >= 4 && total_wait >= 20 ? (total_wait - 20) * 10
			: zero_count >= 0 && total_wait >= 10 ? (total_wait - 10) * 10
			: 0;
	}

	if (stats.size() == 16 && (consecutive_zero >= 2 || (consecutive_zero_or_one >= 3 && consecutive_zero_or_one_tally < consecutive_zero_or_one * 2 / 3)))
	{
		// Thread is back to action after some sleep
		add_count = 0;
	}

	if (stats.size() == 16 && inclined_for_responsiveness && std::count(old_stats.data(), old_stats.data() + 3, 0) >= 2)
	{
		add_count = 0;
	}

	// Evalute its value (shift-right to ensure its randomness with different CPUs)
	const u32 busy_waiting_switch = ((evaluate_time >> 8) % 100 + add_count < percent) ? 1 : 0;

	thread_local usz g_system_wait = 0, g_busy_wait = 0;

	if (busy_waiting_switch)
	{
		g_busy_wait++;
	}
	else
	{
		g_system_wait++;
	}

	if ((g_system_wait + g_busy_wait) && (g_system_wait + g_busy_wait) % 200 == 0)
	{
		spu_log.trace("SPU wait: count=%d. switch=%d, spin=%d, busy=%d, system=%d, {%d, %d, %d, %d}", total_wait, busy_waiting_switch, !"TODO: Spin", +g_busy_wait, +g_system_wait, old_stats[0], old_stats[1], old_stats[2], old_stats[3]);
	}

	if ((g_system_wait + g_busy_wait) % 5000 == 0)
	{
		g_system_wait = 0;
		g_busy_wait = 0;
	}

	return busy_waiting_switch;
}

bool spu_poll_park_enabled()
{
	static const bool on = []
	{
		const char* v = std::getenv("ARMSX3_SPU_POLL_PARK");
		return !(v && v[0] == '0');
	}();
	return on;
}

// (ARMSX3_SPU_POLL_PARK=0 turns it off) Automatic parking of a guest poll. A job manager waiting for work
// GETs the same few blocks of main memory over and over and finds them unchanged: on a PS3 that loop spins on an
// SPU nobody else needs, here it spins a host core (Skate 3: about 800,000 GETs a second per thread, half a small
// header and half a 1-4 KB block, 1.8 GB/s of copying that brings nothing new). When a cycle of up to 4 different
// GETs (address, LS target, size, up to 4 KB each) has brought nothing new, with no other MFC command between and
// less than 5 us between reads, for 100 us, the thread sleeps in short slices instead, re-reading every source of
// the cycle each slice. It wakes as soon as one differs, a mailbox, signal or event arrives, or the thread is asked
// to stop, and after 1 ms at most it lets the guest loop run once. Nothing here knows a game, a program or an address.
namespace
{
	struct spu_poll_park_state
	{
		u32 eal = 0, lsa = 0, size = 0;
		u64 streak_start = 0, last_ns = 0;
		bool told = false;

		struct key_t { u32 eal, lsa, size; };
		std::array<key_t, 4> keys{};
		u32 nkeys = 0;
	};

	thread_local spu_poll_park_state s_poll_park;

	// Called on every GET and PUT, so it reads the ARM generic timer directly instead of steady_clock
	// (a vDSO call, ~3% of the SPU threads' C++ time in The Last of Us)
	u64 poll_park_now_ns()
	{
#if defined(__aarch64__)
		static const u64 freq = []
		{
			u64 f;
			asm volatile("mrs %0, cntfrq_el0" : "=r"(f));
			return f ? f : 1;
		}();
		u64 ticks;
		asm volatile("mrs %0, cntvct_el0" : "=r"(ticks));
		return static_cast<u64>(static_cast<unsigned __int128>(ticks) * 1'000'000'000u / freq);
#else
		return static_cast<u64>(std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count());
#endif
	}
}

static void spu_poll_park_other_cmd()
{
	s_poll_park.streak_start = 0;
	s_poll_park.nkeys = 0;
}

static void spu_poll_park_get(spu_thread& spu, const spu_mfc_cmd& cmd)
{
	auto& st = s_poll_park;
	const u32 eal = cmd.eal, lsa = cmd.lsa & 0x3fff0, size = cmd.size;

	// reads of ordinary memory up to 4 KB
	if (!size || size > 4096 || eal >= 0xe0000000u || (lsa + size) > SPU_LS_SIZE || !vm::check_addr(eal, vm::page_readable, size))
	{
		st.streak_start = 0;
		st.nkeys = 0;
		return;
	}

	const u64 now = poll_park_now_ns();
	const bool unchanged = std::memcmp(vm::_ptr<const u8>(eal), spu._ptr<u8>(lsa), size) == 0;
	const bool same_cmd = st.eal == eal && st.lsa == lsa && st.size == size;

	st.eal = eal, st.lsa = lsa, st.size = size;

	// A cycle of up to 4 different GETs, every one bringing nothing new, each less than 5 us after the last
	if (!unchanged || !st.streak_start || now - st.last_ns > (g_spu_poll_park_title ? 50'000 : 5'000))
	{
		st.streak_start = unchanged ? now : 0;
		st.nkeys = 0;

		if (unchanged)
		{
			st.keys[st.nkeys++] = {eal, lsa, size};
		}

		st.last_ns = now;
		return;
	}

	bool known = false;

	for (u32 i = 0; i < st.nkeys; i++)
	{
		known = known || (st.keys[i].eal == eal && st.keys[i].lsa == lsa && st.keys[i].size == size);
	}

	if (!known)
	{
		if (st.nkeys == st.keys.size())
		{
			// more than 4 different reads: not a small poll loop
			st.streak_start = now;
			st.nkeys = 0;
		}

		st.keys[st.nkeys++] = {eal, lsa, size};
	}

	if (now - st.streak_start < 100'000)
	{
		st.last_ns = now;
		return;
	}

	auto all_same = [&]()
	{
		for (u32 i = 0; i < st.nkeys; i++)
		{
			const auto& k = st.keys[i];

			if (std::memcmp(vm::_ptr<const u8>(k.eal), spu._ptr<u8>(k.lsa), k.size) != 0)
			{
				return false;
			}
		}

		return true;
	};

	if (!st.told)
	{
		st.told = true;
		spu_log.notice("SPU poll park: thread '%s' parks a poll of %u reads (first 0x%x, %u bytes to LS 0x%x)", *spu.spu_tname.load(), st.nkeys, st.keys[0].eal, st.keys[0].size, st.keys[0].lsa);
	}

	const u64 t0 = now;
	spu.state += cpu_flag::wait;

	while (true)
	{
		std::this_thread::sleep_for(std::chrono::microseconds(20));

		if (!all_same() || spu.ch_in_mbox.get_count() || spu.ch_snr1.get_count() || spu.ch_snr2.get_count() ||
			(spu.ch_events.load().events & spu.ch_events.load().mask) || poll_park_now_ns() - t0 >= 1'000'000)
		{
			break;
		}

		if ((+spu.state) - cpu_flag::wait)
		{
			break;
		}
	}

	static_cast<void>(spu.test_stopped());
	const u64 t1 = poll_park_now_ns();
	st.last_ns = t1;

	// still nothing new: the next read of the cycle parks again at once
	if (!all_same())
	{
		st.streak_start = 0;
		st.nkeys = 0;
	}
}

// The SPU JIT copies most GETs and PUTs itself, without process_mfc_cmd: it reports each one here first
void spu_poll_park_inline_dma(spu_thread& spu, u32 cmd, u32 eal, u32 lsa, u32 size)
{
	if (!spu_poll_park_thread(spu))
	{
		return;
	}

	if (cmd & MFC_GET_CMD)
	{
		spu_mfc_cmd c{};
		c.cmd = static_cast<MFC>(cmd);
		c.eal = eal;
		c.lsa = lsa;
		c.size = size;
		spu_poll_park_get(spu, c);
	}
	else
	{
		spu_poll_park_other_cmd();
	}
}

// Idle SPUs in the Namco System 357/369 games (from cAmSX3 by Psy3d, https://github.com/Psy3d/cAmSX3).
//
// An idle SPURS job chain ends in a "jump to self": a command holding its own address with the opcode NEXT (3) in the
// low bits. The PPU adds work by overwriting it. Until then the job chain policy module goes round and round: lock the
// chain's line, read the command, unlock the line. On a PS3 that costs nothing. Here most of those stores take
// vm::writer_lock, which stops every PPU thread; Tekken 6 Bloodline Rebellion did it about 2 million times a second.
//
// So the module's GETLLAR waits here while nothing it looks at changes, at most 500 us. To the guest it is one slow
// GETLLAR: nothing is skipped or written, so at worst the loop runs once per 500 us.
using spu_idle_line = std::array<u64, 16>;

static u64 spu_idle_read(u32 ea)
{
	return reinterpret_cast<const atomic_t<be_t<u64>>*>(vm::base(ea))->observe();
}

static spu_idle_line spu_idle_read_line(u32 ea)
{
	spu_idle_line line;

	for (u32 i = 0; i < 16; i++)
	{
		line[i] = spu_idle_read(ea + i * 8);
	}

	return line;
}

// The first line of the SPURS object: ready counts, contention, signals. The module leaves its loop when the kernel
// would pick another workload, which depends on all of it but byte 0x73 (idle SPUs).
static spu_idle_line spu_idle_read_spurs(u32 ea)
{
	spu_idle_line line = spu_idle_read_line(ea);
	line[14] &= ~0xff'0000'0000ull;
	return line;
}

// The SPURS object the kernel context in local storage names, or 0
static u32 spu_idle_spurs(const spu_thread& spu, u32 addr)
{
	const u32 spurs = spu._ref<be_t<u32>>(0x1c4);

	if (!spurs || spurs % 128 || !vm::check_addr(spurs, vm::page_readable, 128) || !vm::check_addr(addr, vm::page_readable, 128))
	{
		return 0;
	}

	return spurs;
}

// Waits until changed() or the thread's state says so, or 500 us have passed
template <typename F>
static void spu_idle_wait(spu_thread& spu, F&& changed)
{
	const u64 freq = utils::get_tsc_freq();
	const u64 start = utils::get_tsc();
	const u64 spin_end = start + freq * 5 / 1'000'000;
	const u64 time_end = start + freq * 500 / 1'000'000;

	bool waiting = false;

	while (!changed() && !(+spu.state - cpu_flag::wait))
	{
		const u64 now = utils::get_tsc();

		if (now >= time_end)
		{
			break;
		}

		if (now < spin_end)
		{
			utils::pause();
			continue;
		}

		if (!waiting)
		{
			// From here on other threads need not wait for this one
			waiting = true;
			spu.state += cpu_flag::wait;

#ifdef __linux__
			// The default slack adds 50 us to every sleep
			static thread_local const int s_slack = ::prctl(PR_SET_TIMERSLACK, 1'000);
			static_cast<void>(s_slack);
#endif
		}

		std::this_thread::sleep_for(std::chrono::microseconds(30));
	}

	if (waiting)
	{
		static_cast<void>(spu.test_stopped());
	}

	// What changed must be read after whatever ended the wait
	atomic_fence_acquire();
}

static void spu_jobchain_park(spu_thread& spu, u32 addr)
{
	const u32 spurs = spu_idle_spurs(spu, addr);

	if (!spurs)
	{
		return;
	}

	// The chain must belong to that SPURS object
	const u64 chain_pc = spu_idle_read(addr);

	if (spu_idle_read(addr + 0x78) != spurs || !chain_pc || chain_pc > 0xffff'fff8 || chain_pc % 8 || spu_idle_read(addr + 0x30))
	{
		return;
	}

	// The module reads the line twice per pass. The second time it holds the line's lock (byte 0x29) itself: never wait there.
	if (spu_idle_read(addr + 0x28) & 0xff'0000'0000'0000)
	{
		return;
	}

	const u32 pc_ea = static_cast<u32>(chain_pc);
	const u64 jump_to_self = chain_pc | 3;

	if (!vm::check_addr(pc_ea, vm::page_readable, 8) || spu_idle_read(pc_ea) != jump_to_self)
	{
		return;
	}

	// What this SPU's last pass through the loop could already see. If the line has changed since, that pass may have
	// missed it: go round once more before waiting.
	static thread_local spu_idle_line s_seen{};
	static thread_local u32 s_seen_spurs = 0;

	if (const auto line = spu_idle_read_spurs(spurs); s_seen_spurs != spurs || line != s_seen)
	{
		s_seen_spurs = spurs;
		s_seen = line;
		return;
	}

	// 0x20-0x27 holds the halted flag; the lock byte at 0x29 is left out, the other SPUs flip it all the time
	constexpr u64 flags_mask = 0xff'ff00'0000;
	const u64 chain_flags = spu_idle_read(addr + 0x20) & flags_mask;

	spu_idle_wait(spu, [&]
	{
		if (spu_idle_read(pc_ea) != jump_to_self || spu_idle_read(addr) != chain_pc || spu_idle_read(addr + 0x30) || (spu_idle_read(addr + 0x20) & flags_mask) != chain_flags)
		{
			return true;
		}

		if (const auto line = spu_idle_read_spurs(spurs); line != s_seen)
		{
			s_seen = line;
			return true;
		}

		return false;
	});
}

// The same for SPURS job queues (libspurs_jq), which Sailor Zombie keeps nearly always empty: lock the queue's first line
// (byte 0x66, bit 0x80), look, unlock, start again. It waits only when this SPU has gone round the loop several times in a
// row, quickly, with the queue's line and the SPURS line the same each time: then nothing it can see has changed.
static void spu_jobqueue_park(spu_thread& spu, u32 addr)
{
	// This version of the module: its lock store and the branch back to the lock read
	if (spu._ref<be_t<u32>>(0x1ac8) != 0x21a00a8cu || spu._ref<be_t<u32>>(0x1a34) != 0x56c0058au || spu._ref<be_t<u32>>(0x1ad0) != 0x217fe286u)
	{
		return;
	}

	const u32 spurs = spu_idle_spurs(spu, addr);

	if (!spurs)
	{
		return;
	}

	const auto read_queue = [&]()
	{
		spu_idle_line line = spu_idle_read_line(addr);
		line[12] &= ~0x8000ull; // the lock bit: the other SPUs flip it all the time
		return line;
	};

	struct slot_t
	{
		u32 addr = 0;
		u32 same = 0;
		u64 last = 0;
		spu_idle_line queue{};
		spu_idle_line spurs{};
	};

	static thread_local std::array<slot_t, 4> s_slots{};
	static thread_local u32 s_next = 0;

	auto slot = std::find_if(s_slots.begin(), s_slots.end(), [&](const slot_t& s) { return s.addr == addr; });

	if (slot == s_slots.end())
	{
		slot = s_slots.begin() + s_next++ % s_slots.size();
		*slot = {};
		slot->addr = addr;
	}

	const u64 now = utils::get_tsc();
	const auto queue = read_queue();
	const auto kernel = spu_idle_read_spurs(spurs);

	// An SPU that ran a job in between took longer than an empty pass does
	const bool quick = now - slot->last < utils::get_tsc_freq() * 50 / 1'000'000;

	slot->same = quick && queue == slot->queue && kernel == slot->spurs ? slot->same + 1 : 0;
	slot->last = now;
	slot->queue = queue;
	slot->spurs = kernel;

	if (slot->same >= 4)
	{
		spu_idle_wait(spu, [&] { return read_queue() != queue || spu_idle_read_spurs(spurs) != kernel; });
		slot->last = utils::get_tsc();
	}
}

bool spu_thread::process_mfc_cmd()
{

	// Stall infinitely if MFC queue is full
	while (mfc_size >= 16) [[unlikely]]
	{
		// Reset MFC timestamp in the case of full queue
		mfc_queued_ops_timeout = 0;

		if (test_stopped())
		{
			return false;
		}

		// Process MFC commands
		do_mfc();

		if (mfc_size < 16)
		{
			break;
		}

		auto old = state.add_fetch(cpu_flag::wait);

		if (is_stopped(old))
		{
			return false;
		}

		thread_ctrl::wait_on(state, old);
	}

	spu::scheduler::concurrent_execution_watchdog watchdog(*this);
	spu_log.trace("DMAC: (%s)", ch_mfc_cmd);

	if (spu_poll_park_enabled() && spu_poll_park_thread(*this))
	{
		if (ch_mfc_cmd.cmd == MFC_GET_CMD || ch_mfc_cmd.cmd == MFC_GETB_CMD || ch_mfc_cmd.cmd == MFC_GETF_CMD)
		{
			spu_poll_park_get(*this, ch_mfc_cmd);
		}
		else
		{
			spu_poll_park_other_cmd();
		}
	}

	switch (ch_mfc_cmd.cmd)
	{
	case MFC_SDCRT_CMD:
	case MFC_SDCRTST_CMD:
		return true;
	case MFC_GETLLAR_CMD:
	{
		if (g_spu_arcade_idle.observe()) [[unlikely]]
		{
			// The job chain policy module (loaded at 0xa00) keeps its copy of the chain at 0x4a00
			if ((ch_mfc_cmd.lsa & 0x3ff80) == 0x4a00 && pc >= 0xa00 && pc < 0x4a00)
			{
				spu_jobchain_park(*this, ch_mfc_cmd.eal & -128);
			}
			// The job queue policy module's lock read
			else if (pc == 0x1a20)
			{
				spu_jobqueue_park(*this, ch_mfc_cmd.eal & -128);
			}
		}

		perf_meter<"GETLLAR"_u64> perf0;

		const u32 addr = ch_mfc_cmd.eal & -128;
		const auto& data = vm::_ref<spu_rdata_t>(addr);

		if (addr == last_faddr)
		{
			// TODO: make this configurable and possible to disable
			spu_log.trace(u8"GETLLAR after fail: addr=0x%x, time=%u c", last_faddr, (perf0.get() - last_ftsc));
		}

		if (addr == last_faddr && perf0.get() - last_ftsc < 1000 && (vm::reservation_acquire(addr) & -128) == last_ftime)
		{
			rtime = last_ftime;
			raddr = last_faddr;
			last_ftime = 0;
			spu_watch_ls_write(this, ch_mfc_cmd, ch_mfc_cmd.lsa & 0x3ff80);
			mov_rdata(_ref<spu_rdata_t>(ch_mfc_cmd.lsa & 0x3ff80), rdata); note_ls_write(ch_mfc_cmd.lsa & 0x3ff80, 128);
			ch_atomic_stat.set_value(MFC_GETLLAR_SUCCESS);
			return true;
		}
		else
		{
			// Silent failure
			last_faddr = 0;
		}

		if (raddr)
		{
			if (raddr != addr)
			{
				// Last check for event before we replace the reservation with a new one
				if (~ch_events.load().events & SPU_EVENT_LR && reservation_check(raddr, rdata, addr))
				{
					set_events(SPU_EVENT_LR);
				}
			}
			else
			{
				// Check if we can reuse our existing reservation
				auto& res = vm::reservation_acquire(addr);
				const u64 this_time = res;

				if (this_time % 128 == 0 && cmp_rdata(rdata, data))
				{
					spu_watch_ls_write(this, ch_mfc_cmd, ch_mfc_cmd.lsa & 0x3ff80);
					mov_rdata(_ref<spu_rdata_t>(ch_mfc_cmd.lsa & 0x3ff80), rdata); note_ls_write(ch_mfc_cmd.lsa & 0x3ff80, 128);
					ch_atomic_stat.set_value(MFC_GETLLAR_SUCCESS);

					// Need to check twice for it to be accurate, the code is before and not after this check for:
					// 1. Reduce time between reservation accesses so TSX panelty would be lowered
					// 2. Increase the chance of change detection: if GETLLAR has been called again new data is probably wanted
					if (rdata_fence() && this_time == res && cmp_rdata(rdata, data))
					{
						if (this_time != rtime)
						{
							// Reservation was lost but the data itself remains unchanged so try to ignore it
							set_events(SPU_EVENT_LR);
							rtime = this_time;
						}

						if ([&]() -> bool
						{
							// Validation that it is indeed GETLLAR spinning (large time window is intentional,
							// in this machine's timer ticks: see getllar_loop_window_ticks)
							if (last_getllar_addr != addr || last_getllar_gpr1 != gpr[1]._u32[3] || perf0.get() - last_gtsc >= getllar_loop_window_ticks() || (interrupts_enabled && ch_events.load().mask))
							{
								// Seemingly not
								getllar_busy_waiting_switch = umax;
								getllar_spin_count = 0;
								getllar_outbuf_hits = 0;
								return true;
							}

							if (last_getllar != pc || last_getllar_lsa != ch_mfc_cmd.lsa)
							{
								getllar_busy_waiting_switch = umax;
								getllar_spin_count = 0;
								getllar_outbuf_hits = 0;
								return true;
							}

							// Check if LSA points to an OUT buffer on the stack from a caller - unlikely to be a loop
							//
							// Memoised, because deriving it is expensive out of all proportion to what it
							// decides. dump_callstack_list walks the whole stack and calls is_exec_code on
							// each candidate, which allocates a vector<bool> sized to pc/4 and scans for
							// branch targets. A whole-process profile of Spider-Man: Web of Shadows, whose
							// SPU code spins on GETLLAR with an LSA in the top 64K of local store, put
							// dump_callstack_list at 19.6% of all CPU inclusive -- the largest single item
							// after process_mfc_cmd itself, and far more than the RSX thread spent on the
							// frame.
							//
							// Only the innermost frame is wanted here, and it is a function of pc, the
							// stack pointer and the link register, so it is recomputed only when one of
							// those moves. Keying on the values rather than on getllar_spin_count matters:
							// that counter is reset from several other paths, so it is frequently zero and
							// gating on it still recomputed constantly.
							//
							// A stale answer across an unrelated LS write is acceptable. This decides only
							// whether the address looks like a caller's OUT buffer, and calls it "unlikely
							// to be a loop".
							if (last_getllar_lsa >= SPU_LS_SIZE - 0x10000 && last_getllar_lsa > last_getllar_gpr1)
							{
								const u32 cs_sp = gpr[1]._u32[3];
								const u32 cs_lr = gpr[0]._u32[3];

								if (getllar_cs_pc != pc || getllar_cs_sp != cs_sp || getllar_cs_lr != cs_lr)
								{
									getllar_cs_pc = pc;
									getllar_cs_sp = cs_sp;
									getllar_cs_lr = cs_lr;

									const auto cs = dump_callstack_list();
									getllar_cs_first = cs.empty() ? umax : cs[0].second;
								}

								// Stop believing the verdict once it is contradicted by repetition.
								//
								// Saying "not a loop" here is not free. It resets the spin count and
								// leaves the switch at umax, and the caller then skips both busy_wait
								// and the sleep path and returns immediately, so the SPU re-executes
								// GETLLAR at full rate with no backoff at all. The spin count never
								// reaches 4, so the optimisation is never evaluated, and the 400ms
								// "don't be stubborn" fallback that would force a sleep is never
								// reached either. One SPU in that state holds a core flat out.
								//
								// Web of Shadows sits in exactly that case: its GETLLAR sites use an
								// LSA in the top 64K of local store that looks like a caller's OUT
								// buffer, and process_mfc_cmd measured 55% of all CPU across the
								// process while the game ran at 10-15fps.
								//
								// Re-entering the same site with the same stack this many times is
								// itself the evidence that it is a loop, whatever the LSA looks like,
								// so hand it back to the normal spin detection and let that decide
								// between busy-waiting and sleeping.
								if (getllar_cs_first != umax && last_getllar_lsa > getllar_cs_first &&
									getllar_outbuf_hits < 32)
								{
									getllar_outbuf_hits++;
									getllar_busy_waiting_switch = umax;
									getllar_spin_count = 0;
									return true;
								}
							}

							getllar_spin_count = std::min<u32>(getllar_spin_count + 1, u16{umax});

							if (getllar_busy_waiting_switch == umax && getllar_spin_count == 4)
							{
								// Hidden value to force busy waiting (100 to 1 are dynamically adjusted, 0 is not)
								if (!g_cfg.core.spu_getllar_spin_optimization_disabled)
								{
									getllar_evaluate_time = perf0.get();
									auto& history = getllar_wait_time[(addr % SPU_LS_SIZE) / 128];

									getllar_busy_waiting_switch =
										evaluate_spin_optimization({ history.data(), history.size() }, getllar_evaluate_time, g_cfg.core.spu_getllar_busy_waiting_percentage);
								}
								else
								{
									getllar_busy_waiting_switch = 1;
								}
							}
							// Don't be stubborn, force operating sleep if too much time has passed
							// (in this machine's timer ticks: see getllar_spin_limit_ticks)
							else if (getllar_busy_waiting_switch == 1 && perf0.get() > getllar_evaluate_time && perf0.get() - getllar_evaluate_time >= getllar_spin_limit_ticks())
							{
								// Hidden value to force busy waiting
								if (!g_cfg.core.spu_getllar_spin_optimization_disabled)
								{
									spu_log.trace("SPU wait for 0x%x", addr);
									getllar_wait_time[(addr % SPU_LS_SIZE) / 128].front() = 1;
									getllar_busy_waiting_switch = 0;
									note_getllar_spin_ended();
								}
							}

							// Either 1 or umax
							return getllar_busy_waiting_switch != 0;
						}())
						{
							if (g_cfg.core.mfc_debug)
							{
								auto& dump = mfc_history[mfc_dump_idx++ % spu_thread::max_mfc_dump_idx];
								dump.cmd = ch_mfc_cmd;
								dump.cmd.eah = pc;
								dump.block_hash = block_hash;
								std::memcpy(dump.data, rdata, 128);
							}

							last_getllar = pc;
							last_getllar_gpr1 = gpr[1]._u32[3];
							last_getllar_lsa = ch_mfc_cmd.lsa;

							if (getllar_busy_waiting_switch == 1)
							{
								getllar_wait_time[(addr % SPU_LS_SIZE) / 128].front() = 0;

#if defined(ARCH_X64)
								if (utils::has_um_wait())
								{
									if (utils::has_waitpkg())
									{
										__tpause(std::min<u32>(getllar_spin_count, 10) * 500, 0x1);
									}
									else
									{
										struct check_wait_t
										{
											static FORCE_INLINE bool needs_wait(u64 rtime, const atomic_t<u64>& mem_rtime) noexcept
											{
												return rtime == mem_rtime;
											}
										};

										// Provide the first X64 cache line of the reservation to be tracked
										__mwaitx<check_wait_t>(std::min<u32>(getllar_spin_count, 17) * 500, 0xf0, std::addressof(data), +rtime, vm::reservation_acquire(addr));
									}
								}
								else
#endif
								{
									busy_wait(300);
								}

								if (getllar_spin_count == 3)
								{
									// Check other reservations in other threads
									lv2_obj::notify_all();
								}

								// Reset perf
								perf0.restart();
							}

							last_gtsc = perf0.get();
							return true;
						}

						// Spinning, might as well yield cpu resources
						state += cpu_flag::wait;

						usz cache_line_waiter_index = umax;

						if (auto [wait_var, flag_val] = vm::reservation_notifier_begin_wait(addr, rtime); wait_var)
						{
							cache_line_waiter_index = register_cache_line_waiter(addr);
							utils::bless<atomic_t<u32>>(&wait_var->raw().wait_flag)->wait(flag_val, atomic_wait_timeout{100'000});
							vm::reservation_notifier_end_wait(*wait_var);
						}

						deregister_cache_line_waiter(cache_line_waiter_index);

						static_cast<void>(test_stopped());

						// Quick check if there were reservation changes
						const u64 new_time = res;

						if (new_time % 128 == 0 && cmp_rdata(rdata, data) && rdata_fence() && res == new_time && cmp_rdata(rdata, data))
						{
							if (g_cfg.core.mfc_debug)
							{
								auto& dump = mfc_history[mfc_dump_idx++ % spu_thread::max_mfc_dump_idx];
								dump.cmd = ch_mfc_cmd;
								dump.cmd.eah = pc;
								dump.block_hash = block_hash;
								std::memcpy(dump.data, rdata, 128);
							}

							if (new_time != rtime)
							{
								// Reservation was lost but the data itself remains unchanged so try to ignore it
								set_events(SPU_EVENT_LR);
								rtime = new_time;
							}

							u8& val = getllar_wait_time[(addr % SPU_LS_SIZE) / 128].front();
							val = static_cast<u8>(std::min<u32>(val + 1, u8{umax}));

							// Reset perf
							perf0.restart();
							last_gtsc = perf0.get();
							return true;
						}

						static atomic_t<u32> g_changed, g_unchanged;

						if (new_time == this_time && res == this_time)
						{
							spu_log.trace("RTIME unchanged on address 0x%x", addr);

							g_unchanged++;

							// Notify threads manually, memory data has likely changed and broke the reservation for others
							if (vm::reservation_notifier_count(addr, new_time) && res == new_time)
							{
								vm::reservation_notifier_notify(addr, new_time);
							}
						}
						else
						{
							g_changed++;
						}

						if ((g_changed + g_unchanged) % 200 == 0)
						{
							spu_log.trace("SPU GETLLAR wait on RTIME stats: unchanged=%d, changed=%d", +g_unchanged, +g_changed);
						}
					}
				}

				if (this_time == rtime)
				{
					// Notify threads manually, memory data has likely changed and broke the reservation for others
					if (vm::reservation_notifier_count(addr, this_time) && res == this_time)
					{
						vm::reservation_notifier_notify(addr, this_time);
					}
				}

				// We can't, LR needs to be set now
				set_events(SPU_EVENT_LR);
				static_cast<void>(test_stopped());

				// Reset perf
				perf0.restart();
			}

			last_getllar = pc;
			last_gtsc = perf0.get();
		}

		last_getllar_addr = addr;
		getllar_spin_count = 0;
		getllar_busy_waiting_switch = umax;

		u64 ntime = 0;
		rsx::reservation_lock rsx_lock(addr, 128);

#if defined(ARCH_ARM64)
		// See rdata_gs_line_in_flight()
		const bool gs_fetch = g_spu_getllar_settle.observe() && (ch_mfc_cmd.lsa & 0x3ff80) == c_gs_task_fetch_lsa && addr != spurs_addr;
		bool gs_checked = false;

		// True while gs_task's line is still being written and worth reading again
		const auto gs_line_wait = [&]() -> bool
		{
			if (!rdata_gs_line_in_flight(rdata))
			{
				s_gs_waiting = false;
				return false;
			}

			const u64 now = utils::get_tsc();

			if (!s_gs_waiting || s_gs_wait_addr != addr)
			{
				s_gs_waiting = true;
				s_gs_wait_addr = addr;
				s_gs_wait_start = now;

				// Nothing on the RSX side should wait on this line while its first half lands
				rsx_lock.unlock();
			}

			if (rdata_tsc_to_ns(now - s_gs_wait_start) < 100'000'000 && !is_stopped())
			{
				return true;
			}

			s_gs_waiting = false;
			spu_log.warning("GETLLAR: line 0x%x was still incomplete after %u ms; taken as it is (pc 0x%x)", addr, rdata_tsc_to_ns(now - s_gs_wait_start) / 1'000'000, pc);
			return false;
		};

	getllar_reread:
#endif
		for (u64 i = 0; i != umax; [&]()
		{
			if (state & cpu_flag::pause)
			{
				auto& sdata = *vm::get_super_ptr<spu_rdata_t>(addr);

				const bool ok = cpu_thread::if_suspended<0>(this, {&ntime}, [&]
				{
					// Guaranteed success
					ntime = vm::reservation_acquire(addr);
					mov_rdata_nt(rdata, sdata);
				});

				// Exit loop
				if (ok && (ntime & 127) == 0)
				{
					atomic_fence_seq_cst();
					i = -1;
					return;
				}
			}

			if (i < 24) [[likely]]
			{
				i++;
				busy_wait(300);
			}
			else
			{
				state += cpu_flag::wait + cpu_flag::temp;
				std::this_thread::yield();
				static_cast<void>(check_state());
			}
		}())
		{
			ntime = vm::reservation_acquire(addr);

			if (ntime & 127)
			{
				// There's an on-going reservation store, wait
				continue;
			}

			mov_rdata(rdata, data);

			// The snapshot is only valid if these loads are bracketed by the two timestamp
			// reads. x86-TSO gives that for free; on a weakly ordered machine the copy above
			// may be satisfied after the reload below, so the check would pass for data that
			// belongs to a later epoch. The PPU LARX path already fences here.
			atomic_fence_acquire();

			if (u64 time0 = vm::reservation_acquire(addr); ntime != time0)
			{
				// Reservation data has been modified recently
				if (time0 & vm::rsrv_unique_lock) i += 12;
				continue;
			}

			if (!cmp_rdata(rdata, data))
			{
				i += 2;
				continue;
			}

#if defined(ARCH_ARM64)
			if (gs_fetch)
			{
				// See rdata_gs_line_in_flight()
				if (gs_line_wait())
				{
					continue;
				}

				gs_checked = true;
			}
			// See rdata_looks_half_landed()
			else if (g_spu_getllar_settle.observe() && rdata_looks_half_landed(rdata) && addr != spurs_addr && !rdata_updated_by_this_spu(addr))
			{
				const u32 hash = compute_rdata_hash32(rdata);

				// A line that kept this shape through one wait is taken as it is until it changes
				if (s_getllar_settled_addr != addr || s_getllar_settled_hash != hash)
				{
					rdata_settle_wait();
					atomic_fence_acquire();

					if (vm::reservation_acquire(addr) != ntime || !cmp_rdata(rdata, data))
					{
						// It was still being written: read it again
						continue;
					}

					s_getllar_settled_addr = addr;
					s_getllar_settled_hash = hash;
				}
			}
#endif

			if (i >= 15 && g_cfg.core.perf_report) [[unlikely]]
			{
				perf_log.warning("GETLLAR: took too long: %u", i);
			}

			break;
		}

#if defined(ARCH_ARM64)
		// A read taken while every thread was suspended skips the checks in the loop
		if (gs_fetch && !gs_checked && gs_line_wait())
		{
			goto getllar_reread;
		}
#endif

		raddr = addr;
		rtime = ntime;
		spu_watch_ls_write(this, ch_mfc_cmd, ch_mfc_cmd.lsa & 0x3ff80);
		mov_rdata(_ref<spu_rdata_t>(ch_mfc_cmd.lsa & 0x3ff80), rdata); note_ls_write(ch_mfc_cmd.lsa & 0x3ff80, 128);

		ch_atomic_stat.set_value(MFC_GETLLAR_SUCCESS);

		if (g_cfg.core.mfc_debug)
		{
			auto& dump = mfc_history[mfc_dump_idx++ % spu_thread::max_mfc_dump_idx];
			dump.cmd = ch_mfc_cmd;
			dump.cmd.eah = pc;
			dump.block_hash = block_hash;
			std::memcpy(dump.data, rdata, 128);
		}

		return true;
	}

	case MFC_PUTLLC_CMD:
	{
#if defined(ARCH_ARM64)
		// See rdata_looks_half_landed()
		if (g_spu_getllar_settle.observe())
		{
			rdata_note_putllc_line(ch_mfc_cmd.eal & -128);
		}
#endif

		// Avoid logging useless commands if there is no reservation
		const bool dump = g_cfg.core.mfc_debug && raddr;

		const bool is_spurs_task_wait = pc == 0x11e4 && spurs_addr != 0u - 0x80u;

		if (!is_spurs_task_wait || spurs_addr != raddr || spurs_waited)
		{
			//
		}
		else if ((_ref<u8>(0x100 + 0x73) & (1u << index)) == 0 && (static_cast<u8>(rdata[0x73]) & (1u << index)) != 0)
		{
			// Wait for other threads to complete their tasks (temporarily)
			u32 max_run = group->max_run;

			auto [prev_running, ok] = spurs_entered_wait ? std::make_pair(+group->spurs_running, false) :
				group->spurs_running.fetch_op([max_run, num = group->max_num](u32& x)
			{
				if (x >= max_run && max_run < num)
				{
					x--;
					return true;
				}

				return false;
			});

			if (ok || spurs_entered_wait)
			{
				lv2_obj::prepare_for_sleep(*this);

				if (ok)
				{
					if (prev_running == max_run)
					{
						group->spurs_running.notify_one();

						if (group->spurs_running == max_run - 1)
						{
							// Try to let another thread slip in and take over execution
							thread_ctrl::wait_for(300);

							// Update value
							prev_running = group->spurs_running + 1;
						}
					}

					// Restore state
					prev_running--;
				}

				const u64 before = get_system_time();
				u64 current = before;

				spurs_waited = true;
				spurs_entered_wait = true;

				// Wait the duration of one and a half tasks
				const u64 spurs_wait_time = std::clamp<u64>(spurs_average_task_duration / spurs_task_count_to_calculate * 3 / 2, 10'000, 100'000);
				spurs_wait_duration_last = spurs_wait_time;

				if (spurs_last_task_timestamp)
				{
					const u64 avg_entry = spurs_average_task_duration / spurs_task_count_to_calculate;
					spurs_average_task_duration -= avg_entry;
					spurs_average_task_duration += std::min<u64>(45'000, current - spurs_last_task_timestamp);
					spu_log.trace("duration: %d, avg=%d", current - spurs_last_task_timestamp, spurs_average_task_duration / spurs_task_count_to_calculate);
					spurs_last_task_timestamp = 0;
				}

				while (true)
				{
					if (is_stopped() || current - before >= spurs_wait_time)
					{
						// Timed-out
						group->spurs_running++;
						break;
					}

					if (prev_running >= max_run)
					{
						thread_ctrl::wait_on(group->spurs_running, prev_running, spurs_wait_time - (current - before));
					}

					max_run = group->max_run;

					prev_running = group->spurs_running.fetch_op([max_run](u32& x)
					{
						if (x < max_run)
						{
							x++;
							return true;
						}

						return false;
					}).first;

					if (prev_running < max_run)
					{
						break;
					}

					current = get_system_time();
				}

				state += cpu_flag::temp;
				static_cast<void>(test_stopped());
			}
		}

		if (do_putllc(ch_mfc_cmd))
		{
			ch_atomic_stat.set_value(MFC_PUTLLC_SUCCESS);

			if (is_spurs_task_wait)
			{
				const bool is_idle = (_ref<u8>(0x100 + 0x73) & (1u << index)) != 0;
				const bool was_idle = (static_cast<u8>(rdata[0x73]) & (1u << index)) != 0;

				if (!was_idle && is_idle)
				{
					const u32 prev_running = group->spurs_running.fetch_op([](u32& x)
					{
						if (x)
						{
							x--;
							return true;
						}

						return false;
					}).first;

					if (prev_running)
					{
						spurs_entered_wait = true;
					}

					if (prev_running == group->max_run && prev_running < group->max_num)
					{
						group->spurs_running.notify_one();
					}
				}
				else if (was_idle && !is_idle)
				{
					// Cleanup
					const u64 current = get_system_time();

					if (spurs_last_task_timestamp)
					{
						const u64 avg_entry = spurs_average_task_duration / spurs_task_count_to_calculate;
						spurs_average_task_duration -= avg_entry;
						spurs_average_task_duration += std::min<u64>(45'000, current - spurs_last_task_timestamp);
						spu_log.trace("duration: %d, avg=%d", current - spurs_last_task_timestamp, spurs_average_task_duration / spurs_task_count_to_calculate);
						spurs_last_task_timestamp = 0;
					}

					spurs_last_task_timestamp = current;
					spurs_waited = false;
					spurs_entered_wait = false;
				}
			}
		}
		else
		{
			ch_atomic_stat.set_value(MFC_PUTLLC_FAILURE);
		}

		if (dump)
		{
			auto& dump = mfc_history[mfc_dump_idx++ % max_mfc_dump_idx];
			dump.cmd = ch_mfc_cmd;
			dump.cmd.eah = pc;
			dump.cmd.tag = static_cast<u32>(ch_atomic_stat.get_value()); // Use tag as atomic status
			dump.block_hash = block_hash;
			std::memcpy(dump.data, _ptr<u8>(ch_mfc_cmd.lsa & 0x3ff80), 128);
		}

		static_cast<void>(test_stopped());
		return true;
	}
	case MFC_PUTLLUC_CMD:
	{
		if (g_cfg.core.mfc_debug)
		{
			auto& dump = mfc_history[mfc_dump_idx++ % max_mfc_dump_idx];
			dump.cmd = ch_mfc_cmd;
			dump.cmd.eah = pc;
			dump.block_hash = block_hash;
			std::memcpy(dump.data, _ptr<u8>(ch_mfc_cmd.lsa & 0x3ff80), 128);
		}

		do_putlluc(ch_mfc_cmd);
		ch_atomic_stat.set_value(MFC_PUTLLUC_SUCCESS);
		static_cast<void>(test_stopped());
		return true;
	}
	case MFC_PUTQLLUC_CMD:
	{
		if (g_cfg.core.mfc_debug)
		{
			auto& dump = mfc_history[mfc_dump_idx++ % max_mfc_dump_idx];
			dump.cmd = ch_mfc_cmd;
			dump.cmd.eah = pc;
			dump.block_hash = block_hash;
			std::memcpy(dump.data, _ptr<u8>(ch_mfc_cmd.lsa & 0x3ff80), 128);
		}

		const u32 mask = std::rotl<u32>(1, ch_mfc_cmd.tag);

		if ((mfc_barrier | mfc_fence) & mask) [[unlikely]]
		{
			mfc_queue[mfc_size++] = ch_mfc_cmd;
			mfc_fence |= mask;
		}
		else
		{
			do_putlluc(ch_mfc_cmd);
		}

		return true;
	}
	case MFC_SNDSIG_CMD:
	case MFC_SNDSIGB_CMD:
	case MFC_SNDSIGF_CMD:
	{
		if (ch_mfc_cmd.size != 4)
		{
			break;
		}

		[[fallthrough]];
	}
	case MFC_PUT_CMD:
	case MFC_PUTB_CMD:
	case MFC_PUTF_CMD:
	case MFC_PUTR_CMD:
	case MFC_PUTRB_CMD:
	case MFC_PUTRF_CMD:
	case MFC_GET_CMD:
	case MFC_GETB_CMD:
	case MFC_GETF_CMD:
	case MFC_SDCRZ_CMD:
	{
		if (ch_mfc_cmd.size <= 0x4000) [[likely]]
		{
			bool do_mfc_now = false;

			if (do_dma_check(ch_mfc_cmd)) [[likely]]
			{
				if (!g_cfg.core.mfc_transfers_shuffling)
				{
					if (ch_mfc_cmd.size)
					{
						do_dma_transfer(this, ch_mfc_cmd, ls);
					}

					return true;
				}

				if (!mfc_queued_ops_timeout)
				{
					if (g_cfg.core.spu_decoder != spu_decoder_type::llvm)
					{
						state += cpu_flag::pending;
					}

					mfc_queued_ops_timeout = g_cfg.core.mfc_shuffling_instructions;
				}
			}

			// ARMSX3: only with shuffling on. Upstream drains here with it off too, whenever a command
			// has to wait (do_dma_check failed), which moves every game's DMA timing; off stays as it was.
			if (g_cfg.core.mfc_transfers_shuffling && g_cfg.core.mfc_transfers_shuffling < mfc_size + 1)
			{
				// Cannot be postponed anymore
				do_mfc_now = true;
			}

			mfc_queue[mfc_size++] = ch_mfc_cmd;
			mfc_fence |= std::rotl<u32>(1, ch_mfc_cmd.tag);

			if (ch_mfc_cmd.cmd & MFC_BARRIER_MASK)
			{
				mfc_barrier |= std::rotl<u32>(1, ch_mfc_cmd.tag);
			}

			if (do_mfc_now)
			{
				do_mfc();
				mfc_queued_ops_timeout = 0;
			}

			return true;
		}

		break;
	}
	case MFC_PUTL_CMD:
	case MFC_PUTLB_CMD:
	case MFC_PUTLF_CMD:
	case MFC_PUTRL_CMD:
	case MFC_PUTRLB_CMD:
	case MFC_PUTRLF_CMD:
	case MFC_GETL_CMD:
	case MFC_GETLB_CMD:
	case MFC_GETLF_CMD:
	{
		if (ch_mfc_cmd.size <= 0x4000) [[likely]]
		{
			auto& cmd = mfc_queue[mfc_size];
			cmd = ch_mfc_cmd;

			//if (g_cfg.core.mfc_debug)
			//{
			//  TODO: This needs a disambiguator with list elements dumping
			//	auto& dump = mfc_history[mfc_dump_idx++ % max_mfc_dump_idx];
			//	dump.cmd = ch_mfc_cmd;
			//	dump.cmd.eah = pc;
			//	std::memcpy(dump.data, _ptr<u8>(ch_mfc_cmd.eah & 0x3fff0), std::min<u32>(ch_mfc_cmd.size, 128));
			//}

			bool do_mfc_now = false;

			if (do_dma_check(cmd)) [[likely]]
			{
				if (!g_cfg.core.mfc_transfers_shuffling)
				{
					if (!cmd.size || do_list_transfer(cmd)) [[likely]]
					{
						return true;
					}
				}
				else
				{
					if (!mfc_queued_ops_timeout)
					{
						if (g_cfg.core.spu_decoder != spu_decoder_type::llvm)
						{
							state += cpu_flag::pending;
						}

						mfc_queued_ops_timeout = g_cfg.core.mfc_shuffling_instructions;
					}

					if (g_cfg.core.mfc_transfers_shuffling < mfc_size + 1)
					{
						// Cannot be postponed anymore
						do_mfc_now = true;
					}
				}
			}

			mfc_size++;
			mfc_fence |= std::rotl<u32>(1, cmd.tag);

			if (cmd.cmd & MFC_BARRIER_MASK)
			{
				mfc_barrier |= std::rotl<u32>(1, cmd.tag);
			}

			if (do_mfc_now)
			{
				do_mfc();
				mfc_queued_ops_timeout = 0;
			}

			if (check_mfc_interrupts(pc + 4))
			{
				do_mfc(false);
				spu_runtime::g_escape(this);
			}

			return true;
		}

		break;
	}
	case MFC_BARRIER_CMD:
	case MFC_EIEIO_CMD:
	case MFC_SYNC_CMD:
	{
		if (mfc_size == 0)
		{
			atomic_fence_seq_cst();
		}
		else
		{
			mfc_queue[mfc_size++] = ch_mfc_cmd;
			mfc_barrier |= -1;
			mfc_fence |= std::rotl<u32>(1, ch_mfc_cmd.tag);
		}

		return true;
	}
	default:
	{
		break;
	}
	}

	fmt::throw_exception("Unknown command (cmd=%s, lsa=0x%x, ea=0x%llx, tag=0x%x, size=0x%x)",
		ch_mfc_cmd.cmd, ch_mfc_cmd.lsa, ch_mfc_cmd.eal, ch_mfc_cmd.tag, ch_mfc_cmd.size);
}

bool spu_thread::reservation_check(u32 addr, const decltype(rdata)& data, u32 current_eal) const
{
	if (!addr)
	{
		// No reservation to be lost in the first place
		return false;
	}

	if ((vm::reservation_acquire(addr) & -128) != rtime)
	{
		return true;
	}

	if ((addr >> 28) < 2 || (addr >> 28) == 0xd)
	{
		// Always-allocated memory does not need strict checking (vm::main or vm::stack)
		return !cmp_rdata(data, *vm::get_super_ptr<decltype(rdata)>(addr)) && rdata_fence();
	}

	if ((addr >> 20) == (current_eal >> 20))
	{
		if (vm::check_addr(addr, vm::page_1m_size))
		{
			// Same random-access-memory page as the current MFC command, assume allocated
			return !cmp_rdata(data, vm::_ref<decltype(rdata)>(addr)) && rdata_fence();
		}

		if ((addr >> 16) == (current_eal >> 16) && vm::check_addr(addr, vm::page_64k_size))
		{
			// Same random-access-memory page as the current MFC command, assume allocated
			return !cmp_rdata(data, vm::_ref<decltype(rdata)>(addr)) && rdata_fence();
		}
	}

	// Ensure data is allocated (HACK: would raise LR event if not)
	// Set range_lock first optimistically
	range_lock->store(u64{128} << 32 | addr | vm::range_readable);

	u64 lock_val = *std::prev(std::end(vm::g_range_lock_set));
	u64 old_lock = 0;

	while (lock_val != old_lock)
	{
		// Since we want to read data, let's check readability first
		if (!(lock_val & vm::range_readable))
		{
			// Only one abnormal operation is "unreadable"
			if ((lock_val >> vm::range_pos) == (vm::range_locked >> vm::range_pos))
			{
				// All page flags are untouched and can be read safely
				if (!vm::check_addr(addr))
				{
					// Assume our memory is being (de)allocated
					range_lock->release(0);
					break;
				}

				// g_shmem values are unchanged too
				const u64 is_shmem = vm::g_shmem[addr >> 16];

				const u64 test_addr = is_shmem ? (is_shmem | static_cast<u16>(addr)) / 128 : u64{addr} / 128;
				const u64 lock_addr = lock_val / 128;

				if (test_addr == lock_addr)
				{
					// Our reservation is locked
					range_lock->release(0);
					break;
				}

				break;
			}
		}

		// Fallback to normal range check
		const u64 lock_addr = static_cast<u32>(lock_val);
		const u32 lock_size = static_cast<u32>(lock_val << 3 >> 35);

		if (lock_addr + lock_size <= addr || lock_addr >= addr + 128)
		{
			// We are outside locked range, so page flags are unaffected
			if (!vm::check_addr(addr))
			{
				range_lock->release(0);
				break;
			}
		}
		else if (!(lock_val & vm::range_readable))
		{
			range_lock->release(0);
			break;
		}

		old_lock = std::exchange(lock_val, *std::prev(std::end(vm::g_range_lock_set)));
	}

	if (!range_lock->load()) [[unlikely]]
	{
		return true;
	}

	const bool res = cmp_rdata(data, vm::_ref<decltype(rdata)>(addr));

	range_lock->release(0);
	return !res && rdata_fence();
}

bool spu_thread::reservation_check(u32 addr, u32 hash, atomic_t<u64, 128>* range_lock)
{
	if ((addr >> 28) < 2 || (addr >> 28) == 0xd)
	{
		// Always-allocated memory does not need strict checking (vm::main or vm::stack)
		return compute_rdata_hash32(*vm::get_super_ptr<decltype(rdata)>(addr)) != hash;
	}

	// Ensure data is allocated (HACK: would raise LR event if not)
	// Set range_lock first optimistically
	range_lock->store(u64{128} << 32 | addr | vm::range_readable);

	u64 lock_val = *std::prev(std::end(vm::g_range_lock_set));
	u64 old_lock = 0;

	while (lock_val != old_lock)
	{
		// Since we want to read data, let's check readability first
		if (!(lock_val & vm::range_readable))
		{
			// Only one abnormal operation is "unreadable"
			if ((lock_val >> vm::range_pos) == (vm::range_locked >> vm::range_pos))
			{
				// All page flags are untouched and can be read safely
				if (!vm::check_addr(addr))
				{
					// Assume our memory is being (de)allocated
					range_lock->release(0);
					break;
				}

				// g_shmem values are unchanged too
				const u64 is_shmem = vm::g_shmem[addr >> 16];

				const u64 test_addr = is_shmem ? (is_shmem | static_cast<u16>(addr)) / 128 : u64{addr} / 128;
				const u64 lock_addr = lock_val / 128;

				if (test_addr == lock_addr)
				{
					// Our reservation is locked
					range_lock->release(0);
					break;
				}

				break;
			}
		}

		// Fallback to normal range check
		const u64 lock_addr = static_cast<u32>(lock_val);
		const u32 lock_size = static_cast<u32>(lock_val << 3 >> 35);

		if (lock_addr + lock_size <= addr || lock_addr >= addr + 128)
		{
			// We are outside locked range, so page flags are unaffected
			if (!vm::check_addr(addr))
			{
				range_lock->release(0);
				break;
			}
		}
		else if (!(lock_val & vm::range_readable))
		{
			range_lock->release(0);
			break;
		}

		old_lock = std::exchange(lock_val, *std::prev(std::end(vm::g_range_lock_set)));
	}

	if (!range_lock->load()) [[unlikely]]
	{
		return true;
	}

	const bool res = compute_rdata_hash32(*vm::get_super_ptr<decltype(rdata)>(addr)) == hash;

	range_lock->release(0);
	return !res && rdata_fence();
}

usz spu_thread::register_cache_line_waiter(u32 addr)
{
	const u64 value = u64{compute_rdata_hash32(rdata)} << 32 | addr;

	for (usz attempts = 0; attempts < 2; attempts++)
	{
		// First, scan for a matching address waiter
		// Remembering a potentially empty spot
		usz empty_it = umax;

		for (usz i = 0; i < std::size(g_spu_waiters_by_value); i++)
		{
			auto [old, ok] = g_spu_waiters_by_value[i].fetch_op([&](u64& x)
			{
				if (x == 0)
				{
					empty_it = i;
					return false;
				}

				if ((x & -128) == value)
				{
					x++;
					return true;
				}

				return false;
			});

			if (ok)
			{
				return i;
			}
		}

		if (empty_it == umax)
		{
			continue;
		}

		// If we did not find existing an waiter, try to occupy an empty spot
		if (g_spu_waiters_by_value[empty_it].compare_and_swap_test(0, value + 1))
		{
			return empty_it;
		}
	}

	return umax;
}


void spu_thread::deregister_cache_line_waiter(usz index)
{
	if (index == umax)
	{
		return;
	}

	ensure(index < std::size(g_spu_waiters_by_value));

	g_spu_waiters_by_value[index].atomic_op([](u64& x)
	{
		x--;

		if ((x & 127) == 0)
		{
			x = 0;
		}
	});
}

std::pair<u32, u32> spu_thread::read_dec() const
{
	const u64 res = ch_dec_value - (is_dec_frozen ? 0 : (get_timebased_time() - ch_dec_start_timestamp));
	return {static_cast<u32>(res), static_cast<u32>(res >> 32)};
}

spu_thread::ch_events_t spu_thread::get_events(u64 mask_hint, bool waiting, bool reading)
{
	if (auto mask1 = ch_events.load().mask; mask1 & ~SPU_EVENT_IMPLEMENTED)
	{
		fmt::throw_exception("SPU Events not implemented (mask=0x%x)", mask1);
	}

retry:
	u32 collect = 0;

	// Check reservation status and set SPU_EVENT_LR if lost
	if (mask_hint & SPU_EVENT_LR)
	{
		if (reservation_check(raddr, rdata))
		{
			collect |= SPU_EVENT_LR;
			raddr = 0;
		}
	}

	// SPU Decrementer Event on underflow (use the upper 32-bits to determine it)
	if (mask_hint & SPU_EVENT_TM)
	{
		if (const u64 res = read_dec().second)
		{
			// Set next event to the next time the decrementer underflows
			ch_dec_start_timestamp -= res << 32;
			collect |= SPU_EVENT_TM;
		}
	}

	if (collect)
	{
		set_events(collect);
	}

	auto [res, ok] = ch_events.fetch_op([&](ch_events_t& events)
	{
		if (!reading)
			return false;
		if (waiting)
			events.waiting = !events.count;

		events.count = false;
		return true;
	});

	if (reading && res.locks && mask_hint & (SPU_EVENT_S1 | SPU_EVENT_S2))
	{
		busy_wait(100);
		goto retry;
	}

	return res;
}

void spu_thread::set_events(u32 bits)
{
	if (ch_events.atomic_op([&](ch_events_t& events)
	{
		events.events |= bits;

		// If one masked event was fired, set the channel count (even if the event bit was already 1)
		if (events.mask & bits)
		{
			events.count = true;
			return !!events.waiting && (bits & (SPU_EVENT_S1 | SPU_EVENT_S2));
		}

		return false;
	}))
	{
		notify();
	}
}

// Raises ::pending on an SPU thread at the moment its decrementer underflows, so a decrementer
// interrupt costs nothing until it is due. Polling for it instead meant ::pending was set for as
// long as interrupts were on, and every state check in compiled SPU code went through
// check_state() and cpu_work(): NBA 08 re-enables interrupts around every DMA wait on all five of
// its SPURS SPUs and writes decrementer values tens of seconds long, and its SPUs spent 97% of
// their time in that path and ~3% running the game.
struct spu_dec_intr_timer
{
	shared_mutex mutex;
	std::vector<std::pair<u64, u32>> armed; // (underflow time in timebase ticks, SPU thread id)

	void arm(u64 due, u32 id)
	{
		{
			std::lock_guard lock(mutex);

			const auto it = std::find_if(armed.begin(), armed.end(), [&](const auto& e) { return e.second == id; });

			if (it != armed.end())
			{
				it->first = due;
			}
			else
			{
				armed.emplace_back(due, id);
			}
		}

		thread_ctrl::notify(g_fxo->get<named_thread<spu_dec_intr_timer>>());
	}

	void operator()()
	{
		u64 sleep_us = umax;

		while (thread_ctrl::state() != thread_state::aborting)
		{
			thread_ctrl::wait_for(sleep_us);

			if (thread_ctrl::state() == thread_state::aborting)
			{
				break;
			}

			const u64 now = get_timebased_time();
			std::vector<u32> due_ids;
			sleep_us = umax;

			{
				std::lock_guard lock(mutex);

				for (auto it = armed.begin(); it != armed.end();)
				{
					if (it->first <= now)
					{
						due_ids.push_back(it->second);
						it = armed.erase(it);
						continue;
					}

					// get_timebased_time() runs at 80 MHz times clocks_scale / 100
					const u64 us = (it->first - now) * 100 / (80 * std::max<u64>(g_cfg.core.clocks_scale, 1)) + 1;
					sleep_us = std::min(sleep_us, us);
					++it;
				}
			}

			for (const u32 id : due_ids)
			{
				if (const auto spu = idm::get_unlocked<named_thread<spu_thread>>(id))
				{
					if (!spu->state.test_and_set(cpu_flag::pending))
					{
						spu->state.notify_one();
					}
				}
			}
		}
	}

	static constexpr auto thread_name = "SPU DEC Interrupts"sv;
};

void spu_thread::arm_dec_interrupt()
{
	if (is_dec_frozen)
	{
		return;
	}

	if (read_dec().second)
	{
		// Already underflowed: cpu_work() collects the event and takes the interrupt
		if (state.none_of(cpu_flag::pending))
		{
			state += cpu_flag::pending;
		}

		return;
	}

	// read_dec() reports the underflow once ch_dec_value + 1 ticks have passed since the write.
	// BIE/IRET call this at every interrupt enable, so hand the timer only a changed deadline.
	const u64 due = ch_dec_start_timestamp + ch_dec_value + 1;

	if (std::exchange(dec_intr_armed, due) != due)
	{
		g_fxo->get<named_thread<spu_dec_intr_timer>>().arm(due, id);
	}
}

void spu_thread::set_interrupt_status(bool enable)
{
	if (enable)
	{
		// Detect enabling interrupts with events masked
		if (auto mask = ch_events.load().mask; mask & SPU_EVENT_INTR_BUSY_CHECK)
		{
			// ARMSX3: upstream refuses these on the recompilers ("SPU Interrupts not implemented",
			// RPCS3 #18996: NBA 08, NBA 09, FIFA Street 3, NBA Street Homecourt). Compiled code
			// now takes them at its state checks, see exec_check_state in SPULLVMRecompiler.cpp.
			spu_log.trace("SPU Interrupts (mask=0x%x) are using CPU busy checking mode", mask);

			if (mask & SPU_EVENT_INTR_BUSY_CHECK & ~SPU_EVENT_TM)
			{
				// Reservation loss and signals can arrive at any moment: poll in cpu_work()
				if (state.none_of(cpu_flag::pending))
				{
					state += cpu_flag::pending;
				}
			}

			if (mask & SPU_EVENT_TM)
			{
				// The decrementer underflows at a known time: wake cpu_work() then
				arm_dec_interrupt();
			}
		}
	}

	interrupts_enabled = enable;
}

u32 spu_thread::get_ch_count(u32 ch)
{
	if (ch < 128) spu_log.trace("get_ch_count(ch=%s)", spu_ch_name[ch]);

	switch (ch)
	{
	case SPU_WrOutMbox:       return ch_out_mbox.get_count() ^ 1;
	case SPU_WrOutIntrMbox:   return ch_out_intr_mbox.get_count() ^ 1;
	case SPU_RdInMbox:        return ch_in_mbox.get_count();
	case MFC_RdTagStat:       return ch_tag_stat.get_count();
	case MFC_RdListStallStat: return ch_stall_stat.get_count();
	case MFC_WrTagUpdate:     return 1;
	case SPU_RdSigNotify1:    return ch_snr1.get_count();
	case SPU_RdSigNotify2:    return ch_snr2.get_count();
	case MFC_RdAtomicStat:    return ch_atomic_stat.get_count();
	case SPU_RdEventStat:     return static_cast<u32>(get_events().count);
	case MFC_Cmd:             return 16 - mfc_size;

	// Channels with a constant count of 1:
	case SPU_WrEventMask:
	case SPU_WrEventAck:
	case SPU_WrDec:
	case SPU_RdDec:
	case SPU_RdEventMask:
	case SPU_RdMachStat:
	case SPU_WrSRR0:
	case SPU_RdSRR0:
	case SPU_Set_Bkmk_Tag:
	case SPU_PM_Start_Ev:
	case SPU_PM_Stop_Ev:
	case MFC_RdTagMask:
	case MFC_LSA:
	case MFC_EAH:
	case MFC_EAL:
	case MFC_Size:
	case MFC_TagID:
	case MFC_WrTagMask:
	case MFC_WrListStallAck:
		return 1;
	default: break;
	}

	ensure(ch < 128u);
	spu_log.error("Unknown/illegal channel in RCHCNT (ch=%s)", spu_ch_name[ch]);
	return 0; // Default count
}

s64 spu_thread::get_ch_value(u32 ch)
{
	if (ch < 128) spu_log.trace("get_ch_value(ch=%s)", spu_ch_name[ch]);

	auto read_channel = [&](spu_channel& channel) -> s64
	{
		if (channel.get_count() == 0)
		{
			state += cpu_flag::wait + cpu_flag::temp;
		}

		if (state & cpu_flag::pending)
		{
			do_mfc();
		}

		// Reset GETLLAR metadata
		last_getllar_addr = umax;

		const s64 out = channel.pop_wait(*this);

		if (state & cpu_flag::wait)
		{
			wakeup_delay();
		}

		static_cast<void>(test_stopped());
		return out;
	};

	switch (ch)
	{
	case SPU_RdSRR0:
	{
		return srr0;
	}
	case SPU_RdInMbox:
	{
		if (ch_in_mbox.get_count() == 0)
		{
			state += cpu_flag::wait;
		}

		while (true)
		{
			if (state & cpu_flag::pending)
			{
				do_mfc();
			}

			const auto [old_count, out] = ch_in_mbox.pop_wait(*this);

			if (old_count)
			{
				if (old_count == 4 /* SPU_IN_MBOX_THRESHOLD */) // TODO: check this
				{
					int_ctrl[2].set(SPU_INT2_STAT_SPU_MAILBOX_THRESHOLD_INT);
				}

				check_state();
				return out;
			}

			auto old = +state;

			if (is_stopped(old))
			{
				return -1;
			}

			thread_ctrl::wait_on(state, old);
		}

		fmt::throw_exception("Unreachable"); // Fix unannotated fallthrough warning
	}

	case MFC_RdTagStat:
	{
		// May be more accurate but causes crashing on MFC commands postponing
		// if (u32 out; ch_tag_stat.try_read(out))
		// {
		// 	ch_tag_stat.set_value(0, false);
		// 	return out;
		// }

		if (state & cpu_flag::pending || mfc_queued_ops_timeout)
		{
			mfc_queued_ops_timeout = 0;
			do_mfc();
		}

		if (u32 out; ch_tag_stat.try_read(out))
		{
			ch_tag_stat.set_value(0, false);
			return out;
		}

		return read_channel(ch_tag_stat);
	}

	case MFC_RdTagMask:
	{
		return ch_tag_mask;
	}

	case SPU_RdSigNotify1:
	{
		return read_channel(ch_snr1);
	}

	case SPU_RdSigNotify2:
	{
		return read_channel(ch_snr2);
	}

	case MFC_RdAtomicStat:
	{
		if (u32 out; ch_atomic_stat.try_read(out))
		{
			ch_atomic_stat.set_value(0, false);
			return out;
		}

		// Will stall infinitely
		return read_channel(ch_atomic_stat);
	}

	case MFC_RdListStallStat:
	{
		if (u32 out; ch_stall_stat.try_read(out))
		{
			ch_stall_stat.set_value(0, false);
			return out;
		}

		// Will stall infinitely
		return read_channel(ch_stall_stat);
	}

	case SPU_RdDec:
	{
		u32 out = read_dec().first;

		//Polling: We might as well hint to the scheduler to slot in another thread since this one is counting down
		if (g_cfg.core.spu_loop_detection && out > spu::scheduler::native_jiffy_duration_us)
		{
			state += cpu_flag::wait;
			std::this_thread::yield();
		}

		return out;
	}

	case SPU_RdEventMask:
	{
		return ch_events.load().mask;
	}

	case SPU_RdEventStat:
	{
		const u32 mask1 = ch_events.load().mask;

		auto events = get_events(mask1, false, true);

		if (events.count)
		{
			return events.events & mask1;
		}

		spu_function_logger logger(*this, "MFC Events read");

		lv2_obj::prepare_for_sleep(*this);

		using resrv_ptr = std::add_pointer_t<const decltype(rdata)>;

		resrv_mem = vm::get_super_ptr<decltype(rdata)>(raddr);
		std::shared_ptr<utils::shm> rdata_shm;

		const u32 old_raddr = raddr;

		// Does not need to safe-access reservation if LR is the only event masked
		// Because it's either an access violation or a live-lock if an invalid memory is passed
		if (raddr && mask1 > SPU_EVENT_LR)
		{
			auto area = vm::get(vm::any, raddr);

			if (area && (area->flags & vm::preallocated))
			{
				if (!vm::check_addr(raddr))
				{
					resrv_mem = nullptr;
				}
			}
			else if (area)
			{
				// Ensure possession over reservation memory so it won't be de-allocated
				auto [base_addr, shm_] = area->peek(raddr);

				if (shm_)
				{
					const u32 data_offs = raddr - base_addr;
					rdata_shm = std::move(shm_);
					resrv_mem = reinterpret_cast<resrv_ptr>(rdata_shm->get() + data_offs);
				}
			}

			if (!resrv_mem)
			{
				spu_log.error("A dangling reservation address has been found while reading SPU_RdEventStat channel. (addr=0x%x, events_mask=0x%x)", raddr, mask1);
				raddr = 0;
				set_events(SPU_EVENT_LR);
			}
		}

		const usz seed = (utils::get_tsc() >> 8) % 100;

		usz cache_line_waiter_index = umax;

		auto check_cache_line_waiter = [&]()
		{
			if (cache_line_waiter_index == umax)
			{
				return true;
			}

			if ((g_spu_waiters_by_value[cache_line_waiter_index] & -128) == 0)
			{
				deregister_cache_line_waiter(cache_line_waiter_index);
				cache_line_waiter_index = umax;
				return false;
			}

			return true;
		};

		static atomic_t<u8> s_is_reservation_data_checking_thread = false;
		bool is_reservation_data_checking_thread = false;

		const bool is_LR_wait = raddr && mask1 & SPU_EVENT_LR;

		auto& history = eventstat_wait_time[(raddr % SPU_LS_SIZE) / 128];

		if (is_LR_wait)
		{
			const u32 spu_group_restart = group ? +group->stop_count : 0;

			// Check if waiting session changed
			if (eventstat_raddr != raddr || eventstat_block_counter != block_counter || last_getllar != eventstat_getllar || eventstat_spu_group_restart != spu_group_restart)
			{
				eventstat_raddr = raddr;
				eventstat_block_counter = block_counter;
				eventstat_getllar = last_getllar;
				eventstat_spu_group_restart = spu_group_restart;
				eventstat_spin_count = 0;
				eventstat_evaluate_time = get_system_time();
				eventstat_busy_waiting_switch = umax;
			}
			else
			{
				u8& val = history.front();
				val = static_cast<u8>(std::min<u32>(val + 1, u8{umax}));
			}

			// NOTE: this threshold is 12, which no phone reaches -- an 8 Gen 2 reports 8 threads
			// where a desktop reports 16 -- so one thread is elected to poll reservations on
			// desktop and none ever is here. Tried lowering it to 4 to see if that was the
			// Borderlands 2 hang: it is not. Same stall, and the SPU threads are already burning
			// 200-283 jiffies per 8s each in the reservation wait, so they were never asleep and
			// there was nothing for a dedicated poller to rescue. Left at upstream's value rather
			// than paying a permanent busy-waiter for no behaviour change.
			if (!s_is_reservation_data_checking_thread && utils::get_thread_count() >= 12)// && std::find(raddr_busy_wait_addr.begin(), raddr_busy_wait_addr.end(), raddr) != raddr_busy_wait_addr.end())
			{
				if (s_is_reservation_data_checking_thread.compare_and_swap_test(0, 1))
				{
					eventstat_busy_waiting_switch = 1;
					is_reservation_data_checking_thread = true;
					eventstat_raddr = 1;
					eventstat_spin_count = 0;
				}
			}

			lv2_obj::notify_all();
		}
		else
		{
			eventstat_busy_waiting_switch = 0;
			eventstat_raddr = 0;
			eventstat_block_counter = 0;
		}

		if (eventstat_busy_waiting_switch == umax)
		{
			bool value = false;

			// EXPERIMENT (ARMSX3_NO_SPU_BUSY_WAIT=1): never busy-wait on a reservation.
			//
			// Six SPURS kernels spinning at full rate on one 128-byte line, with the PPU
			// signalling through the same line, is the contention Black Flag hangs in: half of
			// every SPU conditional store fails and the claim sequence never completes. Upstream
			// defaults this off; this device has it on at 100%.
			static const bool s_no_busy_wait = []()
			{
				const char* env = std::getenv("ARMSX3_NO_SPU_BUSY_WAIT");
				return env && *env && *env != '0';
			}();

			if (is_LR_wait && g_cfg.core.spu_reservation_busy_waiting_enabled && !s_no_busy_wait)
			{
				// Make single-threaded groups inclined for busy-waiting
				value = evaluate_spin_optimization({ history.data(), history.size() }, eventstat_evaluate_time, g_cfg.core.spu_reservation_busy_waiting_percentage, group && group->max_num == 1) != 0;
			}

			eventstat_busy_waiting_switch = value ? 1 : 0;
		}

		for (bool is_first = true; !events.count; events = get_events(mask1 & ~SPU_EVENT_LR, true, true), is_first = false)
		{
			const auto old = +state;

			if (is_stopped(old))
			{
				if (is_reservation_data_checking_thread)
				{
					s_is_reservation_data_checking_thread = 0;

					// Check again other reservations in other threads
					lv2_obj::notify_all();
				}

				deregister_cache_line_waiter(cache_line_waiter_index);
				return -1;
			}

			// Optimized check
			if (is_LR_wait)
			{
				if (cache_line_waiter_index == umax)
				{
					cache_line_waiter_index = register_cache_line_waiter(raddr);
				}

				bool set_lr = false;

				if (!vm::check_addr(raddr) || rtime != vm::reservation_acquire(raddr))
				{
					set_lr = true;
				}
				else if (!cmp_rdata(rdata, *resrv_mem) && rdata_fence())
				{
					if (vm::reservation_acquire(raddr) == rtime)
					{
						// Confirm change in data only, register address for busy waiting
						if (std::find(raddr_busy_wait_addr.begin(), raddr_busy_wait_addr.end(), raddr) == raddr_busy_wait_addr.end())
						{
							std::rotate(raddr_busy_wait_addr.rbegin(), raddr_busy_wait_addr.rbegin() + 1, raddr_busy_wait_addr.rend());
							raddr_busy_wait_addr[0] = raddr;
						}

						vm::reservation_update(raddr);
					}

					// Notify threads manually, memory data has likely changed and broke the reservation for others
					if (vm::reservation_notifier_count(raddr, rtime) && vm::reservation_acquire(raddr) == rtime)
					{
						vm::reservation_notifier_notify(raddr, rtime);
					}

					set_lr = true;
					spu_log.trace("SPU Reservation Wait: Did not encounter notification (raddr=0x%x)", raddr);
				}

				if (set_lr)
				{
					raddr = 0;
					set_events(SPU_EVENT_LR);
					continue;
				}

				if (!is_first && eventstat_busy_waiting_switch != 1)
				{
					u8& val = history.front();
					val = static_cast<u8>(std::min<u32>(val + 1, u8{umax}));
				}
			}

			if (eventstat_busy_waiting_switch == 1)
			{
				// Don't be stubborn, force operating sleep if too much time has passed
				const u64 time_since = get_system_time() - eventstat_evaluate_time;

				// NOTE: the 9-thread split gives a phone 3ms of patience where a desktop gets
				// 50ms. Tried giving the 8-thread case the desktop window to see whether the
				// short fuse was what turned a contended wait into the thrash Borderlands 2
				// shows (~1.43M voluntary context switches per SPURS kernel, ~12k sleep/wake
				// cycles a second each). It is not: same hang, and the frozen kernel is frozen
				// for another reason entirely. Left at upstream's value rather than making every
				// 8-thread device busy-wait 16x longer for nothing.
				if (!is_reservation_data_checking_thread && time_since >= (utils::get_thread_count() >= 9 ? 50'000 : 3000))
				{
					spu_log.trace("SPU RdEventStat wait for 0x%x failed", raddr);
					history.front() = 2;
					eventstat_busy_waiting_switch = 0;
					continue;
				}

#if defined(ARCH_X64)
				if (utils::has_um_wait())
				{
					if (utils::has_waitpkg())
					{
						__tpause(static_cast<u32>(std::min<u64>(eventstat_spin_count, 10) * 500), 0x1);
					}
					else
					{
						struct check_wait_t
						{
							static FORCE_INLINE bool needs_wait(u64 rtime, const atomic_t<u64>& mem_rtime) noexcept
							{
								return rtime == mem_rtime;
							}
						};

						// Provide the first X64 cache line of the reservation to be tracked
						__mwaitx<check_wait_t>(static_cast<u32>(std::min<u64>(eventstat_spin_count, 17) * 500), 0xf0, std::addressof(*resrv_mem), +rtime, vm::reservation_acquire(raddr));
					}
				}
				else
#endif
				{
					busy_wait(300);
				}

				// Check other reservations in other threads
				lv2_obj::notify_all();

				eventstat_spin_count++;
				continue;
			}

			if (raddr && (mask1 & ~SPU_EVENT_TM) == SPU_EVENT_LR)
			{
				// ARMSX3_MAX_SPURS=<n> overrides the setting, so the thread count can be tested
				// without a settings screen. Six kernels collide on the control line 44% of the
				// time and the workload is dropped when contention reaches zero; fewer of them
				// is a smaller window for that, which is why upstream keeps this as a hack.
				static const u32 s_max_spurs_env = []() -> u32
				{
					const char* env = std::getenv("ARMSX3_MAX_SPURS");
					u32 n = 0;

					if (env && *env && std::from_chars(env, env + std::strlen(env), n, 10).ec == std::errc() && n >= 1 && n <= 6)
					{
						spu_log.success("ARMSX3_MAX_SPURS: limiting SPURS to %u threads", n);
						return n;
					}

					return 0;
				}();

				const u32 spurs_cap = s_max_spurs_env ? s_max_spurs_env : +g_cfg.core.max_spurs_threads;

				if (u32 max_threads = std::min<u32>(spurs_cap, group ? group->max_num : u32{umax}); group && group->max_run != max_threads)
				{
					constexpr std::string_view spurs_suffix = "CellSpursKernelGroup"sv;

					if (group->name.ends_with(spurs_suffix) && !group->name.substr(0, group->name.size() - spurs_suffix.size()).ends_with("_libsail"))
					{
						// Hack: don't run more SPURS threads than specified.
						if (u32 old = atomic_storage<u32>::exchange(group->max_run, max_threads); old > max_threads)
						{
							spu_log.success("HACK: '%s' (0x%x) limited to %u threads.", group->name, group->id, max_threads);
						}
						else if (u32 running = group->spurs_running; old < max_threads && running >= old && running < max_threads)
						{
							group->spurs_running.notify_all();
						}
					}
				}

				if (true)
				{
					if (u32 work_count = g_spu_work_count)
					{
						// The fixed headroom of 10 assumes a many-core desktop. On an 8-thread phone
						// sub_saturate(8, 10) is 0, so this throttle fires on EVERY background SPU
						// compile and sleeps productive reservation waiters through scene warm-up.
						// Keep the desktop behaviour above 10 threads, give low-core devices a sane
						// non-zero floor. Ported from an earlier Android fork (d8a19e2c8).
						const u32 hw_threads = utils::get_thread_count();
						const u32 true_free = hw_threads > 10 ? (hw_threads - 10) : (hw_threads / 2);

						if (work_count > true_free)
						{
							// SPU thread count estimation
							const u32 thread_count = (group ? g_raw_spu_ctr + group->max_num : g_raw_spu_ctr + 3);

							if (thread_count && seed % thread_count < work_count - true_free)
							{
								// Make the SPU wait longer for other threads to do the work
								thread_ctrl::wait_for(200);
								continue;
							}
						}
					}

					// Check other reservations in other threads
					lv2_obj::notify_all();

					if (raddr - spurs_addr <= 0x80 && !g_cfg.core.spu_accurate_reservations && mask1 == SPU_EVENT_LR)
					{
						// Wait with extended timeout, in this situation we have notifications for nearly all writes making it possible
						// Abort notifications are handled specially for performance reasons
						if (auto [wait_var, flag_val] = vm::reservation_notifier_begin_wait(raddr, rtime); wait_var)
						{
							if (!cmp_rdata(rdata, *resrv_mem) && rdata_fence())
							{
								raddr = 0;
								set_events(SPU_EVENT_LR);
							}
							else if (check_cache_line_waiter())
							{
								utils::bless<atomic_t<u32>>(&wait_var->raw().wait_flag)->wait(flag_val, atomic_wait_timeout{200'000});
							}

							vm::reservation_notifier_end_wait(*wait_var);
						}

						continue;
					}

					const u32 _raddr = this->raddr;
#ifdef __linux__
					if (auto [wait_var, flag_val] = vm::reservation_notifier_begin_wait(_raddr, rtime); wait_var)
					{
						if (!cmp_rdata(rdata, *resrv_mem) && rdata_fence())
						{
							raddr = 0;
							set_events(SPU_EVENT_LR);
						}
						else if (check_cache_line_waiter())
						{
							utils::bless<atomic_t<u32>>(&wait_var->raw().wait_flag)->wait(flag_val, atomic_wait_timeout{50'000});
						}

						vm::reservation_notifier_end_wait(*wait_var);
					}
#else
					static thread_local bool s_tls_try_notify = false;
					s_tls_try_notify = false;

					const auto wait_cb = mask1 != SPU_EVENT_LR ? nullptr : +[](u64 attempts) -> bool
					{
						const auto _this = static_cast<spu_thread*>(cpu_thread::get_current());
						AUDIT(_this->get_class() == thread_class::spu);

						const auto old = +_this->state;

						if (is_stopped(old))
						{
							return false;
						}

						if (!attempts)
						{
							// Skip checks which have been done already
							return true;
						}

						bool set_lr = false;
						const u32 raddr = _this->raddr;

						if (!raddr)
						{
							return true;
						}

						if (!vm::check_addr(raddr))
						{
							set_lr = true;
						}
#ifdef __APPLE__
						// Weakly ordered host: fence like the other reservation-lost checks
						else if (!cmp_rdata(_this->rdata, *_this->resrv_mem) && rdata_fence())
#else
						else if (!cmp_rdata(_this->rdata, *_this->resrv_mem))
#endif
						{
							auto& wait_addrs = _this->raddr_busy_wait_addr;

							if (vm::reservation_acquire(raddr) == _this->rtime && std::find(wait_addrs.begin(), wait_addrs.end(), raddr) == wait_addrs.end())
							{
								std::rotate(wait_addrs.rbegin(), wait_addrs.rbegin() + 1, wait_addrs.rend());
								wait_addrs[0] = raddr;
							}

							// Notify threads manually, memory data has likely changed and broke the reservation for others
							if (vm::reservation_notifier_count(raddr, _this->rtime) >= 2 && vm::reservation_acquire(raddr) == _this->rtime)
							{
								s_tls_try_notify = true;
							}

							set_lr = true;
						}

						if (set_lr)
						{
							_this->raddr = 0;
							_this->set_events(SPU_EVENT_LR);
							return false;
						}

						// Check other reservations in other threads
						lv2_obj::notify_all();

						return true;
					};

					if (auto [wait_var, flag_val] = vm::reservation_notifier_begin_wait(_raddr, rtime); wait_var)
					{
						if (!cmp_rdata(rdata, *resrv_mem) && rdata_fence())
						{
							raddr = 0;
							set_events(SPU_EVENT_LR);
						}
						else if (check_cache_line_waiter())
						{
							atomic_wait_engine::set_one_time_use_wait_callback(wait_cb);
							utils::bless<atomic_t<u32>>(&wait_var->raw().wait_flag)->wait(flag_val, atomic_wait_timeout{100'000});
						}

						vm::reservation_notifier_end_wait(*wait_var);
					}

					if (s_tls_try_notify && vm::reservation_notifier_count(_raddr, rtime) && vm::reservation_acquire(_raddr) == rtime)
					{
						vm::reservation_notifier_notify(_raddr, rtime);
					}
#endif
				}

				continue;
			}

			thread_ctrl::wait_on(state, old, 100);
		}

		if (is_reservation_data_checking_thread)
		{
			s_is_reservation_data_checking_thread = 0;

			// Check again other reservations in other threads
			lv2_obj::notify_all();
		}

		deregister_cache_line_waiter(cache_line_waiter_index);

		const auto old = +state;

		if (is_paused(old - cpu_flag::suspend))
		{
			if (!raddr && old_raddr)
			{
				// Restore reservation address temporarily for debugging use
				raddr = old_raddr;
				check_state();
				raddr = 0;
			}
		}
		else if (!is_stopped(old))
		{
			wakeup_delay();
		}

		check_state();
		return events.events & mask1;
	}

	case SPU_RdMachStat:
	{
		// Return SPU Interrupt status in LSB
		return u32{interrupts_enabled} | (u32{get_type() == spu_type::isolated} << 1);
	}
	}

	fmt::throw_exception("Unknown/illegal channel in RDCH (ch=%d [%s])", ch, ch < 128 ? spu_ch_name[ch] : "???");
}

bool spu_thread::set_ch_value(u32 ch, u32 value)
{
	if (ch < 128) spu_log.trace("set_ch_value(ch=%s, value=0x%x)", spu_ch_name[ch], value);

	switch (ch)
	{
	case SPU_WrSRR0:
	{
		srr0 = value & 0x3fffc;
		return true;
	}

	case SPU_WrOutIntrMbox:
	{
		// Reset GETLLAR metadata
		last_getllar_addr = umax;

		if (get_type() >= spu_type::raw)
		{
			if (state & cpu_flag::pending)
			{
				do_mfc();
			}

			if (ch_out_intr_mbox.get_count())
			{
				state += cpu_flag::wait;
			}

			if (!ch_out_intr_mbox.push_wait(*this, value))
			{
				return false;
			}

			int_ctrl[2].set(SPU_INT2_STAT_MAILBOX_INT);
			wakeup_delay();
			check_state();
			return true;
		}

		state += cpu_flag::wait;

		lv2_obj::notify_all_t notify;

		const u32 code = value >> 24;

		// DIAGNOSTIC (Borderlands 2 hang): does an SPU ever try to signal the PPU at all?
		//
		// main_thread waits forever in sys_event_queue_receive on a queue it attached to this
		// group with sys_spu_thread_group_connect_event_all_threads, and the whole question is
		// whether the SPURS kernels ever reach the point of signalling it. Every SPU->PPU
		// notification -- send_event, throw_event, event_flag_set_bit and its impatient variant --
		// passes through this one channel write, so this single point covers all of them, before
		// any branch, so a wrong guess about WHICH call it uses cannot hide the answer.
		//
		// Reported once per (port, kind) pair, 256 lines at absolute worst: this is a channel
		// write on a hot path, and unbounded logging here would stall the emulator by itself --
		// which has already happened once in this port and cost hours.
		{
			events_sent++;

			static atomic_t<u32> s_signal_seen[64]{};

			const u32 port = code & 63;
			const u32 kind = code >> 6; // 0 send_event, 1 throw_event, 2 set_bit, 3 impatient
			const u32 bit = 1u << kind;

			if ((s_signal_seen[port].fetch_or(bit) & bit) == 0)
			{
				// pc and the thread matter as much as the port. Borderlands 2 hangs because the
				// kind=1 port=20 throw (value 0x54000000) that wakes main_thread is never issued
				// here, while a deliberately slowed x86 host issues it within microseconds of the
				// same wait. Knowing WHICH spu and at WHAT pc emits each throw is what makes the
				// two hosts comparable: if x86 throws port 20 from a pc our kernels never reach,
				// that pc is the last place the SPURS handoff diverges.
				spu_log.warning("SPU->PPU signal: kind=%u port=%u value=0x%x pc=0x%05x thread='%s' (first for this pair)",
					kind, port, value, pc, *spu_tname.load());
			}
		}

		{
			if (code < 64)
			{
				/* ===== sys_spu_thread_send_event (used by spu_printf) ===== */

				u32 spup = code & 63;
				u32 data = 0;

				if (!ch_out_mbox.try_pop(data))
				{
					fmt::throw_exception("sys_spu_thread_send_event(value=0x%x, spup=%d): Out_MBox is empty", value, spup);
				}

				spu_log.trace("sys_spu_thread_send_event(spup=%d, data0=0x%x, data1=0x%x)", spup, value & 0x00ffffff, data);

				spu_function_logger logger(*this, "sys_spu_thread_send_event");

				shared_ptr<lv2_event_queue> queue;
				{
					std::lock_guard lock(group->mutex);

					if (ch_in_mbox.get_count())
					{
						// TODO: Check this
						spu_log.error("sys_spu_thread_send_event(spup=%d, data0=0x%x, data1=0x%x): In_MBox is not empty (%d)", spup, (value & 0x00ffffff), data, ch_in_mbox.get_count());
						ch_in_mbox.set_values(1, CELL_EBUSY);
						return true;
					}

					// Reserve a place in the inbound mailbox
					ch_in_mbox.set_values(1, CELL_OK);
					queue = this->spup[spup];
				}

				const auto res = !queue ? CELL_ENOTCONN :
					queue->send(SYS_SPU_THREAD_EVENT_USER_KEY, lv2_id, (u64{spup} << 32) | (value & 0x00ffffff), data);

				if (res == CELL_ENOTCONN)
				{
					spu_log.warning("sys_spu_thread_send_event(spup=%d, data0=0x%x, data1=0x%x): error (%s)", spup, (value & 0x00ffffff), data, res);
				}

				if (res == CELL_EAGAIN)
				{
					// Restore mailboxes state
					ch_out_mbox.set_value(data);
					ch_in_mbox.try_pop(data);
					return false;
				}

				atomic_storage<u32>::release(ch_in_mbox.values.raw().value0, res);
				return true;
			}
			else if (code < 128)
			{
				/* ===== sys_spu_thread_throw_event ===== */

				u32 spup = code & 63;
				u32 data = 0;

				if (!ch_out_mbox.try_pop(data))
				{
					fmt::throw_exception("sys_spu_thread_throw_event(value=0x%x, spup=%d): Out_MBox is empty", value, spup);
				}

				spu_log.trace("sys_spu_thread_throw_event(spup=%d, data0=0x%x, data1=0x%x)", spup, value & 0x00ffffff, data);

				spu_function_logger logger(*this, "sys_spu_thread_throw_event");

				shared_ptr<lv2_event_queue> queue;
				{
					std::lock_guard lock{group->mutex};
					queue = this->spup[spup];
				}

				// TODO: check passing spup value
				if (auto res = queue ? queue->send(SYS_SPU_THREAD_EVENT_USER_KEY, lv2_id, (u64{spup} << 32) | (value & 0x00ffffff), data) : CELL_ENOTCONN)
				{
					if (res == CELL_EAGAIN)
					{
						g_spu_event_throw_again++;
						ch_out_mbox.set_value(data);
						return false;
					}

					g_spu_event_throw_drop++;

					spu_log.warning("sys_spu_thread_throw_event(spup=%d, data0=0x%x, data1=0x%x) failed (error=%s)", spup, (value & 0x00ffffff), data, res);
				}
				else
				{
					g_spu_event_throw_ok++;
				}

				return true;
			}
			else if (code == 128)
			{
				/* ===== sys_event_flag_set_bit ===== */

				u32 flag = value & 0xffffff;
				u32 data = 0;

				if (!ch_out_mbox.try_pop(data))
				{
					fmt::throw_exception("sys_event_flag_set_bit(value=0x%x (flag=%d)): Out_MBox is empty", value, flag);
				}

				spu_log.trace("sys_event_flag_set_bit(id=%d, value=0x%x (flag=%d))", data, value, flag);

				spu_function_logger logger(*this, "sys_event_flag_set_bit");

				{
					std::lock_guard lock(group->mutex);

					if (ch_in_mbox.get_count())
					{
						// TODO: Check this
						spu_log.error("sys_event_flag_set_bit(value=0x%x (flag=%d)): In_MBox is not empty (%d)", value, flag, ch_in_mbox.get_count());
						ch_in_mbox.set_values(1, CELL_EBUSY);
						return true;
					}

					// Reserve a place in the inbound mailbox
					ch_in_mbox.set_values(1, CELL_OK);
				}

				// Use the syscall to set flag
				ensure(flag < 64); // bit shift with flag >= 64 is undefined behaviour
				const auto res = 0u + sys_event_flag_set(*this, data, 1ull << flag);

				if (res == CELL_EAGAIN)
				{
					// Restore mailboxes state
					ch_out_mbox.set_value(data);
					ch_in_mbox.try_pop(data);
					return false;
				}

				atomic_storage<u32>::release(ch_in_mbox.values.raw().value0, res);
				return true;
			}
			else if (code == 192)
			{
				/* ===== sys_event_flag_set_bit_impatient ===== */

				const u32 flag = value & 0xffffff;
				u32 data = 0;

				if (!ch_out_mbox.try_pop(data))
				{
					fmt::throw_exception("sys_event_flag_set_bit_impatient(value=0x%x (flag=%d)): Out_MBox is empty", value, flag);
				}

				spu_log.trace("sys_event_flag_set_bit_impatient(id=%d, value=0x%x (flag=%d))", data, value, flag);

				spu_function_logger logger(*this, "sys_event_flag_set_bit_impatient");

				// Use the syscall to set flag
				ensure(flag < 64); // bit shift with flag >= 64 is undefined behaviour
				if (sys_event_flag_set(*this, data, 1ull << flag) + 0u == CELL_EAGAIN)
				{
					g_spu_event_setbit_again++;
					ch_out_mbox.set_value(data);
					return false;
				}

				g_spu_event_setbit_ok++;

				return true;
			}
			else
			{
				fmt::throw_exception("SPU_WrOutIntrMbox: unknown data (value=0x%x, Out_MBox=%s)", value, ch_out_mbox);
			}
		}
	}

	case SPU_WrOutMbox:
	{
		if (state & cpu_flag::pending)
		{
			do_mfc();
		}

		if (ch_out_mbox.get_count())
		{
			state += cpu_flag::wait;
		}

		if (!ch_out_mbox.push_wait(*this, value))
		{
			return false;
		}

		check_state();
		return true;
	}

	case MFC_WrTagMask:
	{
		ch_tag_mask = value;

		if (ch_tag_upd)
		{
			const u32 completed = get_mfc_completed();

			if (completed && ch_tag_upd == MFC_TAG_UPDATE_ANY)
			{
				ch_tag_stat.set_value(completed);
				ch_tag_upd = MFC_TAG_UPDATE_IMMEDIATE;
			}
			else if (completed == value && ch_tag_upd == MFC_TAG_UPDATE_ALL)
			{
				ch_tag_stat.set_value(completed);
				ch_tag_upd = MFC_TAG_UPDATE_IMMEDIATE;
			}
		}

		return true;
	}

	case MFC_WrTagUpdate:
	{
		if (value > MFC_TAG_UPDATE_ALL)
		{
			break;
		}

		const u32 completed = get_mfc_completed();

		if (!value)
		{
			ch_tag_upd = MFC_TAG_UPDATE_IMMEDIATE;
			ch_tag_stat.set_value(completed);
		}
		else if (completed && value == MFC_TAG_UPDATE_ANY)
		{
			ch_tag_upd = MFC_TAG_UPDATE_IMMEDIATE;
			ch_tag_stat.set_value(completed);
		}
		else if (completed == ch_tag_mask && value == MFC_TAG_UPDATE_ALL)
		{
			ch_tag_upd = MFC_TAG_UPDATE_IMMEDIATE;
			ch_tag_stat.set_value(completed);
		}
		else
		{
			ch_tag_upd = value;
		}

		return true;
	}

	case MFC_LSA:
	{
		ch_mfc_cmd.lsa = value;
		return true;
	}

	case MFC_EAH:
	{
		ch_mfc_cmd.eah = value;
		return true;
	}

	case MFC_EAL:
	{
		ch_mfc_cmd.eal = value;
		return true;
	}

	case MFC_Size:
	{
		ch_mfc_cmd.size = static_cast<u16>(std::min<u32>(value, 0xffff));
		return true;
	}

	case MFC_TagID:
	{
		ch_mfc_cmd.tag = value & 0x1f;
		return true;
	}

	case MFC_Cmd:
	{
		ch_mfc_cmd.cmd = MFC(value & 0xff);
		return process_mfc_cmd();
	}

	case MFC_WrListStallAck:
	{
		value &= 0x1f;

		// Reset stall status for specified tag
		const u32 tag_mask = std::rotl<u32>(1, value);

		if (ch_stall_mask & tag_mask)
		{
			ch_stall_mask &= ~tag_mask;

			for (u32 i = 0; i < mfc_size; i++)
			{
				if (mfc_queue[i].tag == (value | 0x80))
				{
					// Unset stall bit
					mfc_queue[i].tag &= 0x7f;
				}
			}

			do_mfc(true);
		}

		return true;
	}

	case SPU_WrDec:
	{
		get_events(SPU_EVENT_TM); // Don't discard possibly occured old event
		ch_dec_start_timestamp = get_timebased_time();
		ch_dec_value = value;
		is_dec_frozen = false;

		if (interrupts_enabled && ch_events.load().mask & SPU_EVENT_TM)
		{
			// The underflow moved: rearm the timer that raises the interrupt
			arm_dec_interrupt();
		}

		return true;
	}

	case SPU_WrEventMask:
	{
		get_events(value | static_cast<u32>(ch_events.load().mask));

		if (ch_events.atomic_op([&](ch_events_t& events)
		{
			events.mask = value;

			if (events.events & events.mask)
			{
				events.count = true;
				return true;
			}

			return !!events.count;
		}))
		{
			// Check interrupts in case count is 1
			if (check_mfc_interrupts(pc + 4))
			{
				spu_runtime::g_escape(this);
			}
		}

		return true;
	}

	case SPU_WrEventAck:
	{
		// "Collect" events before final acknowledgment
		get_events(value | static_cast<u32>(ch_events.load().mask));

		bool freeze_dec = false;

		const bool check_intr = ch_events.atomic_op([&](ch_events_t& events)
		{
			events.events &= ~value;

			freeze_dec = !!((value & SPU_EVENT_TM) & ~events.mask);

			if (events.events & events.mask)
			{
				events.count = true;
				return true;
			}

			return !!events.count;
		});

		if (!is_dec_frozen && freeze_dec)
		{
			// Save current time, this will be the reported value until the decrementer resumes
			ch_dec_value = read_dec().first;
			is_dec_frozen = true;
		}

		if (check_intr)
		{
			// Check interrupts in case count is 1
			if (check_mfc_interrupts(pc + 4))
			{
				spu_runtime::g_escape(this);
			}
		}

		return true;
	}

	case SPU_Set_Bkmk_Tag:
	case SPU_PM_Start_Ev:
	case SPU_PM_Stop_Ev:
	{
		return true;
	}
	}

	fmt::throw_exception("Unknown/illegal channel in WRCH (ch=%d [%s], value=0x%x)", ch, ch < 128 ? spu_ch_name[ch] : "???", value);
}

// Duration of the whole-group park in sys_spu_thread_receive_event.
atomic_t<u64> g_spu_group_susp_start{0};
atomic_t<u64> g_spu_group_susp_us{0};
atomic_t<u64> g_spu_group_susp_count{0};
atomic_t<u64> g_spu_group_susp_max{0};

extern void resume_spu_thread_group_from_waiting(spu_thread& spu, std::array<shared_ptr<named_thread<spu_thread>>, 8>& notify_spus)
{
	const auto group = spu.group;

	std::lock_guard lock(group->mutex);

	if (group->run_state == SPU_THREAD_GROUP_STATUS_WAITING)
	{
		group->run_state = SPU_THREAD_GROUP_STATUS_RUNNING;

		if (const u64 start = g_spu_group_susp_start; start)
		{
			const u64 freq = utils::get_tsc_freq();
			const u64 us = freq ? ((utils::get_tsc() - start) * 1000000ull) / freq : 0;

			g_spu_group_susp_us += us;
			g_spu_group_susp_count++;
			g_spu_group_susp_max.fetch_op([us](u64& v) { if (us > v) { v = us; return true; } return false; });
			g_spu_group_susp_start = 0;
		}
	}
	else if (group->run_state == SPU_THREAD_GROUP_STATUS_WAITING_AND_SUSPENDED)
	{
		group->run_state = SPU_THREAD_GROUP_STATUS_SUSPENDED;
		spu.state += cpu_flag::signal;
		ensure(spu.state & cpu_flag::suspend);
		return;
	}

	for (auto& thread : group->threads)
	{
		if (thread)
		{
			if (thread.get() == &spu)
			{
				constexpr auto flags = cpu_flag::suspend + cpu_flag::signal;
				ensure(((thread->state ^= flags) & flags) == cpu_flag::signal);
			}
			else
			{
				thread->state -= cpu_flag::suspend;
			}

			notify_spus[group->threads_map[thread->index]] = thread;
		}
	}
}

bool spu_thread::stop_and_signal(u32 code)
{
	auto set_status_npc = [&]()
	{
		status_npc.atomic_op([&](status_npc_sync_var& state)
		{
			state.status = (state.status & 0xffff) | (code << 16);
			state.status |= SPU_STATUS_STOPPED_BY_STOP;
			state.status &= ~SPU_STATUS_RUNNING;
			state.npc = (pc + 4) | +interrupts_enabled;
		});
	};

	if (get_type() >= spu_type::raw)
	{
		spu_log.warning("stop_and_signal(code=0x%x)", code);

		// Save next PC and current SPU Interrupt Status
		state += cpu_flag::stop + cpu_flag::wait + cpu_flag::ret;
		set_status_npc();

		status_npc.notify_all();

		int_ctrl[2].set(SPU_INT2_STAT_SPU_STOP_AND_SIGNAL_INT);
		check_state();
		return true;
	}

	auto get_queue = [this](u32 spuq) -> const shared_ptr<lv2_event_queue>&
	{
		for (auto& v : this->spuq)
		{
			if (spuq == v.first)
			{
				if (lv2_obj::check(v.second))
				{
					return v.second;
				}
			}
		}

		static const shared_ptr<lv2_event_queue> empty;
		return empty;
	};

	switch (code)
	{
	case 0x001:
	{
		state += cpu_flag::wait;
		std::this_thread::sleep_for(1ms); // hack
		check_state();
		return true;
	}

	case 0x002:
	{
		state += cpu_flag::ret;
		return true;
	}

	case SYS_SPU_THREAD_STOP_RECEIVE_EVENT:
	{
		/* ===== sys_spu_thread_receive_event ===== */

		u32 spuq = 0;

		if (!ch_out_mbox.try_read(spuq))
		{
			fmt::throw_exception("sys_spu_thread_receive_event(): Out_MBox is empty");
		}

		if (u32 count = ch_in_mbox.get_count())
		{
			spu_log.error("sys_spu_thread_receive_event(): In_MBox is not empty (%d)", count);
			return ch_in_mbox.set_values(1, CELL_EBUSY), true;
		}

		struct clear_mbox
		{
			spu_thread& _this;

			~clear_mbox() noexcept
			{
				if (cpu_flag::again - _this.state)
				{
					u32 val = 0;
					_this.ch_out_mbox.try_pop(val);
				}
			}
		} clear{*this};

		spu_log.trace("sys_spu_thread_receive_event(spuq=0x%x)", spuq);

		if (!group->has_scheduler_context /*|| group->type & 0xf00*/)
		{
			spu_log.error("sys_spu_thread_receive_event(): Incompatible group type = 0x%x", group->type);
			return ch_in_mbox.set_values(1, CELL_EINVAL), true;
		}

		lv2_obj::prepare_for_sleep(*this);

		spu_function_logger logger(*this, "sys_spu_thread_receive_event");

		shared_ptr<lv2_event_queue> queue;

		while (true)
		{
			// Check group status (by actually checking thread status), wait if necessary
			while (true)
			{
				const auto old = +state;

				if (is_stopped(old))
				{
					state += cpu_flag::again;
					return false;
				}

				if (!is_paused(old))
				{
					// The group is not suspended (anymore)
					break;
				}

				thread_ctrl::wait_on(state, old);
			}

			reader_lock{group->mutex}, queue = get_queue(spuq);

			if (!queue)
			{
				return ch_in_mbox.set_values(1, CELL_EINVAL), true;
			}

			// Lock queue's mutex first, then group's mutex
			std::scoped_lock lock(queue->mutex, group->mutex);

			if (is_stopped())
			{
				state += cpu_flag::again;
				return false;
			}

			if (Emu.IsStarting())
			{
				// Deregister lv2_obj::g_to_sleep entry (savestates related)
				lv2_obj::sleep(*this);
			}

			if (group->run_state >= SPU_THREAD_GROUP_STATUS_WAITING && group->run_state <= SPU_THREAD_GROUP_STATUS_WAITING_AND_SUSPENDED)
			{
				// Try again
				ensure(state & cpu_flag::suspend);
				continue;
			}

			if (queue != get_queue(spuq))
			{
				// Try again
				continue;
			}

			if (!queue->exists)
			{
				return ch_in_mbox.set_values(1, CELL_EINVAL), true;
			}

			if (queue->events.empty())
			{
				lv2_obj::emplace(queue->sq, this);
				group->run_state = SPU_THREAD_GROUP_STATUS_WAITING;
				group->waiter_spu_index = index;

				// How long the group stays parked here.
				//
				// This suspends the WHOLE group untimed until someone sends the event, and if the
				// SPU being parked holds a guest lock, nothing can take that lock until then.
				// Profiling shows group suspension appears only during slow frames (0.10-1.00
				// suspended, against 0.00 overall) while main_thread spends 72% of such a frame
				// spinning in cellSyncMutexTryLock -- so the duration of this park is the thing
				// worth knowing.
				g_spu_group_susp_start = utils::get_tsc();

				for (auto& thread : group->threads)
				{
					if (thread)
					{
						thread->state += cpu_flag::suspend;
					}
				}

				// Wait
				break;
			}
			else
			{
				// Return the event immediately
				const auto event = queue->events.front();
				const auto data1 = static_cast<u32>(std::get<1>(event));
				const auto data2 = static_cast<u32>(std::get<2>(event));
				const auto data3 = static_cast<u32>(std::get<3>(event));
				ch_in_mbox.set_values(4, CELL_OK, data1, data2, data3);
				queue->events.pop_front();
				return true;
			}
		}

		lv2_obj::notify_all();

		while (auto old = +state)
		{
			if (old & cpu_flag::signal && state.test_and_reset(cpu_flag::signal))
			{
				break;
			}

			if (is_stopped(old))
			{
				std::lock_guard qlock(queue->mutex);

				old = state.fetch_sub(cpu_flag::signal);

				if (old & cpu_flag::signal)
				{
					break;
				}

				state += cpu_flag::again;
				return false;
			}

			thread_ctrl::wait_on(state, old);
		}

		wakeup_delay();
		return true;
	}

	case SYS_SPU_THREAD_STOP_TRY_RECEIVE_EVENT:
	{
		/* ===== sys_spu_thread_tryreceive_event ===== */

		u32 spuq = 0;

		if (!ch_out_mbox.try_pop(spuq))
		{
			fmt::throw_exception("sys_spu_thread_tryreceive_event(): Out_MBox is empty");
		}

		if (u32 count = ch_in_mbox.get_count())
		{
			spu_log.error("sys_spu_thread_tryreceive_event(): In_MBox is not empty (%d)", count);
			return ch_in_mbox.set_values(1, CELL_EBUSY), true;
		}

		spu_log.trace("sys_spu_thread_tryreceive_event(spuq=0x%x)", spuq);

		shared_ptr<lv2_event_queue> queue;

		reader_lock{group->mutex}, queue = get_queue(spuq);

		std::unique_lock<shared_mutex> qlock, group_lock;

		while (true)
		{
			if (!queue)
			{
				return ch_in_mbox.set_values(1, CELL_EINVAL), true;
			}

			// Lock queue's mutex first, then group's mutex
			qlock = std::unique_lock{queue->mutex};
			group_lock = std::unique_lock{group->mutex};

			if (const auto& queue0 = get_queue(spuq); queue != queue0)
			{
				// Keep atleast one reference of the pointer so mutex unlock can work
				const auto old_ref = std::exchange(queue, queue0);
				group_lock.unlock();
				qlock.unlock();
			}
			else
			{
				break;
			}
		}

		if (!queue->exists)
		{
			return ch_in_mbox.set_values(1, CELL_EINVAL), true;
		}

		if (queue->events.empty())
		{
			return ch_in_mbox.set_values(1, CELL_EBUSY), true;
		}

		const auto event = queue->events.front();
		const auto data1 = static_cast<u32>(std::get<1>(event));
		const auto data2 = static_cast<u32>(std::get<2>(event));
		const auto data3 = static_cast<u32>(std::get<3>(event));
		ch_in_mbox.set_values(4, CELL_OK, data1, data2, data3);
		queue->events.pop_front();
		return true;
	}

	case SYS_SPU_THREAD_STOP_SWITCH_SYSTEM_MODULE:
	{
		fmt::throw_exception("SYS_SPU_THREAD_STOP_SWITCH_SYSTEM_MODULE (op=0x%x, Out_MBox=%s)", code, _ref<u32>(pc), ch_out_mbox);
		return true;
	}

	case SYS_SPU_THREAD_STOP_YIELD:
	{
		// SPU thread group yield (TODO)
		if (ch_out_mbox.get_count())
		{
			fmt::throw_exception("STOP code 0x100: Out_MBox is not empty");
		}

		atomic_fence_seq_cst();
		return true;
	}

	case SYS_SPU_THREAD_STOP_GROUP_EXIT:
	{
		/* ===== sys_spu_thread_group_exit ===== */

		state += cpu_flag::wait;

		u32 value = 0;

		if (!ch_out_mbox.try_pop(value))
		{
			fmt::throw_exception("sys_spu_thread_group_exit(): Out_MBox is empty");
		}

		spu_log.trace("sys_spu_thread_group_exit(status=0x%x)", value);

		spu_function_logger logger(*this, "sys_spu_thread_group_exit");

		while (true)
		{
			// Check group status (by actually checking thread status), wait if necessary
			while (true)
			{
				const auto old = +state;

				if (is_stopped(old))
				{
					ch_out_mbox.set_value(value);
					state += cpu_flag::again;
					return false;
				}

				if (!is_paused(old))
				{
					// The group is not suspended (anymore)
					break;
				}

				thread_ctrl::wait_on(state, old);
			}

			std::lock_guard lock(group->mutex);

			if (auto _state = +group->run_state;
				_state >= SPU_THREAD_GROUP_STATUS_WAITING && _state <= SPU_THREAD_GROUP_STATUS_WAITING_AND_SUSPENDED)
			{
				// We can't exit while we are waiting on an SPU event
				continue;
			}

			if (std::exchange(group->set_terminate, true))
			{
				// Whoever terminated first decides the error status + cause
				return true;
			}

			for (auto& thread : group->threads)
			{
				if (thread)
				{
					thread->state.fetch_op([](bs_t<cpu_flag>& flags)
					{
						if (flags & cpu_flag::stop)
						{
							// In case the thread raised the ret flag itself at some point do not raise it again
							return false;
						}

						flags += cpu_flag::stop + cpu_flag::ret;
						return true;
					});
				}
			}

			group->exit_status = value;
			group->join_state = SYS_SPU_THREAD_GROUP_JOIN_GROUP_EXIT;
			set_status_npc();
			break;
		}

		u32 prev_resv = 0;
		u64 prev_rtime = 0;

		for (auto& thread : group->threads)
		{
			if (thread)
			{
				// Notify threads, guess which threads need a notification by checking cpu_flag::ret (redundant notification can only occur if thread has called an exit syscall itself as well)
				if (thread.get() != this && thread->state & cpu_flag::ret)
				{
					thread_ctrl::notify(*thread);

					if (u32 resv = atomic_storage<u32>::load(thread->raddr))
					{
						if (prev_resv && (prev_resv != resv || thread->rtime != prev_rtime))
						{
							// Batch reservation notifications if possible
							vm::reservation_notifier_notify(prev_resv, thread->rtime);
						}

						prev_resv = resv;
						prev_rtime = thread->rtime;
					}
				}
			}
		}

		if (prev_resv)
		{
			vm::reservation_notifier_notify(prev_resv, prev_rtime);
		}

		check_state();
		return true;
	}

	case SYS_SPU_THREAD_STOP_THREAD_EXIT:
	{
		/* ===== sys_spu_thread_exit ===== */

		state += cpu_flag::wait;

		u32 value;

		if (!ch_out_mbox.try_pop(value))
		{
			fmt::throw_exception("sys_spu_thread_exit(): Out_MBox is empty");
		}

		spu_function_logger logger(*this, "sys_spu_thread_exit");

		spu_log.trace("sys_spu_thread_exit(status=0x%x)", value);
		last_exit_status.release(value);
		set_status_npc();
		state += cpu_flag::stop + cpu_flag::ret;
		check_state();
		return true;
	}
	}

	fmt::throw_exception("Unknown STOP code: 0x%x (op=0x%x, Out_MBox=%s)", code, _ref<u32>(pc), ch_out_mbox);
}

void spu_thread::halt()
{
	spu_log.trace("halt()");

	if (get_type() >= spu_type::raw)
	{
		state += cpu_flag::stop + cpu_flag::wait;

		status_npc.atomic_op([this](status_npc_sync_var& state)
		{
			state.status |= SPU_STATUS_STOPPED_BY_HALT;
			state.status &= ~SPU_STATUS_RUNNING;
			state.npc = pc | +interrupts_enabled;
		});

		status_npc.notify_one();

		int_ctrl[2].set(SPU_INT2_STAT_SPU_HALT_OR_STEP_INT);

		spu_runtime::g_escape(this);
	}

	// Once per pc, for the same reason as UNK above: a halted SPURS kernel is re-entered and
	// re-halts forever, and the two together wrote 600MB in a minute on Eternal Sonata.
	{
		static shared_mutex s_mutex;
		static std::set<u32> s_seen;

		bool first = false;

		{
			std::lock_guard lock(s_mutex);
			first = s_seen.insert(pc).second;
		}

		if (first)
		{
			spu_log.fatal("Halt at 0x%05x -- the guest executed a HALT instruction, which is its"
				" own assertion firing. Further halts here will not be reported.", pc);
		}
	}

	spu_runtime::g_escape(this);
}

void spu_thread::fast_call(u32 ls_addr)
{
	// LS:0x0: this is originally the entry point of the interrupt handler, but interrupts are not implemented
	_ref<u32>(0) = 0x00000002; // STOP 2
	note_ls_write(0, 4);

	auto old_pc = pc;
	auto old_lr = gpr[0]._u32[3];
	auto old_stack = gpr[1]._u32[3]; // only saved and restored (may be wrong)

	pc = ls_addr;
	gpr[0]._u32[3] = 0x0;

	cpu_task();

	state -= cpu_flag::ret;

	pc = old_pc;
	gpr[0]._u32[3] = old_lr;
	gpr[1]._u32[3] = old_stack;
}

spu_exec_object spu_thread::capture_memory_as_elf(std::span<spu_memory_segment_dump_data> segs, u32 pc_hint)
{
	spu_exec_object spu_exec;
	spu_exec.set_error(elf_error::ok);

	std::vector<u8> all_data(SPU_LS_SIZE);

	for (auto& seg : segs)
	{
		std::vector<uchar> data(seg.segment_size);

		if (auto [vm_addr, ok] = vm::try_get_addr(seg.src_addr); ok)
		{
			if (!vm::try_access(vm_addr, data.data(), seg.segment_size, false))
			{
				spu_log.error("capture_memory_as_elf(): Failed to read {0x%x..0x%x}, aborting capture.", +vm_addr, vm_addr + seg.segment_size - 1);
				spu_exec.set_error(elf_error::stream_data);
				return spu_exec;
			}
		}
		else
		{
			std::memcpy(data.data(), seg.src_addr, data.size());
		}

		std::memcpy(all_data.data() + seg.ls_addr, data.data(), data.size());

		auto& prog = spu_exec.progs.emplace_back(SYS_SPU_SEGMENT_TYPE_COPY, seg.flags & 0x7, seg.ls_addr, seg.segment_size, 8, std::move(data));

		prog.p_paddr = prog.p_vaddr;

		spu_log.success("Segment: p_type=0x%x, p_vaddr=0x%x, p_filesz=0x%x, p_memsz=0x%x", prog.p_type, prog.p_vaddr, prog.p_filesz, prog.p_memsz);
	}


	u32 pc0 = pc_hint;

	if (pc_hint != umax)
	{
		for (pc0 = pc_hint; pc0; pc0 -= 4)
		{
			const u32 op = read_from_ptr<be_t<u32>>(all_data, pc0 - 4);

			// Try to find function entry (if they are placed sequentially search for BI $LR of previous function)
			if (!op || op == 0x35000000u || g_spu_itype.decode(op) == spu_itype::UNK)
			{
				if (is_exec_code(pc0, { all_data.data(), SPU_LS_SIZE }))
					break;
			}
		}
	}
	else
	{
		for (pc0 = 0; pc0 < SPU_LS_SIZE; pc0 += 4)
		{
			// Try to find a function entry (very basic)
			if (is_exec_code(pc0, { all_data.data(), SPU_LS_SIZE }))
				break;
		}
	}

	spu_exec.header.e_entry = pc0;

	return spu_exec;
}

bool spu_thread::capture_state()
{
	ensure(state & cpu_flag::wait);

	// Save data as an executable segment, even the SPU stack
	// In the past, an optimization was made here to save only non-zero chunks of data
	// But Ghidra didn't like accessing memory out of chunks (pretty common)
	// So it has been reverted
	spu_memory_segment_dump_data single_seg{.ls_addr = 0, .src_addr = ls, .segment_size = SPU_LS_SIZE};
	spu_exec_object spu_exec = capture_memory_as_elf({&single_seg, 1}, pc);

	std::string name;

	if (get_type() == spu_type::threaded)
	{
		name = *spu_tname.load();

		if (name.empty())
		{
			// TODO: Maybe add thread group name here
			fmt::append(name, "SPU.0x%07x", lv2_id);
		}
	}
	else
	{
		fmt::append(name, "RawSPU.%u", lv2_id);
	}

	name = vfs::escape(name, true);
	std::replace(name.begin(), name.end(), ' ', '_');

	auto get_filename = [&]() -> std::string
	{
		return fs::get_cache_dir() + "spu_progs/" + Emu.GetTitleID() + "_" + vfs::escape(name, true) + '_' + date_time::current_time_narrow() + "_capture.elf";
	};

	auto elf_path = get_filename();

	if (fs::exists(elf_path))
	{
		// Wait 1 second so current_time_narrow() will return a different string
		std::this_thread::sleep_for(1s);

		if (elf_path = get_filename(); fs::exists(elf_path))
		{
			spu_log.error("Failed to create '%s' (error=%s)", elf_path, fs::g_tls_error);
			return false;
		}
	}

	fs::file temp(elf_path, fs::rewrite);

	if (!temp)
	{
		spu_log.error("Failed to create file '%s' (error=%s)", elf_path, fs::g_tls_error);
		return false;
	}

	auto data = spu_exec.save();

	if (temp.write(data.data(), data.size()) != data.size())
	{
		spu_log.error("Failed to write file '%s' (error=%s)", elf_path, fs::g_tls_error);
		return false;
	}

	spu_log.success("SPU Local Storage image saved to '%s'", elf_path);

	if (g_cfg.core.spu_decoder == spu_decoder_type::asmjit || g_cfg.core.spu_decoder == spu_decoder_type::llvm)
	{
		return true;
	}

	auto& rewind = rewind_captures[current_rewind_capture_idx++ % rewind_captures.size()];

	if (rewind)
	{
		spu_log.error("Due to resource limits the 16th SPU rewind capture is being overwritten with a new one. (free the most recent by loading it)");
		rewind.reset();
	}

	rewind = std::make_shared<utils::serial>();
	(*rewind)(std::span(spu_exec.progs[0].bin.data(), spu_exec.progs[0].bin.size())); // span serialization doesn't remember size which is what we need
	serialize_common(*rewind);

	// TODO: Save and restore decrementer state properly

	spu_log.success("SPU rewind image has been saved in memory. (%d free slots left)", std::count_if(rewind_captures.begin(), rewind_captures.end(), FN(!x.operator bool())));
	return true;
}

bool spu_thread::try_load_debug_capture()
{
	if (cpu_flag::wait - state)
	{
		return false;
	}

	auto rewind = std::move(rewind_captures[(current_rewind_capture_idx - 1) % rewind_captures.size()]);

	if (!rewind)
	{
		return false;
	}

	rewind->set_reading_state();
	(*rewind)(std::span(ls, SPU_LS_SIZE)); // span serialization doesn't remember size which is what we need
	note_ls_reset();
	serialize_common(*rewind);
	current_rewind_capture_idx--;

	spu_log.success("Last SPU rewind image has been loaded.");
	return true;
}

void spu_thread::wakeup_delay(u32 div) const
{
	if (g_cfg.core.spu_wakeup_delay_mask & (1u << index))
		thread_ctrl::wait_for_accurate(utils::aligned_div(+g_cfg.core.spu_wakeup_delay, div));
}

spu_function_logger::spu_function_logger(spu_thread& spu, const char* func) noexcept
	: spu(spu)
{
	spu.current_func = func;
	spu.start_time = get_system_time();
}

spu_thread::thread_name_t::operator std::string() const
{
	std::string full_name = fmt::format("%s[0x%07x]", [](spu_type type) -> std::string_view
	{
		switch (type)
		{
		case spu_type::threaded: return "SPU"sv;
		case spu_type::raw: return "RawSPU"sv;
		case spu_type::isolated: return "Iso"sv;
		default: fmt::throw_exception("Unreachable");
		}
	}(_this->get_type()), _this->lv2_id);

	if (const std::string name = *_this->spu_tname.load(); !name.empty())
	{
		fmt::append(full_name, " %s", name);
	}

	return full_name;
}

spu_thread::spu_prio_t spu_thread::priority_t::load() const
{
	if (_this->get_type() != spu_type::threaded || !_this->group->has_scheduler_context)
	{
		spu_thread::spu_prio_t prio{};
		prio.prio = s32{smax};
		return prio;
	}

	return _this->group->prio;
}

s64 spu_channel::pop_wait(cpu_thread& spu, bool pop)
{
	u64 old = data.fetch_op([&](u64& data)
	{
		if (data & bit_count) [[likely]]
		{
			if (pop)
			{
				data = 0;
				return true;
			}

			return false;
		}

		data = (pop ? bit_occupy : 0) | bit_wait;

		if (pop)
		{
			jostling_value.release(bit_occupy);
		}

		return true;
	}).first;

	if (old & bit_count)
	{
		return static_cast<u32>(old);
	}

	for (int i = 0; i < 10; i++)
	{
		busy_wait();

		if (!(data & bit_wait))
		{
			return static_cast<u32>(pop ? jostling_value.exchange(0) : +data);
		}
	}

	lv2_obj::notify_all();

	old = (pop ? bit_occupy : 0) | bit_wait;

	while (true)
	{
		const usz is_le = std::endian::native == std::endian::little ? 1 : 0;
		thread_ctrl::wait_on(utils::bless<atomic_t<u32>>(&data)[is_le], read_from_ptr_unsafe<u32>(reinterpret_cast<char*>(&old), is_le * 4));

		old = data;

		if (!(old & bit_wait))
		{
			return static_cast<u32>(pop ? jostling_value.exchange(0) : +data);
		}

		if (spu.is_stopped())
		{
			// Abort waiting and test if a value has been received
			if (pop)
			{
				if (u64 v = jostling_value.exchange(0); !(v & bit_occupy))
				{
					while (data & bit_wait)
					{
						// Wait until notifying thread finishes operation
						busy_wait(500);
					}

					return static_cast<u32>(v);
				}

				ensure(data.fetch_and(~(bit_wait | bit_occupy)) & bit_wait);
			}
			else
			{
				data.bit_test_reset(off_wait);
			}

			return -1;
		}
	}
}

// Waiting for channel push state availability, actually pushing if specified
bool spu_channel::push_wait(cpu_thread& spu, u32 value, bool push)
{
	u64 state{};
	data.fetch_op([&](u64& data)
	{
		if (data & bit_count) [[unlikely]]
		{
			jostling_value.release(push ? value : static_cast<u32>(data));
			data |= (push ? bit_occupy : 0) | bit_wait;
		}
		else if (push)
		{
			data = bit_count | value;
		}
		else
		{
			state = data;
			return false;
		}

		state = data;
		return true;
	});

	for (int i = 0; i < 10; i++)
	{
		if (!(state & bit_wait))
		{
			return true;
		}

		busy_wait();
		state = data;
	}

	while (true)
	{
		if (!(state & bit_wait))
		{
			return true;
		}

		if (spu.is_stopped())
		{
			return !data.bit_test_reset(off_wait);
		}

		const usz is_le = std::endian::native == std::endian::little ? 1 : 0;
		thread_ctrl::wait_on(utils::bless<atomic_t<u32>>(&data)[is_le], u32(state >> 32));
		state = data;
	}
}

std::pair<u32, u32> spu_channel_4_t::pop_wait(cpu_thread& spu, bool pop_value)
{
	auto old = values.fetch_op([&](sync_var_t& data)
	{
		if (data.count != 0)
		{
			if (!pop_value)
			{
				return;
			}

			data.waiting = 0;
			data.count--;

			data.value0 = data.value1;
			data.value1 = data.value2;
			data.value2 = this->value3;
		}
		else
		{
			data.waiting = (pop_value ? bit_occupy : 0) | bit_wait;
			jostling_value.release(pop_value ? jostling_flag : 0);
		}
	});

	if (old.count)
	{
		return {old.count, old.value0};
	}

	old.waiting = (pop_value ? bit_occupy : 0) | bit_wait;

	for (int i = 0; i < 10; i++)
	{
		busy_wait();

		if (!atomic_storage<u8>::load(values.raw().waiting))
		{
			return {1, static_cast<u32>(pop_value ? jostling_value.exchange(0) : 0)};
		}
	}

	while (true)
	{
		thread_ctrl::wait_on(utils::bless<atomic_t<u32>>(&values)[0], u32(u64(std::bit_cast<u128>(old))));
		old = values;

		if (~old.waiting & bit_wait)
		{
			// Count of 1 because a value has been inserted and popped in the same step.
			return {1, static_cast<u32>(pop_value ? jostling_value.exchange(0) : 0)};
		}

		if (spu.is_stopped())
		{
			if (pop_value)
			{
				// Abort waiting and test if a value has been received
				if (u64 v = jostling_value.exchange(0); !(v & jostling_flag))
				{
					return {1, static_cast<u32>(v)};
				}
			}

			if (~atomic_storage<u8>::exchange(values.raw().waiting, 0) & bit_wait)
			{
				// Count of 1 because a value has been inserted and popped in the same step.
				return {1, static_cast<u32>(pop_value ? jostling_value.exchange(0) : 0)};
			}

			return {};
		}
	}
}

spu_channel_op_state spu_channel_4_t::push(u32 value, bool postpone_notify)
{
	while (true)
	{
		value3.release(value);
		const auto [old, pushed_to_data] = values.fetch_op([&](sync_var_t& data)
		{
			if (data.waiting & bit_occupy)
			{
				return false;
			}

			switch (data.count++)
			{
			case 0: data.value0 = value; break;
			case 1: data.value1 = value; break;
			case 2: data.value2 = value; break;
			default:
			{
				data.count = 4;
				data.value3_inval++; // Ensure the SPU reads the most recent value3 write in try_pop by re-loading
				break;
			}
			}

			return true;
		});

		if (!pushed_to_data)
		{
			// Insert the pending value in special storage for waiting SPUs, leave no time in which the channel has data
			if (!jostling_value.compare_and_swap_test(jostling_flag, value))
			{
				// Other thread has inserted a value through jostling_value, retry
				continue;
			}
		}

		if (old.waiting & bit_wait)
		{
			// Turn off waiting bit manually (must succeed because waiting bit can only be resetted by the thread pushing to jostling_value)
			if (~atomic_storage<u8>::exchange(values.raw().waiting, 0) & bit_wait)
			{
				// Could be fatal or at emulation stopping, to be checked by the caller
				return { old.count, old.count, false, false };
			}

			if (!postpone_notify)
			{
				utils::bless<atomic_t<u32>>(&values)[0].notify_one();
			}
		}

		return { old.count, std::min<u8>(static_cast<u8>(old.count + 1), 4), !!(old.waiting & bit_wait), true };
	}
}

template <>
void fmt_class_string<spu_channel>::format(std::string& out, u64 arg)
{
	const auto& ch = get_object(arg);

	u32 data = 0;

	if (ch.try_read(data))
	{
		fmt::append(out, "0x%08x", data);
	}
	else
	{
		out += "empty";
	}
}

template <>
void fmt_class_string<spu_channel_4_t>::format(std::string& out, u64 arg)
{
	const auto& ch = get_object(arg);

	u32 vals[4]{};
	const uint count = ch.try_read(vals);

	if (count == 0u)
	{
		out += "empty\n\n";
		return;
	}

	fmt::append(out, "data:");

	if (count > 1u)
	{
		out += '\n';
	}
	else
	{
		out += ' ';
	}

	out += "{ ";

	for (u32 i = 0; i < count;)
	{
		fmt::append(out, "0x%x", vals[i]);

		if (++i != count)
		{
			out += ", ";
		}
	}

	out += " }\n";

	if (count <= 1u)
	{
		// Keep the amount of lines consistent
		out += '\n';
	}
}

DECLARE(spu_thread::g_raw_spu_ctr){};
DECLARE(spu_thread::g_raw_spu_id){};
DECLARE(spu_thread::g_spu_work_count){};
DECLARE(spu_thread::g_spu_waiters_by_value){};

// The Last of Us: restart a job list the game is waiting on when nothing else will.
//
// Naughty Dog's SPURS policy module (one workload per job manager) takes jobs from a queue in main
// memory. The job manager object starts with the module's own address and size; word 2 is the
// current queue, 0x30 + 4 * queue that queue's entry array, and 0x40 + 16 * queue its counters:
// halfword 0 is the end of what the PPU has published, halfword 1 the next entry to claim,
// halfwords 2..7 the job each SPU is running (0xffff none). An entry is 8 bytes; the halfword at +2
// says what it is (0 empty, 1 job, 2 wait until the counter at the address in the second word
// reaches 0, 3 skip, 4 switch queue). A wait's counter is {u16 count, u8 workload, u8 ready}.
//
// The module goes idle when it reaches an empty entry or an unfinished wait: it swaps its workload's
// SPURS ready count to 0, claims once more, and puts the count back only if that finds work. What
// restarts it is the job that takes a wait's counter to 0, which swaps the named workload's ready
// count to the counter's ready value. Appending an entry wakes nobody, and while the main thread
// waits on a list it only spins on the cursor (0xe51058 in 1.11).
//
// On phones the module can run into the part of a list the main thread has not written yet, go
// idle there, and miss the restart: the list then holds work (a job, or a wait whose counter is
// already 0) with its ready count at 0, no SPU in it and no signal pending, and the main thread
// waits on it forever. Every such freeze a tester hit was job manager 3 (ARMSX3-88 to 102.log); one
// came 3 h into a session on the build that restarts them, and the list moved on 0.6 s later.
//
// So the VBlank thread looks for exactly that state, gated on what makes it unambiguous: a PPU thread
// spinning in the game's wait loop for this very job manager (its address and r7 as it last parked;
// the loop is found by its code, so a version without it gets nothing). The game only waits on a
// list it has built and started. Held for 500 ms, the workload gets its ready count back: the
// counter's ready value for a finished wait that names it, 8 otherwise. A list the game is still
// building is never touched; kicking one of those froze the game (ARMSX3-98.log).
//
// Uncharted 3 runs the same job manager. Its freeze (BCUS98233 1.19, ARMSX3-108.log, a minute into
// the first level) had the main thread parked at 0xd51e10 with writer_lock samples at +0x20, +0x30,
// +0x44 and +0x54 from there, the same offsets as The Last of Us' 0xe51088 -> 0xe510a8/b8/cc/dc,
// while the SPURS kernels polled and the RSX sat idle with no work queued.
namespace
{
	struct alignas(16) nd_ready16
	{
		u8 count[16];
	};

	struct nd_resume_state
	{
		u32 spurs = 0;
		u32 jobman = 0;
		u32 cursor = 0;
		u32 entry = 0;
		u64 since = 0;
		u64 last_resume = 0;
		u32 resumes = 0;
	};

	nd_resume_state s_nd_resume[16]{};
	u32 s_nd_resume_logs = 0;

	bool nd_readable(u32 addr, u32 size)
	{
		return addr && vm::check_addr(addr, vm::page_readable, size);
	}

	// The main thread's wait for a job list: reload the job manager into r7, then spin while the
	// smallest of the claim cursor and the SPU markers is below the target (1.11: 0xe51058..0xe510e4).
	constexpr u32 c_nd_wait_loop[] =
	{
		0x7ffffb78, // mr r31,r31
		0x80ff0000, // lwz r7,0(r31)
		0x7d233a14, // add r9,r3,r7
		0x39290040, // addi r9,r9,0x40
		0x79290020, // clrldi r9,r9,32
		0xa0090002, // lhz r0,2(r9)
		0x7c2004ac, // lwsync
		0x5400043e, // clrlwi r0,r0,16
		0xa1690004, // lhz r11,4(r9)
		0x7f8b0040, // cmplw cr7,r11,r0
	};

	constexpr u32 c_nd_wait_loop_size = 0x8c;

	u32 s_nd_wait_loop = 0;
	u64 s_nd_wait_loop_scanned = 0;

	bool nd_is_wait_loop(u32 addr)
	{
		if (!nd_readable(addr, sizeof(c_nd_wait_loop)))
		{
			return false;
		}

		for (u32 i = 0; i < std::size(c_nd_wait_loop); i++)
		{
			if (vm::read32(addr + i * 4) != c_nd_wait_loop[i])
			{
				return false;
			}
		}

		return true;
	}

	// Where the wait loop is, or 0. Searched in the executable once, again at most every 30 s while missing.
	u32 nd_wait_loop(u64 now)
	{
		if (s_nd_wait_loop && nd_is_wait_loop(s_nd_wait_loop))
		{
			return s_nd_wait_loop;
		}

		s_nd_wait_loop = 0;

		if (s_nd_wait_loop_scanned && now - s_nd_wait_loop_scanned < 30'000'000)
		{
			return 0;
		}

		s_nd_wait_loop_scanned = now;

		for (u32 page = 0x10000; page < 0x2000000 && !s_nd_wait_loop; page += 0x1000)
		{
			if (!nd_readable(page, 0x1000))
			{
				continue;
			}

			const auto words = vm::_ptr<const be_t<u32>>(page);

			for (u32 i = 0; i < 0x400; i++)
			{
				if (words[i] == c_nd_wait_loop[0] && nd_is_wait_loop(page + i * 4))
				{
					s_nd_wait_loop = page + i * 4;
					break;
				}
			}
		}

		static bool s_reported = false;

		if (s_nd_wait_loop)
		{
			spu_log.notice("Naughty Dog job manager resume: the main thread's wait loop is at 0x%x", s_nd_wait_loop);
		}
		else if (!s_reported)
		{
			s_reported = true;
			spu_log.warning("Naughty Dog job manager resume: the main thread's wait loop was not found, so nothing will be resumed");
		}

		return s_nd_wait_loop;
	}

	// The id of the PPU thread waiting on this job manager, or 0. Its address and r7 are the ones it
	// last parked with; it parks in the loop many times a second while SPUs are busy (writer_lock samples).
	u32 nd_waiter_of(u32 loop, u32 jm)
	{
		u32 waiter = 0;

		idm::select<named_thread<ppu_thread>>([&](u32 id, ppu_thread& ppu)
		{
			if (!waiter && ppu.cia - loop < c_nd_wait_loop_size && static_cast<u32>(ppu.gpr[7]) == jm)
			{
				waiter = id;
			}
		});

		return waiter;
	}

	bool nd_title()
	{
		static constexpr std::string_view ids[] =
		{
			// The Last of Us
			"BCUS98174", "BCES01584", "BCES01585", "BCJS37010", "BCAS20270", "NPUA80960", "NPEA00435", "NPHA80243", "NPJA00096",
			// Uncharted 3: Drake's Deception, Game of the Year edition and demo
			"BCUS98233", "BCES01175", "BCES01176", "BCJS37004", "BCAS25009", "BCUS99086", "BCES01670", "BCES01692", "BCAS25014", "NPUA70183",
		};

		const std::string& id = Emu.GetTitleID();
		return std::find(std::begin(ids), std::end(ids), id) != std::end(ids);
	}

	// Every SPURS instance an SPU thread is running the kernel for
	u32 nd_spurs_list(u32 (&out)[4])
	{
		u32 n = 0;

		idm::select<named_thread<spu_thread>>([&](u32, spu_thread& spu)
		{
			const u32 s = spu.spurs_addr;

			if (!s || s == 0u - 0x80 || n >= 4 || std::find(out, out + n, s) != out + n)
			{
				return;
			}

			out[n++] = s;
		});

		return n;
	}

	// The job manager a workload runs, or 0 when it is not one of these
	u32 nd_jobman_of(u32 spurs, u32 wid)
	{
		const u32 info = spurs + 0xb00 + wid * 0x20;

		if (!nd_readable(info, 0x20) || vm::read8(spurs + 0x80 + wid) != 2)
		{
			return 0;
		}

		const u32 pm = static_cast<u32>(vm::read64(info));
		const u32 jm = static_cast<u32>(vm::read64(info + 8)) & -16;

		if (!pm || !nd_readable(jm & -128, 128) || vm::read32(jm) != pm || vm::read32(jm + 4) != vm::read32(info + 0x10) || vm::read32(jm + 8) > 3)
		{
			return 0;
		}

		return jm;
	}
}

// Called by the VBlank thread; see the note above the namespace.
void spu_nd_job_manager_resume()
{
	static u64 s_next = 0;

	const u64 now = get_system_time();

	if (now < s_next)
	{
		return;
	}

	s_next = now + 100'000;

	if (!nd_title())
	{
		return;
	}

	if (!Emu.IsRunning())
	{
		// Nothing moves while the game is paused: start counting again afterwards
		for (auto& st : s_nd_resume)
		{
			st = {};
		}

		return;
	}

	const u32 loop = nd_wait_loop(now);

	u32 spurs_list[4]{};
	const u32 count = nd_spurs_list(spurs_list);

	for (u32 si = 0; si < count; si++)
	{
		const u32 spurs = spurs_list[si];

		if (!nd_readable(spurs, 0x80) || !nd_readable(spurs + 0xb00, 0x200))
		{
			continue;
		}

		for (u32 wid = 0; wid < 16; wid++)
		{
			auto& st = s_nd_resume[wid];
			const u32 jm = nd_jobman_of(spurs, wid);

			u32 cursor = 0;
			u32 entry = 0;
			u32 ready = 8;
			u32 waiter = 0;
			bool parked = false;

			if (jm && loop)
			{
				const u32 queue = vm::read32(jm + 8);
				const u32 arr = vm::read32(jm + 0x30 + queue * 4);
				const u32 ctr = jm + 0x40 + queue * 16;
				cursor = vm::read16(ctr + 2);

				bool busy = false;

				for (u32 i = 2; i < 8; i++)
				{
					busy |= vm::read16(ctr + i * 2) != 0xffff;
				}

				// No SPU in the workload, ready count 0, no signal pending
				const bool idle = !busy && vm::read8(spurs + wid) == 0 && (vm::read8(spurs + 0x20 + wid) & 0xf) == 0 &&
					!((+vm::read16(spurs + 0x70) >> (15 - wid)) & 1);

				const u32 ea = arr + cursor * 8;

				if (idle && nd_readable(ea, 8))
				{
					entry = vm::read32(ea + 4);

					switch (vm::read32(ea) & 0xffff)
					{
					case 1: // job
					case 3: // skip
					case 4: // switch queue
					{
						parked = true;
						break;
					}
					case 2: // wait, once its counter is done
					{
						if (nd_readable(entry, 4) && vm::read16(entry) == 0)
						{
							parked = true;

							if (vm::read8(entry + 2) == wid && vm::read8(entry + 3))
							{
								// What the counter's own decrement would have set
								ready = vm::read8(entry + 3);
							}
						}

						break;
					}
					default:
					{
						break;
					}
					}

					// Only a list the game is waiting on: it has been built and started
					if (parked)
					{
						waiter = nd_waiter_of(loop, jm);
						parked = waiter != 0;
					}
				}
			}

			if (!parked || st.spurs != spurs || st.jobman != jm || st.cursor != cursor || st.entry != entry)
			{
				if (st.resumes && s_nd_resume_logs < 64)
				{
					s_nd_resume_logs++;
					spu_log.success("Naughty Dog job manager 0x%x (wid %u) moved on from entry 0x%x, %u ms after it parked there (%u resume(s))",
						st.jobman, wid, st.cursor, (now - st.since) / 1000, st.resumes);
				}

				st = {};

				if (parked)
				{
					st.spurs = spurs;
					st.jobman = jm;
					st.cursor = cursor;
					st.entry = entry;
					st.since = now;
				}

				continue;
			}

			if (now - st.since < 500'000 || now - st.last_resume < 1'000'000 || st.resumes >= 5)
			{
				continue;
			}

			if (s_nd_resume_logs < 64)
			{
				s_nd_resume_logs++;
				spu_log.warning("Naughty Dog job manager 0x%x (wid %u) parked on entry 0x%x (0x%x) for %u ms with work there, while PPU 0x%x waits on it. Setting its ready count to %u.",
					jm, wid, cursor, entry, (now - st.since) / 1000, waiter, ready);
			}

			// Under the line's reservation, and only if nothing has set the count meanwhile
			const bool done = vm::reservation_op<true>(st, vm::_ptr_base<nd_ready16, u32>::make(spurs), [&](nd_ready16& r)
			{
				if (r.count[wid])
				{
					return false;
				}

				r.count[wid] = static_cast<u8>(ready);
				return true;
			});

			st.last_resume = now;
			st.resumes++;

			if (!done && s_nd_resume_logs < 64)
			{
				s_nd_resume_logs++;
				spu_log.warning("Naughty Dog job manager 0x%x (wid %u): the ready count changed before the resume, left as it is", jm, wid);
			}
		}
	}
}
