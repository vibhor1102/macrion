cmake_minimum_required(VERSION 3.22.1)

IF(WITH_BUILD_ID MATCHES OFF)
    add_link_options("LINKER:--build-id=none")
ENDIF()

project("macrion_display_copy")

add_library(
        macrion_display_copy
        SHARED
        frame_copy.cpp
        frame_copy_kernel.hpp
        tile_version_grid.hpp
)

target_compile_features(macrion_display_copy PRIVATE cxx_std_17)

find_library(jnigraphics-lib jnigraphics REQUIRED)
target_link_libraries(macrion_display_copy ${jnigraphics-lib})
