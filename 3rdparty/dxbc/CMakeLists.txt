# DXVK's DXBC -> SPIR-V translator, as packaged by github.com/PancakeTAS/dxbc (78ab59a8), zlib
# licence (LICENSE.md). Used to turn the compute shaders in the user's own Lossless.dll into
# SPIR-V on the device: Lossless Scaling 3.3 no longer ships ready-made SPIR-V, and LSFG 4 never
# did. Nothing from Lossless Scaling is in this directory.
#
# Altered from the original (marked "ARMSX3:" in the source):
#  - the D3D11 minimum-precision operand hint is decoded instead of dropped, and the ALU results
#    of min16float instructions are decorated RelaxedPrecision, so drivers that honour mediump
#    run the shaders at the half precision they were written for;
#  - util_small_vector.h: an lzcnt call made unambiguous;
#  - armsx3/: the exception boundary the core calls through.

file(GLOB ARMSX3_DXBC_SOURCES
	"${CMAKE_CURRENT_SOURCE_DIR}/src/dxbc/*.cpp"
	"${CMAKE_CURRENT_SOURCE_DIR}/src/spirv/*.cpp"
	"${CMAKE_CURRENT_SOURCE_DIR}/src/util/*.cpp")

add_library(armsx3_dxbc STATIC ${ARMSX3_DXBC_SOURCES} armsx3/dxbc_translate.cpp)
set_target_properties(armsx3_dxbc PROPERTIES
	CXX_STANDARD 20
	CXX_STANDARD_REQUIRED ON
	POSITION_INDEPENDENT_CODE ON
	CXX_VISIBILITY_PRESET hidden
	VISIBILITY_INLINES_HIDDEN ON)
target_include_directories(armsx3_dxbc SYSTEM PRIVATE
	include/dxbc include/spirv include/util include/dxvk)
# Nothing public: an include directory or definition propagated to rpcs3_emu would change the compile
# command of the SPU compiler's units, and with it the SPU cache key (android/spu_codegen_identity.py).
target_include_directories(armsx3_dxbc PRIVATE armsx3)
# The translator throws; the project builds with -fno-exceptions. armsx3/dxbc_translate.cpp
# catches everything, so nothing crosses into the core.
target_compile_options(armsx3_dxbc PRIVATE -fexceptions -w)
target_link_libraries(armsx3_dxbc PRIVATE 3rdparty::vulkan)
add_library(3rdparty::dxbc ALIAS armsx3_dxbc)
