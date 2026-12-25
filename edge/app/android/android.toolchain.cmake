# For whisper.cpp in OfferMate's Android build (ADR-048): the NDK's own toolchain, told which phones it is for. Its default
# is 32-bit, and the crate that runs CMake passes no ANDROID_ABI. This file's name is how that crate knows it is the NDK's.
set(ANDROID_ABI arm64-v8a)
set(ANDROID_PLATFORM android-24)
include("$ENV{NDK_HOME}/build/cmake/android.toolchain.cmake")
