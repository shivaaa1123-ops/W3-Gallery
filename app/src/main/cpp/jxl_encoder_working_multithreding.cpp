// jxl_encoder.cpp
// Fast libjxl encoder with multithreading + optional turbojpeg / libyuv fast path.
// Provides:
//   extern "C" bool convert_file_to_jxl(const char* in, const char* out, int maxEdge, int quality);
//   JNI: Java_org_fossify_gallery_jxl_JxlNative_convertSingle(...)

#include <jni.h>
#include <android/log.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>
#include <string>
#include <thread>
#include <ctime>
#include <cerrno>
#include <inttypes.h>

#include <jxl/encode.h>
#include <jxl/types.h>
#include <jxl/thread_parallel_runner.h>
#include <jxl/thread_parallel_runner_cxx.h>

// stb (always used as fallback)
#include "stb_image.h"
#include "stb_image_resize.h"
#include "stb_image_write.h"

// Optionally enable turbojpeg fast path - define USE_TURBOJPEG in CMake to enable
#ifdef USE_TURBOJPEG
#include "turbojpeg.h"
#endif

// Optionally enable libyuv fast scale/convert - define USE_LIBYUV in CMake to enable
#ifdef USE_LIBYUV
#include "libyuv.h"
#endif

#define LOG_TAG "JxlNativeEncFast"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ----------------------------- helpers -------------------------------------

static inline uint64_t now_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ull + (uint64_t)(ts.tv_nsec / 1000000ull);
}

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
    if (r != (size_t)s) {
        out.clear();
    }
    return out;
}

static bool write_file_bytes(const char* path, const uint8_t* data, size_t len) {
    FILE* f = fopen(path, "wb");
    if (!f) return false;
    size_t w = fwrite(data, 1, len, f);
    fclose(f);
    return w == len;
}

// resize RGBA using stb (fallback) or libyuv if available
static unsigned char* resize_rgba(const unsigned char* src, int w, int h, int nw, int nh) {
#ifdef USE_LIBYUV
    // libyuv expects ARGB or ABGR etc. We decoded into RGBA/TJPF_RGBA ordering.
    // libyuv has ScalePlane but easiest is to use ARGB conversion helpers if needed.
    // For simplicity use ConvertToARGB + ARGBScale + ARGBToRGBA if needed.
    uint8_t* tmp_argb = (uint8_t*)malloc((size_t)w * h * 4);
    if (!tmp_argb) return nullptr;
    // Convert RGBA (R G B A) to ARGB (A R G B) in-place
    for (int i = 0; i < w * h; ++i) {
        int si = i * 4;
        tmp_argb[si + 0] = src[si + 3]; // A
        tmp_argb[si + 1] = src[si + 0]; // R
        tmp_argb[si + 2] = src[si + 1]; // G
        tmp_argb[si + 3] = src[si + 2]; // B
    }
    uint8_t* out_argb = (uint8_t*)malloc((size_t)nw * nh * 4);
    if (!out_argb) { free(tmp_argb); return nullptr; }
    int res = libyuv::ARGBScale(tmp_argb, w * 4, w, h, out_argb, nw * 4, nw, nh, libyuv::kFilterBilinear);
    free(tmp_argb);
    if (res != 0) { free(out_argb); return nullptr; }
    // Convert ARGB back to RGBA
    unsigned char* final = (unsigned char*)malloc((size_t)nw * nh * 4);
    if (!final) { free(out_argb); return nullptr; }
    for (int i = 0; i < nw * nh; ++i) {
        int di = i * 4;
        final[di + 0] = out_argb[di + 1]; // R
        final[di + 1] = out_argb[di + 2]; // G
        final[di + 2] = out_argb[di + 3]; // B
        final[di + 3] = out_argb[di + 0]; // A
    }
    free(out_argb);
    return final;
#else
    unsigned char* dst = (unsigned char*)malloc((size_t)nw * nh * 4);
    if (!dst) return nullptr;
    int ok = stbir_resize_uint8(src, w, h, 0, dst, nw, nh, 0, 4);
    if (!ok) {
        free(dst);
        return nullptr;
    }
    return dst;
#endif
}

