# The MEGA SDK's arm64-android-mega triplet, but building dependencies in release mode only.
# Its debug builds are never linked into the app and would double the build time.
set(_mega_triplet "${CMAKE_CURRENT_LIST_DIR}/../../megasdk/cmake/vcpkg_overlay_triplets/arm64-android-mega.cmake")
include("${_mega_triplet}")
# vcpkg only hashes this file, so add the SDK's triplet to the package hash; otherwise a change
# to it in a new SDK version would reuse stale cached packages.
set(VCPKG_HASH_ADDITIONAL_FILES "${_mega_triplet}")
set(VCPKG_BUILD_TYPE release)
