# engine/native/CMakeLists.txt: the asom_engine shared library (C shim + JNI) over the pinned llama.cpp.
#
#   cmake -S engine/native -B <build> -DLLAMA_SRC_DIR=<fetched tree> [-DASOM_PROFILE=<profile>] [-DASOM_LLAMA_LOCK=engine/llama.lock]
#
# llama.cpp is NEVER committed: LLAMA_SRC_DIR comes from tools/engine/fetch_llama.py (see engine/README.md).
# Every build passes the mandatory no-network options of tools/engine/README.md. No profile enables CURL or OpenSSL.
#
# ASOM_PROFILE (auto-detected when empty; the build scripts pass it explicitly):
#   dl                    linux x86_64/aarch64, windows x64, android arm64-v8a/x86_64:
#                         BUILD_SHARED_LIBS=ON GGML_BACKEND_DL=ON GGML_CPU_ALL_VARIANTS=ON
#   windows-arm64         clang-cl ONLY: no DL, no ALL_VARIANTS, GGML_CPU_ARM_ARCH=armv8.2-a+dotprod (ERRATA ERR-ENG-1)
#   macos-arm64-metal     Metal ON, GGML_METAL_EMBED_LIBRARY=ON, no DL
#   macos-x86_64-avx2     Metal OFF, explicit SSE42/AVX/AVX2/BMI2/FMA/F16C, no DL
#   static                armeabi-v7a and the documented fallback baselines: no DL, everything inside asom_engine
#   static-x86-64-v2      fallback baseline for x86_64 when DL cannot be made green (ERRATA row)
#   static-armv8          fallback baseline for arm64 when DL cannot be made green (ERRATA row)
cmake_minimum_required(VERSION 3.22)
project(asom_engine LANGUAGES C CXX)

set(LLAMA_SRC_DIR "" CACHE PATH "Fetched llama.cpp tree (tools/engine/fetch_llama.py)")
set(ASOM_LLAMA_LOCK "${CMAKE_CURRENT_LIST_DIR}/../llama.lock" CACHE FILEPATH "engine/llama.lock")
set(ASOM_PROFILE "" CACHE STRING "Build profile, see the header of this file")
set(ASOM_JNI_SRC "${CMAKE_CURRENT_LIST_DIR}/../jni/asom_jni.c" CACHE FILEPATH "JNI binding source")

if(NOT LLAMA_SRC_DIR OR NOT EXISTS "${LLAMA_SRC_DIR}/CMakeLists.txt")
  message(FATAL_ERROR "LLAMA_SRC_DIR must point at a tree fetched by tools/engine/fetch_llama.py (got '${LLAMA_SRC_DIR}')")
endif()

# ---- the pin (for describe() and the manifest) -------------------------------------------------------
file(READ "${ASOM_LLAMA_LOCK}" _lock)
string(JSON ASOM_LLAMA_TAG GET "${_lock}" tag)
string(JSON ASOM_LLAMA_COMMIT GET "${_lock}" commit)
string(JSON ASOM_LLAMA_TREE GET "${_lock}" tree)

# ---- profile selection -------------------------------------------------------------------------------
set(_arch "${CMAKE_SYSTEM_PROCESSOR}")
if(APPLE AND CMAKE_OSX_ARCHITECTURES)
  set(_arch "${CMAKE_OSX_ARCHITECTURES}")
endif()
string(TOLOWER "${_arch}" _arch)
if(NOT ASOM_PROFILE)
  if(APPLE AND _arch MATCHES "arm64|aarch64")
    set(ASOM_PROFILE "macos-arm64-metal")
  elseif(APPLE)
    set(ASOM_PROFILE "macos-x86_64-avx2")
  elseif(WIN32 AND _arch MATCHES "arm64|aarch64")
    set(ASOM_PROFILE "windows-arm64")
  elseif(ANDROID AND ANDROID_ABI STREQUAL "armeabi-v7a")
    set(ASOM_PROFILE "static")
  else()
    set(ASOM_PROFILE "dl")
  endif()
endif()
message(STATUS "asom_engine: profile=${ASOM_PROFILE} arch=${_arch} llama=${ASOM_LLAMA_TAG}")

