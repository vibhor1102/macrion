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
)

target_compile_features(macrion_display_copy PRIVATE cxx_std_17)

find_library(jnigraphics-lib jnigraphics REQUIRED)
target_link_libraries(macrion_display_copy ${jnigraphics-lib})

add_library(
        macrion_gpu_roi_capture
        SHARED
        gpu_roi_capture_gles.cpp
        gpu_roi_capture_gles.hpp
        gpu_roi_capture_jni.cpp
        gpu_roi_capture_plan.hpp
        gpu_roi_capture_shaders.hpp
)

target_compile_features(macrion_gpu_roi_capture PRIVATE cxx_std_17)

find_library(egl-lib EGL REQUIRED)
find_library(glesv3-lib GLESv3 REQUIRED)
find_library(log-lib log REQUIRED)
target_link_libraries(
        macrion_gpu_roi_capture
        ${egl-lib}
        ${glesv3-lib}
        ${log-lib}
        dl
)
