cmake_minimum_required(VERSION 3.22.1)
project(macrion_host_detection_tests LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Locate the host OpenCV and ncnn libraries installed on the developer machine.
set(MACRION_HOST_OPENCV_DIR "$ENV{HOME}/.local/opt/opencv-4.13.0" CACHE PATH "Host OpenCV prefix")
set(MACRION_HOST_NCNN_DIR "$ENV{HOME}/.local/opt/ncnn-20260113" CACHE PATH "Host ncnn prefix")

get_filename_component(DETECTION_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)
get_filename_component(REPO_ROOT "${DETECTION_ROOT}/../../.." ABSOLUTE)
set(CPP_MAIN "${DETECTION_ROOT}/src/main/cpp")
set(CPP_TEST "${DETECTION_ROOT}/src/test/cpp")

enable_testing()

# ---------------------------------------------------------------------------
# 1. Pure header-only C++ unit tests (mirrors .github/workflows/verify.yml)
# ---------------------------------------------------------------------------
set(PURE_TESTS
    "ocr_number_parser_tests|${CPP_MAIN}/detector/matching/text|${CPP_TEST}/ocr_number_parser_tests.cpp"
    "paddle_db_padding_tests|${CPP_MAIN}/detector/matching/text/detection|${CPP_TEST}/paddle_db_padding_tests.cpp"
    "paddle_db_crop_tests|${CPP_MAIN}/detector/matching/text/detection|${CPP_TEST}/paddle_db_crop_tests.cpp"
    "paddle_db_lines_tests|${CPP_MAIN}/detector/matching/text/detection|${CPP_TEST}/paddle_db_lines_tests.cpp"
    "paddle_ctc_input_tests|${CPP_MAIN}/detector/matching/text/recognition|${CPP_TEST}/paddle_ctc_input_tests.cpp"
    "prepared_template_cache_tests|${CPP_MAIN}/detector/images|${CPP_TEST}/prepared_template_cache_tests.cpp"
    "hsv_window_search_tests|${CPP_MAIN}/detector/matching/template|${CPP_TEST}/hsv_window_search_tests.cpp"
)

foreach(spec IN LISTS PURE_TESTS)
    string(REPLACE "|" ";" parts "${spec}")
    list(GET parts 0 test_name)
    list(GET parts 1 inc_dir)
    list(GET parts 2 src_file)

    add_executable(${test_name} "${src_file}")
    target_include_directories(${test_name} PRIVATE "${inc_dir}")
    # Never let Release/RelWithDebInfo define NDEBUG and compile out assert() checks.
    target_compile_options(${test_name} PRIVATE -Wall -Wextra -Werror -UNDEBUG)
    add_test(NAME ${test_name} COMMAND ${test_name})
endforeach()

# ---------------------------------------------------------------------------
# 2. Full OpenCV + ncnn host-native detection & OCR differential test suite
# ---------------------------------------------------------------------------
option(MACRION_BUILD_HOST_INFERENCE_TESTS "Build OpenCV + ncnn host inference tests" ON)

if(MACRION_BUILD_HOST_INFERENCE_TESTS)
    set(OPENCV_INCLUDE_DIR "${MACRION_HOST_OPENCV_DIR}/include/opencv4")
    set(OPENCV_LIB_DIR "${MACRION_HOST_OPENCV_DIR}/lib64")
    if(NOT EXISTS "${OPENCV_LIB_DIR}/libopencv_core.so")
        set(OPENCV_LIB_DIR "${MACRION_HOST_OPENCV_DIR}/lib")
    endif()

    set(NCNN_INCLUDE_DIR "${MACRION_HOST_NCNN_DIR}/include/ncnn")
    set(NCNN_LIB "${MACRION_HOST_NCNN_DIR}/lib/libncnn.so")

    if(NOT EXISTS "${OPENCV_INCLUDE_DIR}/opencv2/core.hpp")
        message(FATAL_ERROR "Host OpenCV headers not found under ${OPENCV_INCLUDE_DIR}. Set MACRION_HOST_OPENCV_DIR.")
    endif()
    if(NOT EXISTS "${OPENCV_LIB_DIR}/libopencv_core.so" OR
       NOT EXISTS "${OPENCV_LIB_DIR}/libopencv_imgproc.so" OR
       NOT EXISTS "${OPENCV_LIB_DIR}/libopencv_imgcodecs.so")
        message(FATAL_ERROR "Host OpenCV shared libraries not found under ${OPENCV_LIB_DIR}.")
    endif()
    if(NOT EXISTS "${NCNN_INCLUDE_DIR}/net.h" OR NOT EXISTS "${NCNN_LIB}")
        message(FATAL_ERROR "Host ncnn not found under ${MACRION_HOST_NCNN_DIR}. Set MACRION_HOST_NCNN_DIR.")
    endif()

    add_library(macrion_opencv_core SHARED IMPORTED)
    set_target_properties(macrion_opencv_core PROPERTIES IMPORTED_LOCATION "${OPENCV_LIB_DIR}/libopencv_core.so")
    add_library(macrion_opencv_imgproc SHARED IMPORTED)
    set_target_properties(macrion_opencv_imgproc PROPERTIES IMPORTED_LOCATION "${OPENCV_LIB_DIR}/libopencv_imgproc.so")
    add_library(macrion_opencv_imgcodecs SHARED IMPORTED)
    set_target_properties(macrion_opencv_imgcodecs PROPERTIES IMPORTED_LOCATION "${OPENCV_LIB_DIR}/libopencv_imgcodecs.so")
    add_library(macrion_ncnn SHARED IMPORTED)
    set_target_properties(macrion_ncnn PROPERTIES IMPORTED_LOCATION "${NCNN_LIB}")

    add_library(macrion_detection_core STATIC
        "${CPP_MAIN}/detector/images/condition_image.cpp"
        "${CPP_MAIN}/detector/images/detection_image.cpp"
        "${CPP_MAIN}/detector/images/screen_image.cpp"
        "${CPP_MAIN}/detector/matching/color/color_matcher.cpp"
        "${CPP_MAIN}/detector/matching/color/color_matching_result.cpp"
        "${CPP_MAIN}/detector/matching/template/template_matcher.cpp"
        "${CPP_MAIN}/detector/matching/template/template_matching_result.cpp"
        "${CPP_MAIN}/detector/matching/text/detection/text_detector.cpp"
        "${CPP_MAIN}/detector/matching/text/recognition/alphabet_recognizer.cpp"
        "${CPP_MAIN}/detector/matching/text/recognition/text_recognizer.cpp"
        "${CPP_MAIN}/detector/matching/text/text_matcher.cpp"
        "${CPP_MAIN}/detector/matching/text/text_matching_result.cpp"
        "${CPP_MAIN}/logs/log.cpp"
    )

    target_include_directories(macrion_detection_core
        PUBLIC
            "${CPP_MAIN}"
            "${OPENCV_INCLUDE_DIR}"
            "${NCNN_INCLUDE_DIR}"
    )

    target_link_libraries(macrion_detection_core
        PUBLIC
            macrion_opencv_core
            macrion_opencv_imgproc
            macrion_opencv_imgcodecs
            macrion_ncnn
    )

    add_executable(native_detection_tests "${CMAKE_CURRENT_SOURCE_DIR}/native_detection_tests.cpp")
    target_link_libraries(native_detection_tests PRIVATE macrion_detection_core)
    target_compile_definitions(native_detection_tests PRIVATE
        MACRION_REPO_ROOT="${REPO_ROOT}"
    )
    target_compile_options(native_detection_tests PRIVATE -Wall -Wextra -UNDEBUG)
    set_target_properties(native_detection_tests PROPERTIES
        BUILD_RPATH "${OPENCV_LIB_DIR};${MACRION_HOST_NCNN_DIR}/lib"
    )

    add_test(NAME native_color_tests COMMAND native_detection_tests --suite color)
    add_test(NAME native_template_tests COMMAND native_detection_tests --suite template)
    add_test(NAME native_ocr_tests COMMAND native_detection_tests --suite ocr)
endif()
