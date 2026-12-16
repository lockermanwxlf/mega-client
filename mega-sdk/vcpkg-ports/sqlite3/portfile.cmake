# SQLite3 Multiple Ciphers, in place of vcpkg's sqlite3 port: the same SQLite (3.53.4, the
# version the SDK's vcpkg baseline uses) plus encryption, so the SDK's databases can be
# encrypted with sqlite3_key. Installed under the stock port's names (unofficial-sqlite3,
# sqlite3.h), so the SDK builds against it unchanged.
set(MC_VERSION 2.5.1)

vcpkg_download_distfile(ARCHIVE
    URLS "https://github.com/utelle/SQLite3MultipleCiphers/releases/download/v${MC_VERSION}/sqlite3mc-${MC_VERSION}-sqlite-${VERSION}-amalgamation.zip"
    FILENAME "sqlite3mc-${MC_VERSION}-sqlite-${VERSION}-amalgamation.zip"
    SHA512 1fbeaf9814382ee2b6af94cb4ab0f534dd80839639103e8fff68ad0a45e4a5568269e79bb1acbd8e95b9e1ed71db6f5c12d9d33fbd2800896a9801f39f2c4932
)

vcpkg_extract_source_archive(SOURCE_PATH ARCHIVE "${ARCHIVE}" NO_REMOVE_ONE_LEVEL)

file(COPY "${CMAKE_CURRENT_LIST_DIR}/CMakeLists.txt" DESTINATION "${SOURCE_PATH}")

vcpkg_cmake_configure(SOURCE_PATH "${SOURCE_PATH}")
vcpkg_cmake_install()
vcpkg_cmake_config_fixup(PACKAGE_NAME unofficial-sqlite3 CONFIG_PATH share/unofficial-sqlite3)

file(REMOVE_RECURSE "${CURRENT_PACKAGES_DIR}/debug/include" "${CURRENT_PACKAGES_DIR}/debug/share")

configure_file(
    "${CMAKE_CURRENT_LIST_DIR}/unofficial-sqlite3-config.cmake"
    "${CURRENT_PACKAGES_DIR}/share/unofficial-sqlite3/unofficial-sqlite3-config.cmake"
    COPYONLY
)

file(WRITE "${CURRENT_PACKAGES_DIR}/share/${PORT}/copyright"
    "SQLite is in the Public Domain: http://www.sqlite.org/copyright.html\n"
    "SQLite3 Multiple Ciphers is MIT licensed: https://github.com/utelle/SQLite3MultipleCiphers/blob/main/LICENSE\n")
