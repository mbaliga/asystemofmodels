# CMake toolchain for the CPU-only watchOS slices of llama.cpp (spike S2-W1).
#
#   cmake -S <llama.cpp> -B <dir> -G "Unix Makefiles" \
#         -DCMAKE_TOOLCHAIN_FILE=cmake/watchos.toolchain.cmake \
#         -DASOM_WATCH_SDK=watchos|watchsimulator -DASOM_WATCH_ARCH=arm64|arm64_32 ...
#
# ASOM_WATCH_SDK    watchos (device) or watchsimulator
# ASOM_WATCH_ARCH   arm64 or arm64_32 (ILP32, Apple Watch Series 4..8 / SE 1 class devices)
# ASOM_WATCH_MIN    deployment target, default 10.0
#
# UNVERIFIED: the authoring container has no Xcode; first run is apple-engine.yml (watch-spike job).

if(NOT DEFINED ASOM_WATCH_SDK)
  set(ASOM_WATCH_SDK watchos)
endif()
if(NOT DEFINED ASOM_WATCH_ARCH)
  set(ASOM_WATCH_ARCH arm64)
endif()
if(NOT DEFINED ASOM_WATCH_MIN)
  set(ASOM_WATCH_MIN 10.0)
endif()

set(CMAKE_SYSTEM_NAME watchOS)
set(CMAKE_OSX_SYSROOT ${ASOM_WATCH_SDK})
set(CMAKE_OSX_ARCHITECTURES ${ASOM_WATCH_ARCH})
set(CMAKE_OSX_DEPLOYMENT_TARGET ${ASOM_WATCH_MIN})

# A watchOS executable cannot be linked or run by the configure step: probe with static libraries only.
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)

# Never pick up host libraries or programs.
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)

# Code signing is irrelevant for static archives; keep Xcode-generator users from needing it.
set(CMAKE_XCODE_ATTRIBUTE_CODE_SIGNING_ALLOWED NO)
