// jxl_encoder.cpp
// Fast encoder using libjpeg-turbo + libyuv with stb fallback.
// Targets Android NDK builds. Assumes libturbojpeg and libyuv are available in jniLibs/<ABI>.

#include <jni.h>
#include <android/log.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>
#include <memory>
#include <time.h>

#include <jxl/encode.h>
#include <jxl/types.h>

#include "turbojpeg.h"      // libjpeg-turbo (ensure header via CMake)
#include "libyuv.h"         // libyuv (ensure header via CMake)
#include "stb_image.h"
#include "stb_image_resize.h"

#define LOG_TAG "JxlNativeEncFast"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---------- helpers ----------
static std::vector<uint8_t> read_file_bytes(const char* path) {
    std::vector<uint8_t> out;
    FILE* f = fopen(path, "rb");
    if (!f) return out;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return out; }
    long s = ftell(f);
    rewind(f);
    if (s <= 0) { fclose(f); return out; }
    out.resize((size_t)s);
    size_t r = fread(out.data(), 1, (size_t)s, f);
    fclose(f);
    if (r != (size_t)s) out.clear();
    return out;
}

static bool write_file_bytes(const char* path, const uint8_t* data, size_t len) {
    FILE* f = fopen(path, "wb");
    if (!f) return false;
    size_t w = fwrite(data, 1, len, f);
    fclose(f);
    return w == len;
}

static long timespec_ms_diff(const struct timespec &a, const struct timespec &b) {
    return (long)((b.tv_sec - a.tv_sec) * 1000 + (b.tv_nsec - a.tv_nsec) / 1000000);
}

// ---------- libjxl encoder (RGB 8-bit) ----------
static bool encode_rgb_to_jxl_file(const uint8_t* rgb, int w, int h, const char* outPath, int quality) {
    if (!rgb || w <= 0 || h <= 0) return false;

    JxlEncoder* enc = JxlEncoderCreate(NULL);
    if (!enc) {
        LOGE("JxlEncoderCreate failed");
        return false;
    }

    JxlBasicInfo basic_info;
    JxlEncoderInitBasicInfo(&basic_info);
    basic_info.xsize = (uint32_t)w;
    basic_info.ysize = (uint32_t)h;
    basic_info.bits_per_sample = 8;
    basic_info.exponent_bits_per_sample = 0;
    basic_info.uses_original_profile = JXL_FALSE;

    if (JxlEncoderSetBasicInfo(enc, &basic_info) != JXL_ENC_SUCCESS) {
        LOGE("JxlEncoderSetBasicInfo failed");
        JxlEncoderDestroy(enc);
        return false;
    }

    JxlColorEncoding color_encoding;
    JxlColorEncodingSetToSRGB(&color_encoding, /*is_gray=*/false);
    JxlEncoderSetColorEncoding(enc, &color_encoding);

    JxlEncoderFrameSettings* frame = JxlEncoderFrameSettingsCreate(enc, NULL);
    if (!frame) {
        LOGE("JxlEncoderFrameSettingsCreate failed");
        JxlEncoderDestroy(enc);
        return false;
    }

    double distance;
    if (quality >= 95) distance = 0.25;
    else if (quality >= 90) distance = 0.5;
    else if (quality >= 80) distance = 1.0;
    else if (quality >= 60) distance = 2.5;
    else distance = 4.0;
    JxlEncoderSetFrameDistance(frame, distance);

    JxlPixelFormat pixel_format;
    pixel_format.num_channels = 3;               // RGB
    pixel_format.data_type = JXL_TYPE_UINT8;
    pixel_format.endianness = JXL_LITTLE_ENDIAN;
    pixel_format.align = 0;

    size_t pixels_size = (size_t)w * (size_t)h * 3;
    if (JxlEncoderAddImageFrame(frame, &pixel_format, (const void*)rgb, pixels_size) != JXL_ENC_SUCCESS) {
        LOGE("JxlEncoderAddImageFrame failed");
        JxlEncoderDestroy(enc);
        return false;
    }

    JxlEncoderCloseInput(enc);

    FILE* out = fopen(outPath, "wb");
    if (!out) {
        LOGE("Failed to open output file: %s", outPath);
        JxlEncoderDestroy(enc);
        return false;
    }

    const size_t BUF = 64 * 1024;
    std::vector<uint8_t> buffer(BUF);
    uint8_t* next_out = buffer.data();
    size_t avail_out = BUF;

    while (true) {
        JxlEncoderStatus status = JxlEncoderProcessOutput(enc, &next_out, &avail_out);
        size_t produced = BUF - avail_out;
        if (produced > 0) {
            size_t wrote = fwrite(buffer.data(), 1, produced, out);
            if (wrote != produced) {
                LOGE("Failed to write output bytes");
                fclose(out);
                JxlEncoderDestroy(enc);
                return false;
            }
        }

        if (status == JXL_ENC_NEED_MORE_OUTPUT) {
            next_out = buffer.data();
            avail_out = BUF;
            continue;
        } else if (status == JXL_ENC_SUCCESS) {
            break;
        } else {
            LOGE("JxlEncoderProcessOutput returned error (%d)", (int)status);
            fclose(out);
            JxlEncoderDestroy(enc);
            return false;
        }
    }

    fclose(out);
    JxlEncoderDestroy(enc);
    return true;
}