// If requested maxEdge <= 0: copy; if resize needed, compute target keeping aspect ratio,
// call libyuv/stb resize helper above.
static unsigned char* maybe_resize_rgba(const unsigned char* src, int w, int h, int maxEdge, int* outW, int* outH) {
    if (maxEdge <= 0) {
        size_t sz = (size_t)w * (size_t)h * 4;
        unsigned char* copy = (unsigned char*)malloc(sz);
        if (!copy) return nullptr;
        memcpy(copy, src, sz);
        *outW = w; *outH = h;
        return copy;
    }
    int longEdge = (w > h) ? w : h;
    if (longEdge <= maxEdge) {
        size_t sz = (size_t)w * (size_t)h * 4;
        unsigned char* copy = (unsigned char*)malloc(sz);
        if (!copy) return nullptr;
        memcpy(copy, src, sz);
        *outW = w; *outH = h;
        return copy;
    }
    double ratio = (double)maxEdge / (double)longEdge;
    int nw = (int)(w * ratio + 0.5);
    int nh = (int)(h * ratio + 0.5);
    unsigned char* dst = resize_rgba(src, w, h, nw, nh);
    if (!dst) return nullptr;
    *outW = nw; *outH = nh;
    return dst;
}

// ----------------------------- JXL encode (v0.11-style) with parallel runner ---------------------

static bool encode_rgba_to_jxl_file(const uint8_t* rgba, int w, int h, const char* outPath, int quality) {
    // Create encoder
    JxlEncoder* enc = JxlEncoderCreate(nullptr);
    if (!enc) {
        LOGE("JxlEncoderCreate failed");
        return false;
    }

    // Setup parallel runner (C wrapper)
    uint32_t threads = std::thread::hardware_concurrency();
    if (threads == 0) threads = 4;
    void* runner = JxlThreadParallelRunnerCreate(nullptr, threads);
    if (!runner) {
        LOGW("JxlThreadParallelRunnerCreate failed - continuing single-threaded");
    } else {
        JxlEncoderStatus s = JxlEncoderSetParallelRunner(enc, JxlThreadParallelRunner, runner);
        if (s != JXL_ENC_SUCCESS) {
            LOGW("JxlEncoderSetParallelRunner failed (%d) - continuing single-threaded", (int)s);
            JxlThreadParallelRunnerDestroy(runner);
            runner = nullptr;
        } else {
            LOGI("Using JxlThreadParallelRunner with %u threads", threads);
        }
    }

    // Basic info
    JxlBasicInfo basic_info;
    JxlEncoderInitBasicInfo(&basic_info);
    basic_info.xsize = (uint32_t)w;
    basic_info.ysize = (uint32_t)h;
    basic_info.bits_per_sample = 8;
    basic_info.exponent_bits_per_sample = 0;
    basic_info.uses_original_profile = JXL_FALSE;
    // alpha channel present (RGBA), set channels explicitly:
    basic_info.num_color_channels = 3;
    basic_info.num_extra_channels = 1; // alpha

    if (JxlEncoderSetBasicInfo(enc, &basic_info) != JXL_ENC_SUCCESS) {
        LOGE("JxlEncoderSetBasicInfo failed");
        if (runner) JxlThreadParallelRunnerDestroy(runner);
        JxlEncoderDestroy(enc);
        return false;
    }

    // Color encoding
    JxlColorEncoding color_encoding;
    JxlColorEncodingSetToSRGB(&color_encoding, /*is_gray=*/false);
    JxlEncoderSetColorEncoding(enc, &color_encoding);

    // Frame settings
    JxlEncoderFrameSettings* frame_settings = JxlEncoderFrameSettingsCreate(enc, nullptr);
    if (!frame_settings) {
        LOGE("JxlEncoderFrameSettingsCreate failed");
        if (runner) JxlThreadParallelRunnerDestroy(runner);
        JxlEncoderDestroy(enc);
        return false;
    }

    // Map quality -> distance
    double distance;
    if (quality >= 95) distance = 0.25;
    else if (quality >= 90) distance = 0.5;
    else if (quality >= 80) distance = 1.0;
    else if (quality >= 60) distance = 2.5;
    else distance = 4.0;

    JxlEncoderSetFrameDistance(frame_settings, distance);

    // Pixel format: interleaved RGBA 8-bit
    JxlPixelFormat pixel_format;
    pixel_format.num_channels = 4;
    pixel_format.data_type = JXL_TYPE_UINT8;
    pixel_format.endianness = JXL_LITTLE_ENDIAN;
    pixel_format.align = 0;

    size_t pixels_size = (size_t)w * (size_t)h * 4;
    if (JxlEncoderAddImageFrame(frame_settings, &pixel_format, (const void*)rgba, pixels_size) != JXL_ENC_SUCCESS) {
        LOGE("JxlEncoderAddImageFrame failed");
        JxlEncoderDestroy(enc);
        if (runner) JxlThreadParallelRunnerDestroy(runner);
        return false;
    }

    JxlEncoderCloseInput(enc);

    // Output loop
    const size_t BUF = 64 * 1024;
    std::vector<uint8_t> buffer(BUF);
    uint8_t* next_out = buffer.data();
    size_t avail_out = BUF;

    FILE* out = fopen(outPath, "wb");
    if (!out) {
        LOGE("Failed to open output file: %s", outPath);
        JxlEncoderDestroy(enc);
        if (runner) JxlThreadParallelRunnerDestroy(runner);
        return false;
    }

    while (true) {
        JxlEncoderStatus status = JxlEncoderProcessOutput(enc, &next_out, &avail_out);

        size_t produced = BUF - avail_out;
        if (produced > 0) {
            size_t wrote = fwrite(buffer.data(), 1, produced, out);
            if (wrote != produced) {
                LOGE("Failed to write output bytes");
                fclose(out);
                JxlEncoderDestroy(enc);
                if (runner) JxlThreadParallelRunnerDestroy(runner);
                return false;
            }
            // reset buffer pointers after writing
            next_out = buffer.data();
            avail_out = BUF;
        }

        if (status == JXL_ENC_NEED_MORE_OUTPUT) {
            continue;
        } else if (status == JXL_ENC_SUCCESS) {
            break;
        } else {
            LOGE("JxlEncoderProcessOutput returned error (%d)", (int)status);
            fclose(out);
            JxlEncoderDestroy(enc);
            if (runner) JxlThreadParallelRunnerDestroy(runner);
            return false;
        }
    }

    fclose(out);
    JxlEncoderDestroy(enc);
    if (runner) JxlThreadParallelRunnerDestroy(runner);
    return true;
}

