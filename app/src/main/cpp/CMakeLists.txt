cmake_minimum_required(VERSION 3.22.1)

# Android Gradle Plugin configures this project through its configureCMake tasks.
# On some Android shared-storage/FUSE filesystems, Ninja can continuously consider
# build.ninja dirty because of coarse or inconsistent file timestamps and rerun
# CMake up to its 100-attempt limit. Let AGP own CMake reconfiguration instead of
# generating Ninja's automatic RERUN_CMAKE rule. This does NOT disable compilation.
set(CMAKE_SUPPRESS_REGENERATION ON)

project(phairplay C CXX)

# Size optimization for the small JNI bridges and WFD root helper in every variant.
# -g0 prevents debug-only DWARF data from bloating assembleDebug native outputs.
add_compile_options(-Os -g0 -ffunction-sections -fdata-sections)
add_link_options(-Wl,--gc-sections -Wl,--strip-debug)

# Release-only: discard static symbol tables from our own native outputs. Dynamic
# symbols (including JNI exports) and unwind/exception metadata remain available.
if(CMAKE_BUILD_TYPE STREQUAL "Release")
    add_link_options(-Wl,--strip-all)
endif()

# FairPlay JNI implementation.
add_library(playfair SHARED
    fairplay_jni.c
    playfair/playfair.c
    playfair/omg_hax.c
    playfair/hand_garble.c
    playfair/modified_md5.c
    playfair/sap_hash.c)

target_include_directories(playfair PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/playfair)

# The reverse-engineered C triggers benign warnings; keep them non-fatal.
target_compile_options(playfair PRIVATE -w)

# Apple's open-source ALAC decoder + a JNI bridge → libalac.so. Decodes macOS system-audio
# AirPlay (codec type 2 / ALAC), which this TV has no hardware codec for.
add_library(alac SHARED
    alac_jni.cpp
    alac/ALACDecoder.cpp
    alac/ALACBitUtilities.c
    alac/ag_dec.c
    alac/dp_dec.c
    alac/matrix_dec.c
    alac/EndianPortable.c)

target_include_directories(alac PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/alac)

# Upstream Apple code triggers benign sign/comparison warnings; keep them non-fatal.
target_compile_options(alac PRIVATE -w)

# __android_log_print used by native decoder and Cast+ compatibility bridges.
find_library(log-lib log)
target_link_libraries(alac ${log-lib})

# Native wpa_supplicant control-socket transport used by the two isolated WFD channels.
# These are executable helpers (not shared libraries). Their lib*.so filenames let AGP
# package each CMake output once under the APK's nativeLibraryDir, where the selected
# Miracast channel invokes it through su. Do not copy them into src/main/jniLibs: that
# creates a second input with the same APK path and makes mergeReleaseNativeLibs fail.
add_executable(wfdctl wfdctl.c)
set_target_properties(wfdctl PROPERTIES PREFIX "lib" OUTPUT_NAME "wfdctl.so")

add_executable(wfdctl_modern wfdctl_modern.c)
set_target_properties(wfdctl_modern PROPERTIES PREFIX "lib" OUTPUT_NAME "wfdctl_modern.so")

# Export only the legacy SDK network-watcher compatibility symbols.
add_library(castplus_network_compat SHARED castplus_network_compat.c)
set_target_properties(castplus_network_compat PROPERTIES C_VISIBILITY_PRESET hidden)
target_link_options(castplus_network_compat PRIVATE "-Wl,-z,global")
target_link_libraries(castplus_network_compat ${log-lib})
