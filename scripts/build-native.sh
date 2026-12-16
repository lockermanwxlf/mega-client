#!/usr/bin/env bash
# Builds libmega.so for each ABI in BUILD_ABIS and generates the SDK's SWIG Java classes.
# Gradle's :mega-sdk:buildMegaSdk task runs this; it sets ANDROID_NDK_HOME, BUILD_ABIS and
# MEGA_OUTPUT_DIR. CMake build trees live in build/native/<abi>, so rebuilds are incremental.
set -Eeuo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_DIR="${ROOT_DIR}/megasdk"
OUTPUT_DIR="${MEGA_OUTPUT_DIR:-${ROOT_DIR}/mega-sdk/build/generated/mega-sdk}"
NATIVE_BUILD_ROOT="${MEGA_NATIVE_BUILD_DIR:-${ROOT_DIR}/build/native}"
ANDROID_API_LEVEL="${ANDROID_API_LEVEL:-28}"
BUILD_TYPE="${MEGA_BUILD_TYPE:-Release}"
BUILD_ABIS="${BUILD_ABIS:-armeabi-v7a arm64-v8a x86 x86_64}"
export VCPKG_ROOT="${VCPKG_ROOT:-${ROOT_DIR}/.cache/vcpkg}"

case "${OUTPUT_DIR}" in
    "${ROOT_DIR}/mega-sdk/build/"*) ;;
    *)
        echo "MEGA_OUTPUT_DIR must be inside ${ROOT_DIR}/mega-sdk/build" >&2
        exit 1
        ;;
esac

if [[ ! -f "${SDK_DIR}/CMakeLists.txt" ]]; then
    echo "MEGA SDK submodule is missing. Run: git submodule update --init" >&2
    exit 1
fi

ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${NDK_ROOT:-}}"
if [[ -z "${ANDROID_NDK_HOME}" || ! -f "${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" ]]; then
    echo "Set ANDROID_NDK_HOME to an Android NDK (mega-sdk/build.gradle.kts pins the version)." >&2
    exit 1
fi
export ANDROID_NDK_HOME

# Gradle started from an IDE may not inherit the shell's PATH.
for dir in /opt/homebrew/bin /usr/local/bin; do
    [[ -d "${dir}" && ":${PATH}:" != *":${dir}:"* ]] && PATH="${PATH}:${dir}"
done
export PATH

for tool in cmake javac swig git; do
    if ! command -v "${tool}" >/dev/null 2>&1; then
        echo "Required tool not found: ${tool}" >&2
        exit 1
    fi
done

"${ROOT_DIR}/scripts/setup-vcpkg.sh"

case "$(uname -s)" in
    Darwin) host_tag="darwin-x86_64" ;;
    Linux) host_tag="linux-x86_64" ;;
    *) echo "Unsupported build host: $(uname -s)" >&2; exit 1 ;;
esac

strip_tool="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/${host_tag}/bin/llvm-strip"
if [[ ! -x "${strip_tool}" ]]; then
    echo "NDK strip tool not found: ${strip_tool}" >&2
    exit 1
fi

# Release-only wrappers around the SDK's own triplets (see mega-sdk/vcpkg-triplets).
TRIPLET_DIR="${ROOT_DIR}/mega-sdk/vcpkg-triplets"
# Our ports, ahead of the SDK's own overlays: sqlite3 is SQLite3 Multiple Ciphers, so the
# SDK's databases can be encrypted.
PORT_DIR="${ROOT_DIR}/mega-sdk/vcpkg-ports"
case "$(uname -s)/$(uname -m)" in
    Darwin/arm64) host_triplet="arm64-osx-release" ;;
    Darwin/x86_64) host_triplet="x64-osx-release" ;;
    Linux/aarch64) host_triplet="arm64-linux-release" ;;
    *) host_triplet="x64-linux-release" ;;
esac

jobs="${MEGA_BUILD_JOBS:-}"
if [[ -z "${jobs}" ]]; then
    if command -v nproc >/dev/null 2>&1; then
        jobs="$(nproc)"
    else
        jobs="$(sysctl -n hw.logicalcpu)"
    fi
fi