// ----------------------------- convert_file_to_jxl ---------------------------
// Attempt fast path: turbojpeg -> optional libyuv scaling -> encode
// Fallback: stb_image decode -> stb resize -> encode

extern "C" bool convert_file_to_jxl(const char* inputPath, const char* outputPath, int maxFullEdge, int quality) {
    if (!inputPath || !outputPath) return false;

    uint64_t t0 = now_ms();

    std::vector<uint8_t> raw = read_file_bytes(inputPath);
    if (raw.empty()) {
        LOGE("Failed to read file: %s", inputPath);
        return false;
    }

    LOGI("TIMING read=%" PRIu64 " ms (bytes=%zu)", now_ms() - t0, raw.size());

    // We'll try turbojpeg fast path first if available
#ifdef USE_TURBOJPEG
    bool fast_ok = false;
    {
        uint64_t t_fast_start = now_ms();
#ifdef USE_TURBOJPEG
        tjhandle tj = tjInitDecompress();
        if (tj) {
            int src_w=0, src_h=0, jpeg_subsamp=0, jpeg_colorspace=0;
            // tjDecompressHeader3 signature: (tjhandle, const unsigned char*, unsigned long, int*, int*, int*, int*)
            if (tjDecompressHeader3(tj, raw.data(), (unsigned long)raw.size(), &src_w, &src_h, &jpeg_subsamp, &jpeg_colorspace) == 0) {
                LOGI("FAST PATH: turbojpeg header ok w=%d h=%d subsamp=%d colorspace=%d", src_w, src_h, jpeg_subsamp, jpeg_colorspace);
                // We want RGBA pixels
                size_t src_pixels = (size_t)src_w * src_h * 4;
                unsigned char* rgba = (unsigned char*)malloc(src_pixels);
                if (rgba) {
                    // Decompress to RGBA
                    int tjpf = TJPF_RGBA;
                    int flags = 0;
                    int pitch = src_w * 4;
                    int dec_res = tjDecompress2(tj, raw.data(), (unsigned long)raw.size(), rgba, src_w, pitch, src_h, tjpf, flags);
                    if (dec_res == 0) {
                        // Possibly resize
                        int outW = src_w, outH = src_h;
                        unsigned char* to_encode = maybe_resize_rgba(rgba, src_w, src_h, maxFullEdge, &outW, &outH);
                        if (to_encode) {
                            uint64_t t_enc_start = now_ms();
                            bool enc_ok = encode_rgba_to_jxl_file(to_encode, outW, outH, outputPath, quality);
                            uint64_t t_enc_ms = now_ms() - t_enc_start;
                            if (enc_ok) {
                                LOGI("FAST PATH OK decode=%" PRIu64 " convert=%" PRIu64 " resize=%d",
                                     now_ms() - t_fast_start, t_enc_ms, (int)((outW<<16)|outH));
                                free(to_encode);
                                free(rgba);
                                tjDestroy(tj);
                                fast_ok = true;
                            } else {
                                LOGW("FAST PATH: encode returned false");
                                free(to_encode);
                            }
                        } else {
                            LOGW("FAST PATH: resize failed (fallthrough to stb)");
                            free(rgba);
                        }
                    } else {
                        LOGW("FAST PATH: tjDecompress2 failed (%d): %s", dec_res, tjGetErrorStr());
                        free(rgba);
                    }
                } else {
                    LOGW("FAST PATH: malloc rgba failed");
                }
            } else {
                // header parse failed
                LOGW("FAST PATH: turbojpeg header parse failed");
            }
            tjDestroy(tj);
        } else {
            LOGW("FAST PATH: tjInitDecompress failed");
        }
#endif
    }

    if (fast_ok) {
        LOGI("convert_file_to_jxl SUCCESS (fast path)");
        return true;
    }
    // otherwise fall through to stb path
#endif // USE_TURBOJPEG

    // ----------------- STB fallback path -----------------
    uint64_t t_decode_start = now_ms();
    int w=0,h=0,channels=0;
    if (!stbi_info_from_memory(raw.data(), (int)raw.size(), &w, &h, &channels)) {
        LOGE("stbi_info_from_memory failed for %s", inputPath);
        return false;
    }
    LOGI("Image info: w=%d h=%d channels=%d", w, h, channels);

    unsigned char* pixels = stbi_load_from_memory(raw.data(), (int)raw.size(), &w, &h, &channels, 4);
    if (!pixels) {
        LOGE("stbi_load_from_memory failed for %s: %s", inputPath, stbi_failure_reason());
        return false;
    }
    uint64_t t_decode_ms = now_ms() - t_decode_start;
    LOGI("TIMING decode=%" PRIu64 " ms", t_decode_ms);

    int outW = w, outH = h;
    unsigned char* scaled = maybe_resize_rgba(pixels, w, h, maxFullEdge, &outW, &outH);
    stbi_image_free(pixels);
    if (!scaled) {
        LOGE("resize_rgba_if_needed failed for %s", inputPath);
        return false;
    }

    uint64_t t_encode_start = now_ms();
    bool ok = encode_rgba_to_jxl_file(scaled, outW, outH, outputPath, quality);
    uint64_t t_encode_ms = now_ms() - t_encode_start;
    free(scaled);

    if (!ok) {
        LOGE("encode_rgba_to_jxl_file failed for %s -> %s", inputPath, outputPath);
        return false;
    }

    LOGI("convert_file_to_jxl SUCCESS total_ms=%" PRIu64 " encode_ms=%" PRIu64,
         now_ms() - t0, t_encode_ms);
    return true;
}

// ----------------------------- JNI wrapper ---------------------------------

extern "C"
JNIEXPORT jboolean JNICALL
Java_org_fossify_gallery_jxl_JxlNative_convertSingle(
        JNIEnv* env, jclass /*clazz*/,
        jstring jInputPath, jstring jOutputPath,
        jint maxEdge, jint quality
) {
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
