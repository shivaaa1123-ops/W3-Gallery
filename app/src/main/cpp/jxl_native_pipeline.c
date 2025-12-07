// jxl_native_pipeline.c
#include <jni.h>
#include <android/log.h>
#include <android/bitmap.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>

#include <jxl/decode.h>
#include <jxl/types.h>

#define STB_IMAGE_WRITE_IMPLEMENTATION
// Include the single-file library into your C file
#include "stb_image_write.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "JxlNative", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "JxlNative", __VA_ARGS__)

/*
 * Helper: read a full file into memory
 * returns buffer pointer (must be free'd) and sets out_size
 */
static unsigned char* read_file_bytes(const char* path, size_t* out_size) {
    FILE* f = fopen(path, "rb");
    if (!f) return NULL;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return NULL; }
    long sz = ftell(f);
    if (sz < 0) { fclose(f); return NULL; }
    rewind(f);
    unsigned char* buf = (unsigned char*)malloc((size_t)sz);
    if (!buf) { fclose(f); return NULL; }
    size_t read = fread(buf, 1, (size_t)sz, f);
    fclose(f);
    if (read != (size_t)sz) { free(buf); return NULL; }
    *out_size = read;
    return buf;
}

/*
 * Simple nearest-neighbor downscale from src( w x h, 4 channels ) to dst (dw x dh)
 * src and dst are uint8_t RGBA
 */
static unsigned char* downscale_nn_rgba(const unsigned char* src, int w, int h, int dw, int dh) {
    if (dw == w && dh == h) {
        unsigned char* copy = (unsigned char*)malloc((size_t)w*h*4);
        if (!copy) return NULL;
        memcpy(copy, src, (size_t)w*h*4);
        return copy;
    }
    unsigned char* dst = (unsigned char*)malloc((size_t)dw*dh*4);
    if (!dst) return NULL;
    for (int y=0;y<dh;y++) {
        int sy = (int)((y * (double)h) / (double)dh);
        if (sy >= h) sy = h-1;
        for (int x=0;x<dw;x++) {
            int sx = (int)((x * (double)w) / (double)dw);
            if (sx >= w) sx = w-1;
            const unsigned char* s = src + ((sy * w + sx) * 4);
            unsigned char* d = dst + ((y * dw + x) * 4);
            d[0]=s[0]; d[1]=s[1]; d[2]=s[2]; d[3]=s[3];
        }
    }
    return dst;
}

/*
 * Decode JXL bytes -> RGBA buffer using libjxl C API.
 * Allocates *out_pixels (caller must free). Sets out_w/out_h.
 * Returns 0 on success, -1 on failure.
 */
static int decode_jxl_to_rgba(const unsigned char* data, size_t data_size,
                              unsigned char** out_pixels, int* out_w, int* out_h) {
    if (!data || data_size == 0) return -1;

    JxlDecoder* dec = JxlDecoderCreate(NULL);
    if (!dec) return -1;

    JxlPixelFormat format;
    format.num_channels = 4; // RGBA
    format.data_type = JXL_TYPE_UINT8;
    format.endianness = JXL_LITTLE_ENDIAN;
    format.align = 0;

    if (JxlDecoderSubscribeEvents(dec, JXL_DEC_BASIC_INFO | JXL_DEC_NEED_IMAGE_OUT_BUFFER) != JXL_DEC_SUCCESS) {
        JxlDecoderDestroy(dec);
        return -1;
    }

    if (JxlDecoderSetInput(dec, data, data_size) != JXL_DEC_SUCCESS) {
        JxlDecoderDestroy(dec);
        return -1;
    }

    JxlBasicInfo basic_info;
    JxlDecoderStatus status;
    size_t buffer_size = 0;
    unsigned char* pixels = NULL;

    while ((status = JxlDecoderProcessInput(dec)) != JXL_DEC_SUCCESS) {
        if (status == JXL_DEC_BASIC_INFO) {
            if (JxlDecoderGetBasicInfo(dec, &basic_info) != JXL_DEC_SUCCESS) {
                JxlDecoderDestroy(dec);
                return -1;
            }
            *out_w = (int)basic_info.xsize;
            *out_h = (int)basic_info.ysize;

            if (JxlDecoderImageOutBufferSize(dec, &format, &buffer_size) != JXL_DEC_SUCCESS) {
                JxlDecoderDestroy(dec);
                return -1;
            }

            pixels = (unsigned char*)malloc(buffer_size);
            if (!pixels) { JxlDecoderDestroy(dec); return -1; }

            if (JxlDecoderSetImageOutBuffer(dec, &format, pixels, buffer_size) != JXL_DEC_SUCCESS) {
                free(pixels);
                JxlDecoderDestroy(dec);
                return -1;
            }

        } else if (status == JXL_DEC_NEED_IMAGE_OUT_BUFFER) {
            // should be handled above
        } else if (status == JXL_DEC_ERROR) {
            if (pixels) free(pixels);
            JxlDecoderDestroy(dec);
            return -1;
        } else if (status == JXL_DEC_NEED_MORE_INPUT) {
            // no more input, error
            if (pixels) free(pixels);
            JxlDecoderDestroy(dec);
            return -1;
        } else if (status == JXL_DEC_SUCCESS) {
            // decode completed
            break;
        } else {
            // loop until done
        }
    }

    // At this point pixels should be filled and out_w/out_h set
    *out_pixels = pixels;
    JxlDecoderDestroy(dec);
    return 0;
}

