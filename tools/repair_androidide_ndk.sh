#!/usr/bin/env bash
# Prepare the installed AndroidIDE-ACS NDK r29 for its Android/ARM64 host.
# Run from any directory: bash /path/to/project/tools/repair_androidide_ndk.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
# Prefer the SDK path that Gradle itself uses. ANDROID_SDK_ROOT can be stale
# in AndroidIDE-ACS, so local.properties takes precedence when it is present.
LOCAL_SDK_DIR=""
LOCAL_PROPERTIES="${PROJECT_ROOT}/local.properties"
if [[ -f "${LOCAL_PROPERTIES}" ]]; then
    LOCAL_SDK_DIR="$(sed -n 's/^[[:space:]]*sdk\.dir[[:space:]]*=[[:space:]]*//p' "${LOCAL_PROPERTIES}" | tail -n 1)"
fi
SDK_DIR="${LOCAL_SDK_DIR:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-${HOME}/android-sdk}}}"
NDK_ROOT="${SDK_DIR}/ndk"
NDK_VERSION="29.0.14206865"
NDK_DIR="${NDK_ROOT}/${NDK_VERSION}"
CHANGED=0

# Locate the package by its source.properties revision instead of assuming its
# directory name. ACS images may unpack r29 into 29.0.14033849 while the package
# itself declares 29.0.14206865; AGP requires the directory to match the revision.
if [[ ! -d "${NDK_DIR}" ]]; then
    FOUND_NDK=""
    if [[ -d "${NDK_ROOT}" ]]; then
        for CANDIDATE in "${NDK_ROOT}"/*; do
            [[ -d "${CANDIDATE}" ]] || continue
            REVISION="$(sed -n 's/^Pkg.Revision[[:space:]]*=[[:space:]]*//p' "${CANDIDATE}/source.properties" 2>/dev/null | head -n 1)"
            if [[ "${REVISION}" == "${NDK_VERSION}" ]]; then
                FOUND_NDK="${CANDIDATE}"
                break
            fi
        done
    fi

    if [[ -n "${FOUND_NDK}" ]]; then
        mv "${FOUND_NDK}" "${NDK_DIR}"
        CHANGED=1
        echo "Renamed NDK directory to match source.properties: ${NDK_DIR}"
    else
        echo "NDK r29 (${NDK_VERSION}) not found under SDK: ${SDK_DIR}" >&2
        echo "Checked: ${NDK_ROOT}/*/source.properties" >&2
        exit 2
    fi
else
    REVISION="$(sed -n 's/^Pkg.Revision[[:space:]]*=[[:space:]]*//p' "${NDK_DIR}/source.properties" 2>/dev/null | head -n 1)"
    if [[ "${REVISION}" != "${NDK_VERSION}" ]]; then
        echo "NDK directory ${NDK_DIR} declares revision '${REVISION:-unknown}', expected ${NDK_VERSION}." >&2
        exit 2
    fi
    echo "NDK directory already has the expected name and revision: ${NDK_DIR}"
fi

# Remove stale ndk.dir overrides. ndkVersion in app/build.gradle is the source
# of truth; a stale ndk.dir can force AGP to an unrelated/missing NDK location.
if [[ -f "${LOCAL_PROPERTIES}" ]] && grep -q '^[[:space:]]*ndk\.dir[[:space:]]*=' "${LOCAL_PROPERTIES}"; then
    sed -i '/^[[:space:]]*ndk\.dir[[:space:]]*=/d' "${LOCAL_PROPERTIES}"
    CHANGED=1
    echo "Removed stale ndk.dir override from ${LOCAL_PROPERTIES}"
fi

# AndroidIDE-ACS runs Linux NDK host tools on Android/ARM64. Some ACS NDK
# bundles call that host directory linux-arm64, while the NDK CMake toolchain
# expects linux-aarch64. Add a compatibility alias only when needed.
for PREBUILT_ROOT in \
    "${NDK_DIR}/toolchains/llvm/prebuilt" \
    "${NDK_DIR}/prebuilt"; do
    if [[ -d "${PREBUILT_ROOT}/linux-arm64" && ! -e "${PREBUILT_ROOT}/linux-aarch64" ]]; then
        ln -s linux-arm64 "${PREBUILT_ROOT}/linux-aarch64"
        CHANGED=1
        echo "Created ARM64 host alias in ${PREBUILT_ROOT}"
    fi