// ---------- FAST PATH: turbojpeg + libyuv (RGB3) ----------
static bool fast_turbojpeg_libyuv(const uint8_t* jpegBuf, size_t jpegSize,
                                  const char* outPath, int maxEdge, int quality,
                                  long &ms_decode, long &ms_convert, long &ms_resize)
{
    ms_decode = ms_convert = ms_resize = 0;
    tjhandle tj = tjInitDecompress();
    if (!tj) {
        LOGW("tjInitDecompress failed");
        return false;
    }

    int src_w=0, src_h=0, jpeg_subsamp=0, jpeg_colorspace=0;
    // NOTE: tjDecompressHeader3 expects 7 args: handle, buf, size, &w, &h, &subsamp, &colorspace
    if (tjDecompressHeader3(tj, jpegBuf, (unsigned long)jpegSize, &src_w, &src_h, &jpeg_subsamp, &jpeg_colorspace) != 0) {
        LOGW("turbojpeg: header parse failed: %s", tjGetErrorStr());
        tjDestroy(tj);
        return false;
    }

    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);

    // decode to RGB24
    std::unique_ptr<uint8_t[]> rgb24(new uint8_t[(size_t)src_w * src_h * 3]);
    if (!rgb24) { tjDestroy(tj); return false; }

    int flags = TJFLAG_FASTDCT | TJFLAG_FASTUPSAMPLE;
    if (tjDecompress2(tj, jpegBuf, (unsigned long)jpegSize, rgb24.get(), src_w, 0, src_h, TJPF_RGB, flags) != 0) {
        LOGW("turbojpeg: decompress failed: %s", tjGetErrorStr());
        tjDestroy(tj);
        return false;
    }
    clock_gettime(CLOCK_MONOTONIC, &t1);
    ms_decode = timespec_ms_diff(t0, t1);

    // Convert RGB24 -> ARGB (intermediate for libyuv scale)
    clock_gettime(CLOCK_MONOTONIC, &t0);
    std::unique_ptr<uint8_t[]> argb_buf(new uint8_t[(size_t)src_w * src_h * 4]);
    if (!argb_buf) { tjDestroy(tj); return false; }

    // libyuv: RGB24ToARGB(src_rgb, src_stride, dst_argb, dst_stride, width, height)
    libyuv::RGB24ToARGB(rgb24.get(), src_w * 3,
                        argb_buf.get(), src_w * 4,
                        src_w, src_h);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    ms_convert = timespec_ms_diff(t0, t1);

    // Resize if necessary using ARGBScale (NEON optimized)
    int out_w = src_w, out_h = src_h;
    std::unique_ptr<uint8_t[]> final_argb;
    if (maxEdge > 0) {
        int longEdge = (src_w > src_h) ? src_w : src_h;
        if (longEdge > maxEdge) {
            double scale = (double)maxEdge / (double)longEdge;
            out_w = (int)(src_w * scale + 0.5);
            out_h = (int)(src_h * scale + 0.5);
            final_argb.reset(new uint8_t[(size_t)out_w * out_h * 4]);
            clock_gettime(CLOCK_MONOTONIC, &t0);
            libyuv::ARGBScale(argb_buf.get(), src_w * 4, src_w, src_h,
                              final_argb.get(), out_w * 4, out_w, out_h,
                              libyuv::kFilterBox);
            clock_gettime(CLOCK_MONOTONIC, &t1);
            ms_resize = timespec_ms_diff(t0, t1);
        }
    }

    const uint8_t* argb_in = final_argb ? final_argb.get() : argb_buf.get();
    int in_w = final_argb ? out_w : src_w;
    int in_h = final_argb ? out_h : src_h;

    // Convert ARGB -> RGB24 for libjxl input
    std::unique_ptr<uint8_t[]> final_rgb24(new uint8_t[(size_t)in_w * in_h * 3]);
    if (!final_rgb24) { tjDestroy(tj); return false; }

    clock_gettime(CLOCK_MONOTONIC, &t0);
    libyuv::ARGBToRGB24(argb_in, in_w * 4,
                        final_rgb24.get(), in_w * 3,
                        in_w, in_h);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    ms_convert += timespec_ms_diff(t0, t1);

    bool ok = encode_rgb_to_jxl_file(final_rgb24.get(), in_w, in_h, outPath, quality);

    tjDestroy(tj);
    return ok;
}

