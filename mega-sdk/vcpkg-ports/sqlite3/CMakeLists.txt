cmake_minimum_required(VERSION 3.10)
project(sqlite3 C)

add_library(sqlite3 sqlite3mc_amalgamation.c)

# sqlite3mc_amalgamation.h is sqlite3.h plus the encryption API (sqlite3_key and friends); it's
# installed as sqlite3.h so code that includes <sqlite3.h> gets both.
configure_file(sqlite3mc_amalgamation.h "${CMAKE_CURRENT_BINARY_DIR}/include/sqlite3.h" COPYONLY)
configure_file(sqlite3ext.h "${CMAKE_CURRENT_BINARY_DIR}/include/sqlite3ext.h" COPYONLY)

target_include_directories(sqlite3 PUBLIC
    $<BUILD_INTERFACE:${CMAKE_CURRENT_BINARY_DIR}/include>
    $<INSTALL_INTERFACE:include>)

target_compile_definitions(sqlite3 PRIVATE
    SQLITE_THREADSAFE=1
    SQLITE_ENABLE_UNLOCK_NOTIFY=1
    SQLITE_ENABLE_COLUMN_METADATA=1
    # Nothing loads SQLite extensions at run time.
    SQLITE_OMIT_LOAD_EXTENSION=1)

find_package(Threads REQUIRED)
target_link_libraries(sqlite3 PRIVATE Threads::Threads ${CMAKE_DL_LIBS} m)

install(TARGETS sqlite3 EXPORT unofficial-sqlite3-targets
    RUNTIME DESTINATION bin LIBRARY DESTINATION lib ARCHIVE DESTINATION lib)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/include/sqlite3.h" "${CMAKE_CURRENT_BINARY_DIR}/include/sqlite3ext.h"
    DESTINATION include)
install(EXPORT unofficial-sqlite3-targets NAMESPACE unofficial::sqlite3::
    FILE unofficial-sqlite3-targets.cmake DESTINATION share/unofficial-sqlite3)