# ---- mandatory no-network floor (tools/engine/README.md) ---------------------------------------------
set(ASOM_OPTIONS "")
macro(asom_opt name type value)
  set(${name} ${value} CACHE ${type} "asom engine" FORCE)
  list(APPEND ASOM_OPTIONS "-D${name}=${value}")
endmacro()

asom_opt(LLAMA_BUILD_COMMON BOOL OFF)
asom_opt(LLAMA_BUILD_TESTS BOOL OFF)
asom_opt(LLAMA_BUILD_TOOLS BOOL OFF)
asom_opt(LLAMA_BUILD_EXAMPLES BOOL OFF)
asom_opt(LLAMA_BUILD_SERVER BOOL OFF)
asom_opt(LLAMA_BUILD_APP BOOL OFF)
asom_opt(LLAMA_BUILD_UI BOOL OFF)
asom_opt(LLAMA_USE_PREBUILT_UI BOOL OFF)
asom_opt(LLAMA_CONNECT BOOL OFF)
asom_opt(LLAMA_OPENSSL BOOL OFF)
asom_opt(LLAMA_TOOLS_INSTALL BOOL OFF)
asom_opt(GGML_NATIVE BOOL OFF)
# No libgomp / vcomp runtime dependency: the engine must run on a bare headless host (ERRATA ERR-ENG-3).
asom_opt(GGML_OPENMP BOOL OFF)

# ---- per-profile options -----------------------------------------------------------------------------
set(ASOM_BACKEND_DL OFF)
if(ASOM_PROFILE STREQUAL "dl")
  asom_opt(BUILD_SHARED_LIBS BOOL ON)
  asom_opt(GGML_BACKEND_DL BOOL ON)
  asom_opt(GGML_CPU_ALL_VARIANTS BOOL ON)
  set(ASOM_BACKEND_DL ON)
elseif(ASOM_PROFILE STREQUAL "windows-arm64")
  # At the pin the ARM ALL_VARIANTS branch FATALs on Windows ("Unsupported ARM target OS") and MSVC-on-ARM FATALs
  # without GGML_NATIVE, so: clang-cl, one fixed armv8.2-a+dotprod baseline, no DL. ERRATA ERR-ENG-1.
  if(NOT CMAKE_C_COMPILER_ID STREQUAL "Clang")
    message(FATAL_ERROR "windows-arm64 requires clang-cl (CMAKE_C_COMPILER_ID=Clang), got ${CMAKE_C_COMPILER_ID}")
  endif()
  asom_opt(BUILD_SHARED_LIBS BOOL ON)
  asom_opt(GGML_BACKEND_DL BOOL OFF)
  asom_opt(GGML_CPU_ARM_ARCH STRING "armv8.2-a+dotprod")
elseif(ASOM_PROFILE STREQUAL "macos-arm64-metal")
  asom_opt(BUILD_SHARED_LIBS BOOL ON)
  asom_opt(GGML_BACKEND_DL BOOL OFF)
  asom_opt(GGML_METAL BOOL ON)
  asom_opt(GGML_METAL_EMBED_LIBRARY BOOL ON)
elseif(ASOM_PROFILE STREQUAL "macos-x86_64-avx2")
  asom_opt(BUILD_SHARED_LIBS BOOL ON)
  asom_opt(GGML_BACKEND_DL BOOL OFF)
  asom_opt(GGML_METAL BOOL OFF)
  foreach(f SSE42 AVX AVX2 BMI2 FMA F16C)
    asom_opt(GGML_${f} BOOL ON)
  endforeach()
elseif(ASOM_PROFILE STREQUAL "static")
  asom_opt(BUILD_SHARED_LIBS BOOL OFF)
  asom_opt(GGML_BACKEND_DL BOOL OFF)
  if(ANDROID AND ANDROID_ABI STREQUAL "armeabi-v7a")
    # llamafile's sgemm.cpp uses vld1q_f16/vld1_f16, which armv7 NEON (no fp16 vector arithmetic) does not declare:
    # "use of undeclared identifier 'vld1q_f16'" at b12650. Off for this ABI only. ERRATA ERR-ENG-4.
    asom_opt(GGML_LLAMAFILE BOOL OFF)
  endif()
