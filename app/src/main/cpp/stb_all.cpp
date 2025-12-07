// stb_all.cpp
// Single translation unit providing all STB implementations.
// This file must be compiled exactly once inside the native library.

#define STB_IMAGE_IMPLEMENTATION
#define STB_IMAGE_RESIZE_IMPLEMENTATION
#define STB_IMAGE_WRITE_IMPLEMENTATION

// Disable warnings for stb (optional)
#ifdef __clang__
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
#pragma clang diagnostic ignored "-Wsign-conversion"
#pragma clang diagnostic ignored "-Wfloat-conversion"
#pragma clang diagnostic ignored "-Wmissing-prototypes"
#pragma clang diagnostic ignored "-Wimplicit-float-conversion"
#endif

#include "stb_image.h"
#include "stb_image_resize.h"
#include "stb_image_write.h"

#ifdef __clang__
#pragma clang diagnostic pop
#endif