// ---------- STB fallback (decode -> RGBA -> resize -> encode as RGB) ----------
static bool stb_fallback(const uint8_t* data, size_t len, const char* outPath, int maxEdge, int quality,
                         long &ms_decode, long &ms_resize)
{
    ms_decode = ms_resize = 0;
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);

    int w=0,h=0,ch=0;
    unsigned char* px = stbi_load_from_memory(data, (int)len, &w, &h, &ch, 4);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    ms_decode = timespec_ms_diff(t0, t1);

    if (!px) {
        LOGW("stb: decode failed: %s", stbi_failure_reason());
        return false;
    }

    int out_w = w, out_h = h;
    unsigned char* resized = nullptr;
    if (maxEdge > 0) {
        int longEdge = (w > h) ? w : h;
        if (longEdge > maxEdge) {
            double scale = (double)maxEdge / (double)longEdge;
            out_w = (int)(w * scale + 0.5);
            out_h = (int)(h * scale + 0.5);

            resized = (unsigned char*)malloc((size_t)out_w * out_h * 4);
            if (!resized) { stbi_image_free(px); return false; }

            clock_gettime(CLOCK_MONOTONIC, &t0);
            stbir_resize_uint8(px, w, h, 0, resized, out_w, out_h, 0, 4);
            clock_gettime(CLOCK_MONOTONIC, &t1);
            ms_resize = timespec_ms_diff(t0, t1);
        }
    }

    const unsigned char* src = resized ? resized : px;
    std::unique_ptr<uint8_t[]> rgb24(new uint8_t[(size_t)out_w * out_h * 3]);
    if (!rgb24) {
        if (resized) free(resized);
        stbi_image_free(px);
        return false;
    }

    // drop alpha
    uint8_t* dst = rgb24.get();
    const unsigned char* s = src;
    for (int i=0;i<out_w*out_h;i++) {
        dst[0] = s[0];
        dst[1] = s[1];
        dst[2] = s[2];
        dst += 3;
        s += 4;
    }

    bool ok = encode_rgb_to_jxl_file(rgb24.get(), out_w, out_h, outPath, quality);

    if (resized) free(resized);
    stbi_image_free(px);
    return ok;
}

// ---------- Public convert function ----------
extern "C" bool convert_file_to_jxl(const char* inputPath, const char* outputPath, int maxEdge, int quality) {
    if (!inputPath || !outputPath) return false;
    std::vector<uint8_t> raw = read_file_bytes(inputPath);
    if (raw.empty()) {
        LOGE("Failed to read input: %s", inputPath);
        return false;
    }

    LOGI("convertSingle: in=%s out=%s", inputPath, outputPath);

    long ms_decode=0, ms_convert=0, ms_resize=0;
    bool fast_ok = fast_turbojpeg_libyuv(raw.data(), raw.size(), outputPath, maxEdge, quality, ms_decode, ms_convert, ms_resize);
    if (fast_ok) {
        LOGI("FAST PATH OK decode=%ld convert=%ld resize=%ld", ms_decode, ms_convert, ms_resize);
        return true;
    } else {
        LOGW("FAST PATH failed; fallback to stb");
    }

    long s_decode=0, s_resize=0;
    bool stb_ok = stb_fallback(raw.data(), raw.size(), outputPath, maxEdge, quality, s_decode, s_resize);
    if (stb_ok) {
        LOGI("STB PATH OK decode=%ld resize=%ld", s_decode, s_resize);
        return true;
    }

    LOGE("Both fast and stb paths failed for %s", inputPath);
    return false;
}

// ---------- JNI wrapper ----------
extern "C"
JNIEXPORT jboolean JNICALL
Java_org_fossify_gallery_jxl_JxlNative_convertSingle(JNIEnv* env, jclass /*clazz*/,
                                                     jstring jInputPath, jstring jOutputPath,
                                                     jint maxEdge, jint quality) {
    if (!jInputPath || !jOutputPath) return JNI_FALSE;
    const char* inPath = env->GetStringUTFChars(jInputPath, nullptr);
    const char* outPath = env->GetStringUTFChars(jOutputPath, nullptr);
    if (!inPath || !outPath) {
        if (inPath) env->ReleaseStringUTFChars(jInputPath, inPath);
        if (outPath) env->ReleaseStringUTFChars(jOutputPath, outPath);
        return JNI_FALSE;
    }
    bool ok = convert_file_to_jxl(inPath, outPath, (int)maxEdge, (int)quality);
    env->ReleaseStringUTFChars(jInputPath, inPath);
    env->ReleaseStringUTFChars(jOutputPath, outPath);
    return ok ? JNI_TRUE : JNI_FALSE;
}