elseif(ASOM_PROFILE STREQUAL "static-x86-64-v2")
  asom_opt(BUILD_SHARED_LIBS BOOL OFF)
  asom_opt(GGML_BACKEND_DL BOOL OFF)
  foreach(f AVX AVX2 BMI2 FMA F16C)
    asom_opt(GGML_${f} BOOL OFF)
  endforeach()
  asom_opt(GGML_SSE42 BOOL ON)
elseif(ASOM_PROFILE STREQUAL "static-armv8")
  asom_opt(BUILD_SHARED_LIBS BOOL OFF)
  asom_opt(GGML_BACKEND_DL BOOL OFF)
  asom_opt(GGML_CPU_ARM_ARCH STRING "armv8-a")
else()
  message(FATAL_ERROR "unknown ASOM_PROFILE '${ASOM_PROFILE}'")
endif()

# ---- library resolution: every library finds its siblings next to itself -----------------------------
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_BUILD_WITH_INSTALL_RPATH ON)
if(APPLE)
  set(CMAKE_MACOSX_RPATH ON)
  set(CMAKE_INSTALL_NAME_DIR "@rpath")
  set(CMAKE_INSTALL_RPATH "@loader_path")
elseif(NOT WIN32)
  set(CMAKE_INSTALL_RPATH "$ORIGIN")
