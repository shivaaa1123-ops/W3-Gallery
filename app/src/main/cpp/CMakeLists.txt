cmake_minimum_required(VERSION 3.18.1)
project("jxl_native_project")

# ---------------------------------------------------------
# Configure jniLibs/<ABI> folder provided by Android Gradle
# ---------------------------------------------------------
set(JNILIBS_DIR ${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI})

# Helper macro to import a shared library with full path checking
macro(import_shared name filename)
    set(fullpath "${JNILIBS_DIR}/${filename}")
    if(NOT EXISTS "${fullpath}")
        message(FATAL_ERROR "Missing required library: ${fullpath}")
    endif()

    add_library(${name} SHARED IMPORTED)
    set_target_properties(${name} PROPERTIES IMPORTED_LOCATION "${fullpath}")
endmacro()

# ---------------------------------------------------------
# Import ALL libjxl prebuilt modules (v0.11.x)
# ---------------------------------------------------------
import_shared(brotlidec      "libbrotlidec.so")
import_shared(brotlienc      "libbrotlienc.so")
import_shared(brotlicommon   "libbrotlicommon.so")

import_shared(jxl_threads    "libjxl_threads.so")
import_shared(jxl_dec        "libjxl_dec.so")
import_shared(jxl_cms        "libjxl_cms.so")
import_shared(jxl            "libjxl.so")
import_shared(turbojpeg      "libturbojpeg.so")  # Import TurboJPEG
import_shared(yuv            "libyuv.so")

# Performance libs (optional but expected)
set(HAVE_TURBOJPEG ON)
set(HAVE_LIBYUV ON)
set(JXL_ENC_FRAME_SETTING_EFFORT ON)
set(JXL_ENC_FRAME_SETTING_DECODING_SPEED ON)
# Add compile definitions for conditional compilation
add_definitions(-DUSE_TURBOJPEG)
add_definitions(-DUSE_LIBYUV)

# ---------------------------------------------------------
# Build YOUR native library
# ---------------------------------------------------------
add_library(jxl_native SHARED
        jxl_encoder.cpp
        jxl_decoder.cpp
        jxl_bulk_converter.cpp
        stb_all.cpp
)

# ---------------------------------------------------------
# Include headers:
# 1) Your project root (stb headers placed here)
# 2) include/ folder where libjxl headers exist
# ---------------------------------------------------------
target_include_directories(jxl_native PRIVATE
        ${CMAKE_SOURCE_DIR}
        ${CMAKE_SOURCE_DIR}/include
)

# ---------------------------------------------------------
# Link libraries:
# - libjxl (all modules)
# - Android system libs
# - TurboJPEG and libyuv
# ---------------------------------------------------------
target_link_libraries(jxl_native
        # libjxl modules
        jxl_dec
        jxl
        jxl_threads
        jxl_cms
        brotlidec
        brotlienc
        brotlicommon

        # Performance libraries
        turbojpeg  # This was missing!
        yuv        # This was missing!

        # Android system libraries
        android
        log
        jnigraphics
)
