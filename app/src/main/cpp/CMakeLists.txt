cmake_minimum_required(VERSION 3.22.1)
project(jxlwrapper)

add_compile_options(-Ofast -mfpu=neon -ftree-vectorize)
add_definitions(-DJXL_ENABLE_ARM_NEON=1)

add_library(jxlwrapper SHARED
    jxl_wrapper.cpp
)

find_library(log-lib log)

# Link libjxl (you will import prebuilt soon)
target_link_libraries(
        jxlwrapper
        jxl
        jxl_threads
        ${log-lib}
)