rm -rf "${OUTPUT_DIR}"
mkdir -p \
    "${OUTPUT_DIR}/java/nz/mega/sdk" \
    "${OUTPUT_DIR}/jniLibs" \
    "${OUTPUT_DIR}/resources/META-INF"
cp "${SDK_DIR}/LICENSE" "${OUTPUT_DIR}/resources/META-INF/LICENSE-mega-sdk"
cp "${ROOT_DIR}/mega-sdk/vcpkg-ports/sqlite3/LICENSE-sqlite3mc" "${OUTPUT_DIR}/resources/META-INF/LICENSE-sqlite3mc"

# Our fixes to the SDK (mega-sdk/patches/*.patch) are applied to the submodule for the build
# only and taken out again on exit, so the submodule stays at its upstream commit.
PATCH_DIR="${ROOT_DIR}/mega-sdk/patches"
applied_patches=()
revert_patches() {
    local patch
    for patch in ${applied_patches[@]+"${applied_patches[@]}"}; do
        git -C "${SDK_DIR}" apply --reverse "${patch}" || echo "Could not take out ${patch}" >&2
    done
}
trap revert_patches EXIT
for patch in "${PATCH_DIR}"/*.patch; do
    [[ -f "${patch}" ]] || continue
    if git -C "${SDK_DIR}" apply --reverse --check "${patch}" 2>/dev/null; then
        echo "Already applied (an earlier build was interrupted): $(basename "${patch}")"
    else
        git -C "${SDK_DIR}" apply "${patch}"
        echo "Applied $(basename "${patch}")"
    fi
    applied_patches+=("${patch}")
done

first_abi=true
for abi in ${BUILD_ABIS}; do
    build_dir="${NATIVE_BUILD_ROOT}/${abi}"
    native_output="${OUTPUT_DIR}/jniLibs/${abi}"
    mkdir -p "${native_output}"

    case "${abi}" in
        arm64-v8a) triplet="arm64-android-mc" ;;
        armeabi-v7a) triplet="arm-android-mc" ;;
        x86_64) triplet="x64-android-mc" ;;
        x86) triplet="x86-android-mc" ;;
        *) echo "Unsupported ABI: ${abi}" >&2; exit 1 ;;
    esac

    # CMake caches library locations, so a build folder last configured for other triplets
    # (or by an older version of this script) is configured from scratch. The stamp is only
    # written after a successful configure, so a failed attempt can't leave it looking current.
    stamp="${build_dir}/.mega-client-triplets"
    fresh=()
    if [[ -f "${build_dir}/CMakeCache.txt" && "$(cat "${stamp}" 2>/dev/null)" != "${triplet} ${host_triplet}" ]]; then
        fresh=(--fresh)
    fi

    echo "Configuring MEGA SDK for ${abi}"
    cmake ${fresh[@]+"${fresh[@]}"} -S "${SDK_DIR}" --preset mega-android \
        -B "${build_dir}" \
        -DVCPKG_ROOT="${VCPKG_ROOT}" \
        -DVCPKG_OVERLAY_TRIPLETS="${TRIPLET_DIR}" \
        -DVCPKG_OVERLAY_PORTS="${PORT_DIR}" \
        -DVCPKG_TARGET_TRIPLET="${triplet}" \
        -DVCPKG_HOST_TRIPLET="${host_triplet}" \
        -DCMAKE_BUILD_TYPE="${BUILD_TYPE}" \
        -DANDROID_PLATFORM="${ANDROID_API_LEVEL}" \
        -DANDROID_ABI="${abi}" \
        -DENABLE_SDKLIB_EXAMPLES=OFF \
        -DENABLE_SDKLIB_TESTS=OFF
    echo "${triplet} ${host_triplet}" > "${stamp}"

    echo "Building MEGA SDK for ${abi}"
    cmake --build "${build_dir}" --target SDKJavaBindings --parallel "${jobs}"

    cp "${build_dir}/bindings/java/libmega.so" "${native_output}/libmega.so"
    "${strip_tool}" "${native_output}/libmega.so"

    if [[ "${first_abi}" == true ]]; then
        cp "${build_dir}"/bindings/java/nz/mega/sdk/*.java "${OUTPUT_DIR}/java/nz/mega/sdk/"
        first_abi=false
    fi
done

echo "MEGA SDK outputs are ready in ${OUTPUT_DIR}"