/*
 * Convert a single JXL file to JPEG file.
 * Returns 0 on success, -1 on failure.
 *
 * max_dim: if >0, downscale long edge to max_dim (maintaining aspect)
 * quality: 0..100 jpeg quality
 */
int convert_jxl_to_jpeg_file(const char* in_path, const char* out_path, int max_dim, int quality) {
    if (!in_path || !out_path) return -1;

    size_t data_size = 0;
    unsigned char* data = read_file_bytes(in_path, &data_size);
    if (!data) {
        LOGE("read failed: %s", in_path);
        return -1;
    }

    unsigned char* pixels = NULL;
    int w=0,h=0;
    int ret = decode_jxl_to_rgba(data, data_size, &pixels, &w, &h);
    free(data);
    if (ret != 0) {
        LOGE("decode failed: %s", in_path);
        return -1;
    }

    unsigned char* to_write = pixels;
    int write_w = w, write_h = h;

    // optionally downscale
    if (max_dim > 0) {
        int maxedge = (w > h) ? w : h;
        if (maxedge > max_dim) {
            double ratio = (double)max_dim / (double)maxedge;
            int nw = (int)(w * ratio + 0.5);
            int nh = (int)(h * ratio + 0.5);
            unsigned char* down = downscale_nn_rgba(pixels, w, h, nw, nh);
            if (down) {
                to_write = down;
                write_w = nw;
                write_h = nh;
                free(pixels); // free original
            } else {
                // if downscale failed, continue with original
                to_write = pixels;
                write_w = w;
                write_h = h;
            }
        }
    }

    // stb_image_write expects RGB or RGBA; we'll write JPEG from RGB (drop alpha or blend)
    // Build an RGB buffer from RGBA with simple alpha pre-multiplication
    unsigned char* rgb = (unsigned char*)malloc((size_t)write_w * write_h * 3);
    if (!rgb) {
        if (to_write != pixels) free(to_write);
        else free(pixels);
        LOGE("alloc rgb failed");
        return -1;
    }
    size_t si=0, di=0;
    for (int y=0;y<write_h;y++) {
        for (int x=0;x<write_w;x++) {
            unsigned char r = to_write[si++];
            unsigned char g = to_write[si++];
            unsigned char b = to_write[si++];
            unsigned char a = to_write[si++];
            // premultiply
            if (a < 255) {
                r = (unsigned char)((r * a + 127) / 255);
                g = (unsigned char)((g * a + 127) / 255);
                b = (unsigned char)((b * a + 127) / 255);
            }
            rgb[di++] = r;
            rgb[di++] = g;
            rgb[di++] = b;
        }
    }

    // write jpeg file using stb_image_write (quality parameter used)
    int write_ok = stbi_write_jpg(out_path, write_w, write_h, 3, rgb, quality ? quality : 90);

    free(rgb);
    if (to_write != pixels) free(to_write); else free(pixels);

    if (!write_ok) {
        LOGE("stbi_write_jpg failed: %s", out_path);
        return -1;
    }

    LOGI("Converted %s -> %s", in_path, out_path);
    return 0;
}

/*
 * Bulk converter JNI wrapper
 * Java signature:
 * boolean bulkConvert(String[] srcPaths, String destDir, int maxDim, int quality)
 */
JNIEXPORT jboolean JNICALL
Java_org_fossify_gallery_jxl_JxlNative_bulkConvertNative(JNIEnv* env, jclass clazz,
                                                         jobjectArray jPaths,
                                                         jstring jDestDir,
                                                         jint jMaxDim,
                                                         jint jQuality) {
    jsize n = env->GetArrayLength(jPaths);
    const char* destDir = env->GetStringUTFChars(jDestDir, NULL);
    if (!destDir) return JNI_FALSE;

    // Ensure dest dir exists (attempt)
    struct stat st = {0};
    if (stat(destDir, &st) == -1) mkdir(destDir, 0700);

    for (jsize i=0;i<n;i++) {
        jstring jpath = (jstring)env->GetObjectArrayElement(jPaths, i);
        const char* path = env->GetStringUTFChars(jpath, NULL);
        if (!path) {
            // skip
            continue;
        }

        // Only process .jxl
        const char* ext = strrchr(path, '.');
        const char* outpath = NULL;
        char outbuf[1024];
        if (ext && (strcasecmp(ext, ".jxl") == 0)) {
            // Make output filename: destDir/<basename>_<timestamp>.jpg
            const char* base = strrchr(path, '/');
            if (!base) base = path; else base++;
            long ts = (long)time(NULL);
            snprintf(outbuf, sizeof(outbuf), "%s/share_%ld_%d.jpg", destDir, ts, (int)i);
            outpath = outbuf;

            int r = convert_jxl_to_jpeg_file(path, outpath, (int)jMaxDim, (int)jQuality);
            // ignore failures or optionally log
            (void)r;
        } else {
            // copy non-jxl files to dest or skip (we'll copy)
            const char* base = strrchr(path, '/');
            if (!base) base = path; else base++;
            snprintf(outbuf, sizeof(outbuf), "%s/%s", destDir, base);
            outpath = outbuf;
            // simple file copy
            FILE* in = fopen(path, "rb");
            if (in) {
                FILE* out = fopen(outpath, "wb");
                if (out) {
                    char buf[8192];
                    size_t r;
                    while ((r = fread(buf,1,sizeof(buf),in))>0) fwrite(buf,1,r,out);
                    fclose(out);
                }
                fclose(in);
            }
        }

        env->ReleaseStringUTFChars(jpath, path);
    }

    env->ReleaseStringUTFChars(jDestDir, destDir);
    return JNI_TRUE;
}
