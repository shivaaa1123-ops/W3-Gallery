#ifndef JXL_WRAPPER_H
#define JXL_WRAPPER_H

int convert_jpeg_to_jxl(
        const char* input,
        const char* output,
        int effort,
        int threads,
        int lossy
);

#endif