endif()
if(NOT ANDROID)
  # Desktop: everything lands in <build>/out, which engine/tools/make_manifest.py stages.
  # Android: the Android Gradle Plugin owns the output directories (it packages what is built there); keep them.
  set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/out")
  set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/out")
  set(CMAKE_ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/archive")
  foreach(cfg DEBUG RELEASE RELWITHDEBINFO MINSIZEREL)
    set(CMAKE_RUNTIME_OUTPUT_DIRECTORY_${cfg} "${CMAKE_BINARY_DIR}/out")
    set(CMAKE_LIBRARY_OUTPUT_DIRECTORY_${cfg} "${CMAKE_BINARY_DIR}/out")
  endforeach()
endif()

# ---- C++ runtime isolation, linux aarch64 ONLY (ERRATA ERR-ENG-15) -----------------------------------
# Skiko's libskiko-linux-arm64.so (the Compose for Desktop renderer) statically links an OLD libstdc++ (GCC 9.3) and EXPORTS it,
# including STB_GNU_UNIQUE std::locale::id objects. glibc binds GNU-unique symbols process-wide whatever the dlopen scope, so once
# Skiko is loaded FIRST (it is: Compose starts before the first model load) the system libstdc++.so.6 that libllama/ggml would
# load next merges its own std::num_put<char>::id etc. onto Skiko's objects, whose facet indices come from a different libstdc++:
# two facets share a slot and the first std::stringstream << int (llama_model::print_info) jumps into a codecvt vtable slot
# (SIGSEGV in std::__codecvt_utf8_utf16_base<char16_t>::do_unshift). Reproduced under qemu-aarch64 with the real Skiko 0.9.4.2.
# So on this target every engine library carries its OWN libstdc++/libgcc, made non-exported (--exclude-libs), and takes no part
# in the process-wide unique-symbol table. -DASOM_CXX_ISOLATE=OFF (or env ASOM_CXX_ISOLATE=0) restores the shared system libstdc++.
set(ASOM_CXX_ISOLATE_DEFAULT OFF)
if(CMAKE_SYSTEM_NAME STREQUAL "Linux" AND NOT ANDROID AND _arch MATCHES "aarch64|arm64")
  set(ASOM_CXX_ISOLATE_DEFAULT ON)
endif()
if(DEFINED ENV{ASOM_CXX_ISOLATE} AND "$ENV{ASOM_CXX_ISOLATE}" STREQUAL "0")
  set(ASOM_CXX_ISOLATE_DEFAULT OFF)
endif()
option(ASOM_CXX_ISOLATE "Link libstdc++/libgcc statically and hidden into every engine library (linux aarch64)" ${ASOM_CXX_ISOLATE_DEFAULT})
if(ASOM_CXX_ISOLATE)
  message(STATUS "asom_engine: ASOM_CXX_ISOLATE=ON (static hidden libstdc++/libgcc in every library)")
  foreach(kind SHARED MODULE)
    string(APPEND CMAKE_${kind}_LINKER_FLAGS " -static-libstdc++ -static-libgcc -Wl,--exclude-libs,ALL")
  endforeach()
endif()

if(ANDROID)
  # Android 15 16 KB pages: every library (including the DL CPU variants) is linked with 16 KB max-page-size.
  set(ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES ON)
  foreach(kind SHARED MODULE EXE)
    string(APPEND CMAKE_${kind}_LINKER_FLAGS " -Wl,-z,max-page-size=16384")
  endforeach()
endif()

add_subdirectory("${LLAMA_SRC_DIR}" llama-build)

# One unversioned file per library, so staging, the jar and the manifest never deal with symlink chains.
foreach(t ggml ggml-base ggml-cpu ggml-metal ggml-blas llama)
  if(TARGET ${t})
    set_property(TARGET ${t} PROPERTY VERSION)
    set_property(TARGET ${t} PROPERTY SOVERSION)
  endif()
endforeach()

# ---- the engine library ------------------------------------------------------------------------------
add_library(asom_engine SHARED asom_engine.c "${ASOM_JNI_SRC}")
target_compile_definitions(asom_engine PRIVATE
  ASOM_LLAMA_TAG="${ASOM_LLAMA_TAG}" ASOM_LLAMA_COMMIT="${ASOM_LLAMA_COMMIT}")
if(ASOM_BACKEND_DL)
  target_compile_definitions(asom_engine PRIVATE ASOM_BACKEND_DL=1)
endif()
target_include_directories(asom_engine PRIVATE
  "${CMAKE_CURRENT_LIST_DIR}" "${LLAMA_SRC_DIR}/include" "${LLAMA_SRC_DIR}/ggml/include")
if(ANDROID)
  target_link_libraries(asom_engine PRIVATE llama ggml ggml-base log)
else()
  find_package(JNI REQUIRED)
  target_include_directories(asom_engine PRIVATE ${JNI_INCLUDE_DIRS})
  target_link_libraries(asom_engine PRIVATE llama ggml ggml-base)
endif()
if(NOT WIN32)
  target_link_libraries(asom_engine PRIVATE m)
  set_target_properties(asom_engine PROPERTIES C_VISIBILITY_PRESET hidden)
endif()
set_target_properties(asom_engine PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON)

# ---- build info for the manifest (consumed by engine/tools/build_native.*) ---------------------------
set(_order "")
if(BUILD_SHARED_LIBS)
  foreach(t ggml-base ggml-cpu ggml-metal ggml-blas ggml llama asom_engine)
    if(TARGET ${t})
      get_target_property(_type ${t} TYPE)
      if(_type STREQUAL "SHARED_LIBRARY")
        list(APPEND _order "\"$<TARGET_FILE_NAME:${t}>\"")
      endif()
    endif()
  endforeach()
else()
  list(APPEND _order "\"$<TARGET_FILE_NAME:asom_engine>\"")
endif()
string(REPLACE ";" "," _order_json "${_order}")
set(_opts_json "")
foreach(o ${ASOM_OPTIONS})
  string(APPEND _opts_json "\"${o}\",")
endforeach()
string(REGEX REPLACE ",$" "" _opts_json "${_opts_json}")
if(ASOM_BACKEND_DL)
  set(_dl_json "true")
else()
  set(_dl_json "false")
endif()
file(GENERATE OUTPUT "${CMAKE_BINARY_DIR}/asom-build-info.json" CONTENT
"{\"profile\":\"${ASOM_PROFILE}\",\"llamaTag\":\"${ASOM_LLAMA_TAG}\",\"llamaCommit\":\"${ASOM_LLAMA_COMMIT}\",\"llamaTree\":\"${ASOM_LLAMA_TREE}\",\"backendDl\":${_dl_json},\"loadOrder\":[${_order_json}],\"cmakeOptions\":[${_opts_json}],\"compiler\":\"${CMAKE_C_COMPILER_ID} ${CMAKE_C_COMPILER_VERSION}\",\"cxxCompiler\":\"${CMAKE_CXX_COMPILER_ID} ${CMAKE_CXX_COMPILER_VERSION}\"}\n")