done

# The upstream NDK toolchain chooses a host tag for Linux/macOS/Windows only.
# On Android it leaves ANDROID_HOST_TAG empty, producing prebuilt//bin/clang.
# Patch the host selection in the NDK toolchain itself; passing
# -DANDROID_HOST_TAG via Gradle is insufficient because the toolchain resets
# the variable while it is loaded.
PATCHED_COUNT=0
for TOOLCHAIN in \
    "${NDK_DIR}/build/cmake/android.toolchain.cmake" \
    "${NDK_DIR}/build/cmake/android-legacy.toolchain.cmake"; do
    [[ -f "${TOOLCHAIN}" ]] || continue

    if grep -q 'CMAKE_HOST_SYSTEM_NAME STREQUAL Android' "${TOOLCHAIN}"; then
        echo "Android host detection already patched: ${TOOLCHAIN}"
        PATCHED_COUNT=$((PATCHED_COUNT + 1))
        continue
    fi

    if grep -q 'if(CMAKE_HOST_SYSTEM_NAME STREQUAL Linux)' "${TOOLCHAIN}"; then
        BACKUP="${TOOLCHAIN}.androidide-acs.bak"
        if [[ ! -f "${BACKUP}" ]]; then
            cp "${TOOLCHAIN}" "${BACKUP}"
        fi
        sed -i 's/if(CMAKE_HOST_SYSTEM_NAME STREQUAL Linux)/if(CMAKE_HOST_SYSTEM_NAME STREQUAL Android)\n  set(ANDROID_HOST_TAG linux-aarch64)\nelseif(CMAKE_HOST_SYSTEM_NAME STREQUAL Linux)/' "${TOOLCHAIN}"
        CHANGED=1
        if ! grep -q 'CMAKE_HOST_SYSTEM_NAME STREQUAL Android' "${TOOLCHAIN}"; then
            echo "Failed to patch Android host detection in ${TOOLCHAIN}" >&2
            exit 4
        fi
        echo "Patched Android host detection: ${TOOLCHAIN}"
        PATCHED_COUNT=$((PATCHED_COUNT + 1))
    else
        echo "Unsupported NDK host-detection format in ${TOOLCHAIN}; cannot safely patch it." >&2
        exit 4
    fi
done

if [[ ! -f "${NDK_DIR}/build/cmake/android.toolchain.cmake" ]]; then
    echo "Required CMake toolchain file is missing from NDK: ${NDK_DIR}" >&2
    exit 4
fi
if [[ "${PATCHED_COUNT}" -eq 0 ]]; then
    echo "No NDK toolchain files were patched or already prepared." >&2
    exit 4
fi

CLANG="${NDK_DIR}/toolchains/llvm/prebuilt/linux-aarch64/bin/clang"
CLANGXX="${NDK_DIR}/toolchains/llvm/prebuilt/linux-aarch64/bin/clang++"
if [[ ! -x "${CLANG}" || ! -x "${CLANGXX}" ]]; then
    echo "NDK was found, but its ARM64 Clang toolchain is incomplete or not executable." >&2
    echo "Expected executable files:" >&2
    echo "  ${CLANG}" >&2
    echo "  ${CLANGXX}" >&2
    exit 3
fi

# Drop CMake's cached compiler paths only when this script changed the NDK
# installation or toolchain. This keeps normal Gradle builds incremental.
if [[ "${CHANGED}" -eq 1 && -d "${PROJECT_ROOT}/app/.cxx" ]]; then
    rm -rf "${PROJECT_ROOT}/app/.cxx"
    echo "Removed stale CMake cache: ${PROJECT_ROOT}/app/.cxx"
fi

echo "NDK r29 is ready for AndroidIDE-ACS:"
echo "  ${CLANG}"
echo "  ${CLANGXX}"
echo "  Host tag: linux-aarch64"
