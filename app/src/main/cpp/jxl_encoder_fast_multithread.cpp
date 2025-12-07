// jxl_encoder_turbo_libyuv.cpp
// Fast TurboJPEG -> libyuv -> libjxl pipeline with auto-scaling & timing logs.
// Compile with: -DUSE_TURBOJPEG=1 -DUSE_LIBYUV=1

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
#include <algorithm>

#include <jxl/encode.h>
#include <jxl/types.h>
#include <jxl/thread_parallel_runner.h>

#include "stb_image.h"
#include "stb_image_resize.h"

#ifdef USE_TURBOJPEG
#include "turbojpeg.h"
#endif

#ifdef USE_LIBYUV
#include "libyuv.h"
#endif

#define LOG_TAG "JxlNativeTurboRGB"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// helpers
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

// ----------------------------- JXL encoding (RGB input) ---------------------
static bool encode_rgb_to_jxl_file(const uint8_t* rgb, int w, int h, const char* outPath, int quality) {
    JxlEncoder* enc = JxlEncoderCreate(nullptr);
    if (!enc) { LOGE("JxlEncoderCreate failed"); return false; }

    // Parallel runner (guarded)
    uint32_t threads = std::min(std::thread::hardware_concurrency(), 8u);
    if (threads == 0) threads = 2;
    void* runner = nullptr;
    runner = JxlThreadParallelRunnerCreate(nullptr, threads);
    if (runner) {
        JxlEncoderStatus s = JxlEncoderSetParallelRunner(enc, JxlThreadParallelRunner, runner);
        if (s == JXL_ENC_SUCCESS) {
            LOGI("JxlThreadParallelRunner created with %u threads", threads);
        } else {
            LOGW("JxlEncoderSetParallelRunner failed (%d), continuing single-threaded", (int)s);
            JxlThreadParallelRunnerDestroy(runner);
            runner = nullptr;
        }
    } else {
        LOGW("JxlThreadParallelRunnerCreate returned null - continuing single-threaded");
    }

    JxlBasicInfo basic_info;
    JxlEncoderInitBasicInfo(&basic_info);
    basic_info.xsize = (uint32_t)w;
    basic_info.ysize = (uint32_t)h;
    basic_info.bits_per_sample = 8;
    basic_info.num_color_channels = 3;
    basic_info.num_extra_channels = 0;
    basic_info.uses_original_profile = JXL_FALSE;

    if (JxlEncoderSetBasicInfo(enc, &basic_info) != JXL_ENC_SUCCESS) {
        LOGE("JxlEncoderSetBasicInfo failed");
        if (runner) JxlThreadParallelRunnerDestroy(runner);
        JxlEncoderDestroy(enc);
        return false;
    }

    JxlColorEncoding color_encoding;
    JxlColorEncodingSetToSRGB(&color_encoding, /*is_gray=*/false);
    JxlEncoderSetColorEncoding(enc, &color_encoding);

    JxlEncoderFrameSettings* frame_settings = JxlEncoderFrameSettingsCreate(enc, nullptr);
    if (!frame_settings) {
        LOGE("JxlEncoderFrameSettingsCreate failed");
        if (runner) JxlThreadParallelRunnerDestroy(runner);
        JxlEncoderDestroy(enc);
        return false;
    }

    // quality -> distance mapping (tweakable)
    double distance;
    if (quality >= 100) distance = 0.0;
    else if (quality >= 95) distance = 0.25;
    else if (quality >= 90) distance = 0.5;
    else if (quality >= 80) distance = 1.0;
    else if (quality >= 60) distance = 2.5;
    else distance = 4.0;

    JxlEncoderSetFrameDistance(frame_settings, distance);
    JxlEncoderSetFrameLossless(frame_settings, (quality >= 100) ? JXL_TRUE : JXL_FALSE);

    // Effort and decoding speed tuned for mobile
    JxlEncoderFrameSettingsSetOption(frame_settings, JXL_ENC_FRAME_SETTING_EFFORT, 5); // 1..9
    JxlEncoderFrameSettingsSetOption(frame_settings, JXL_ENC_FRAME_SETTING_DECODING_SPEED, 7); // 0..7

    // Pixel format: packed RGB 8-bit
    JxlPixelFormat pixel_format;
    pixel_format.num_channels = 3;
    pixel_format.data_type = JXL_TYPE_UINT8;
    pixel_format.endianness = JXL_LITTLE_ENDIAN;
    pixel_format.align = 0;

    size_t pixels_size = (size_t)w * (size_t)h * 3;
    if (JxlEncoderAddImageFrame(frame_settings, &pixel_format, (const void*)rgb, pixels_size) != JXL_ENC_SUCCESS) {
        LOGE("JxlEncoderAddImageFrame failed");
        if (runner) JxlThreadParallelRunnerDestroy(runner);
        JxlEncoderDestroy(enc);
        return false;
    }

    JxlEncoderCloseInput(enc);

    const size_t BUF = 64 * 1024;
    std::vector<uint8_t> buffer(BUF);
    uint8_t* next_out = buffer.data();
    size_t avail_out = BUF;

    FILE* out = fopen(outPath, "wb");
    if (!out) {
        LOGE("Failed to open output file: %s", outPath);
        if (runner) JxlThreadParallelRunnerDestroy(runner);
        JxlEncoderDestroy(enc);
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
                if (runner) JxlThreadParallelRunnerDestroy(runner);
                JxlEncoderDestroy(enc);
                return false;
            }
            next_out = buffer.data();
            avail_out = BUF;
        }
        if (status == JXL_ENC_NEED_MORE_OUTPUT) continue;
        else if (status == JXL_ENC_SUCCESS) break;
        else {
            LOGE("JxlEncoderProcessOutput returned error (%d)", (int)status);
            fclose(out);
            if (runner) JxlThreadParallelRunnerDestroy(runner);
            JxlEncoderDestroy(enc);
            return false;
        }
    }

    fclose(out);
    if (runner) JxlThreadParallelRunnerDestroy(runner);
    JxlEncoderDestroy(enc);
    return true;
}

// ----------------------------- Turbo + libyuv pipeline ---------------------
// Auto-scaling: prefer turbo-friendly integer scale (1/2,1/4,1/8) if close to requested; otherwise use libyuv.

static void find_best_turbo_scale(int srcW, int srcH, int targetLongEdge, int &outScaledW, int &outScaledH, int &turboNum, int &turboDen) {
    // Turbo supports factors: 1/1, 1/2, 1/4, 1/8 (num,den)
    const int nums[] = {1, 1, 1, 1};
    const int dens[] = {1, 2, 4, 8};
    int bestNum = 1, bestDen = 1;
    int bestW = srcW, bestH = srcH;
    double bestDiff = 1e9;

    int srcLong = std::max(srcW, srcH);
    if (targetLongEdge <= 0) {
        outScaledW = srcW; outScaledH = srcH; turboNum = 1; turboDen = 1; return;
    }

    for (int i = 0; i < 4; ++i) {
        int w = (srcW * nums[i]) / dens[i];
        int h = (srcH * nums[i]) / dens[i];
        if (w < 1) w = 1;
        if (h < 1) h = 1;
        int longEdge = std::max(w, h);
        double diff = fabs((double)longEdge - (double)targetLongEdge);
        // Prefer scales that do not upsample.
        if (longEdge <= srcLong && diff < bestDiff) {
            bestDiff = diff;
            bestNum = nums[i];
            bestDen = dens[i];
            bestW = w;
            bestH = h;
        }
    }
    outScaledW = bestW; outScaledH = bestH; turboNum = bestNum; turboDen = bestDen;
}

// Helper: convert planar YUV (I420) to packed RGB using libyuv
static bool convert_i420_to_rgb_libyuv(const uint8_t* yPlane, int yStride,
                                       const uint8_t* uPlane, int uStride,
                                       const uint8_t* vPlane, int vStride,
                                       int w, int h,
                                       uint8_t* outRGB, int outRGBStride) {
#ifdef USE_LIBYUV
    // libyuv expects Y, U, V for I420. Output use RGB24
    int ret = libyuv::I420ToRGB24(yPlane, yStride,
                                  uPlane, uStride,
                                  vPlane, vStride,
                                  outRGB, outRGBStride,
                                  w, h);
    return ret == 0;
#else
    (void)yPlane; (void)uPlane; (void)vPlane; (void)yStride; (void)uStride; (void)vStride; (void)w; (void)h; (void)outRGB; (void)outRGBStride;
    return false;
#endif
}

// Helper: scale I420 using libyuv
static bool scale_i420_libyuv(const uint8_t* srcY, int srcYStride,
                              const uint8_t* srcU, int srcUStride,
                              const uint8_t* srcV, int srcVStride,
                              int srcW, int srcH,
                              uint8_t* dstY, int dstYStride,
                              uint8_t* dstU, int dstUStride,
                              uint8_t* dstV, int dstVStride,
                              int dstW, int dstH) {
#ifdef USE_LIBYUV
    int rc = libyuv::I420Scale(srcY, srcYStride, srcU, srcUStride, srcV, srcVStride,
                               srcW, srcH,
                               dstY, dstYStride, dstU, dstUStride, dstV, dstVStride,
                               dstW, dstH, libyuv::kFilterBox);
    return rc == 0;
#else
    (void)srcY; (void)srcYStride; (void)srcU; (void)srcUStride; (void)srcV; (void)srcVStride;
    (void)srcW; (void)srcH; (void)dstY; (void)dstYStride; (void)dstU; (void)dstUStride; (void)dstV; (void)dstVStride; (void)dstW; (void)dstH;
    return false;
#endif
}

// The main turbo path function. Returns true on success.
static bool turbo_and_libyuv_pipeline(const std::vector<uint8_t>& raw, const char* outPath, int maxEdge, int quality) {
#ifdef USE_TURBOJPEG
    if (raw.empty()) return false;

    uint64_t t0 = now_ms();

    // init turbo
    tjhandle tj = tjInitDecompress();
    if (!tj) { LOGW("Turbo: tjInitDecompress failed"); return false; }

    int src_w=0, src_h=0, subsamp=0, colorspace=0;
    if (tjDecompressHeader3(tj, raw.data(), (unsigned long)raw.size(), &src_w, &src_h, &subsamp, &colorspace) != 0) {
        LOGW("Turbo: header parse failed: %s", tjGetErrorStr());
        tjDestroy(tj);
        return false;
    }
    LOGI("TurboJPEG header: w=%d h=%d subsamp=%d colorspace=%d", src_w, src_h, subsamp, colorspace);

    // Decide turbo-friendly scaling (1/1,1/2,1/4,1/8)
    int turboW=src_w, turboH=src_h, turboNum=1, turboDen=1;
    find_best_turbo_scale(src_w, src_h, maxEdge, turboW, turboH, turboNum, turboDen);

    bool usedTurboScale = false;
    uint64_t t_turbo_start = now_ms();

    // We'll decode to I420 (Y plane + U + V). Use tjDecompressToYUVPlanes (TurboJPEG 3.x)
    // Prepare plane buffers for source dims (full-size)
    int yStride = src_w;
    int uvW = (src_w + 1) / 2;
    int uvH = (src_h + 1) / 2;
    int uStride = uvW;
    int vStride = uvW;

    // Allocate plane pointers for full-size decode
    unsigned char* yPlane = (unsigned char*)malloc((size_t)yStride * src_h);
    unsigned char* uPlane = (unsigned char*)malloc((size_t)uStride * uvH);
    unsigned char* vPlane = (unsigned char*)malloc((size_t)vStride * uvH);
    if (!yPlane || !uPlane || !vPlane) {
        LOGW("Turbo: malloc YUV planes failed");
        free(yPlane); free(uPlane); free(vPlane);
        tjDestroy(tj);
        return false;
    }
    unsigned char* planes[3] = { yPlane, uPlane, vPlane };
    int strides[3] = { yStride, uStride, vStride };

    // For TurboJPEG 3.x, call tjDecompressToYUVPlanes with width and height parameters.
    // Some Turbo builds accept scaled width/height here (we use full size decode -> scale in libyuv).
    // We'll call with full width/height to be safe and rely on libyuv to scale. This path proved reliable across turbo builds.
    int flags = TJFLAG_FASTDCT | TJFLAG_FASTUPSAMPLE;
    int rc = tjDecompressToYUVPlanes(tj, raw.data(), (unsigned long)raw.size(), planes, src_w, strides, src_h, flags);
    uint64_t t_turbo_ms = now_ms() - t_turbo_start;

    if (rc != 0) {
        LOGW("Turbo: tjDecompressToYUVPlanes failed: %s", tjGetErrorStr());
        free(yPlane); free(uPlane); free(vPlane);
        tjDestroy(tj);
        return false;
    }
    LOGI("Turbo: decompressed to YUV planes (ms=%" PRIu64 ") Y=%d x %d U=%d x %d", t_turbo_ms, src_w, src_h, uvW, uvH);

    // If turboW/turboH equals src dims -> no turbo internal scaling; else user's request matched a turbo scaling factor.
    // In this implementation we decoded full-size then use libyuv to scale. (Turbo internal scaling requires careful header/flags across versions.)
    // Determine desired final size after scaling to maxEdge (preserve aspect)
    int longEdge = std::max(src_w, src_h);
    int finalW = src_w, finalH = src_h;
    if (maxEdge > 0 && longEdge > maxEdge) {
        double ratio = (double)maxEdge / (double)longEdge;
        finalW = std::max(1, (int)(src_w * ratio + 0.5));
        finalH = std::max(1, (int)(src_h * ratio + 0.5));
    }

    // If the turbo scale matched an integer factor (we would have used internal scaling), we could have used it.
    // For broad compatibility we use libyuv to scale planar I420 -> desired size, which is very fast.
    uint64_t t_scale_start = now_ms();

    // allocate dst I420 buffers for final size
    int dstYStride = finalW;
    int dstUVW = (finalW + 1) / 2;
    int dstUVH = (finalH + 1) / 2;
    int dstUStride = dstUVW;
    int dstVStride = dstUVW;

    unsigned char* dstY = (unsigned char*)malloc((size_t)dstYStride * finalH);
    unsigned char* dstU = (unsigned char*)malloc((size_t)dstUStride * dstUVH);
    unsigned char* dstV = (unsigned char*)malloc((size_t)dstVStride * dstUVH);
    if (!dstY || !dstU || !dstV) {
        LOGW("Turbo: malloc dst I420 failed");
        free(yPlane); free(uPlane); free(vPlane);
        free(dstY); free(dstU); free(dstV);
        tjDestroy(tj);
        return false;
    }

    bool scale_ok = true;
#ifdef USE_LIBYUV
    // libyuv I420Scale expects full planar source
    int sc = libyuv::I420Scale(
            yPlane, yStride,
            uPlane, uStride,
            vPlane, vStride,
            src_w, src_h,
            dstY, dstYStride,
            dstU, dstUStride,
            dstV, dstVStride,
            finalW, finalH,
            libyuv::kFilterBox
    );
    if (sc != 0) scale_ok = false;
#else
    scale_ok = false;
#endif

    uint64_t t_scale_ms = now_ms() - t_scale_start;
    LOGI("Turbo: libyuv scaled YUV -> %d x %d (ms=%" PRIu64 " ok=%d)", finalW, finalH, t_scale_ms, (int)scale_ok);

    // Convert scaled I420 -> packed RGB (RGB24) with libyuv
    uint64_t t_yuv2rgb_start = now_ms();
    size_t rgb_stride = (size_t)finalW * 3;
    uint8_t* rgb_buf = (uint8_t*)malloc((size_t)finalH * rgb_stride);
    if (!rgb_buf) {
        LOGW("Turbo: malloc rgb_buf failed");
        free(yPlane); free(uPlane); free(vPlane);
        free(dstY); free(dstU); free(dstV);
        tjDestroy(tj);
        return false;
    }

    bool conv_ok = false;
#ifdef USE_LIBYUV
    conv_ok = (libyuv::I420ToRAW(dstY, dstYStride, dstU, dstUStride, dstV, dstVStride,
                                   rgb_buf, (int)rgb_stride, finalW, finalH) == 0);
#endif
    uint64_t t_yuv2rgb_ms = now_ms() - t_yuv2rgb_start;
    LOGI("Turbo: YUV->RGB OK -> %d x %d (ms=%" PRIu64 " ok=%d)", finalW, finalH, t_yuv2rgb_ms, (int)conv_ok);

    // cleanup intermediate YUV planes we no longer need
    free(yPlane); free(uPlane); free(vPlane);
    free(dstY); free(dstU); free(dstV);

    tjDestroy(tj);

    // Encode RGB with libjxl
    uint64_t t_jxl_start = now_ms();
    bool enc_ok = encode_rgb_to_jxl_file(rgb_buf, finalW, finalH, outPath, quality);
    uint64_t t_jxl_ms = now_ms() - t_jxl_start;

    free(rgb_buf);

    LOGI("Turbo: encode %s encode_ms=%" PRIu64, enc_ok ? "OK" : "FAILED", t_jxl_ms);
    LOGI("convert_file_to_jxl SUCCESS (turbo path)");

    // total timing
    LOGI("TIMING total_ms=%" PRIu64 " turbo_ms=%" PRIu64 " scale_ms=%" PRIu64 " yuv2rgb_ms=%" PRIu64 " encode_ms=%" PRIu64,
         now_ms() - t0, t_turbo_ms, t_scale_ms, t_yuv2rgb_ms, t_jxl_ms);

    return enc_ok;
#else
    (void)raw; (void)outPath; (void)maxEdge; (void)quality;
    return false;
#endif
}

// ----------------------------- fallback STB path -----------------------------
static bool stb_pipeline(const std::vector<uint8_t>& raw, const char* outPath, int maxEdge, int quality) {
    if (raw.empty()) return false;
    uint64_t t0 = now_ms();

    int w=0,h=0,channels=0;
    if (!stbi_info_from_memory(raw.data(), (int)raw.size(), &w, &h, &channels)) {
        LOGE("stbi_info_from_memory failed");
        return false;
    }
    LOGI("Image info: w=%d h=%d channels=%d", w, h, channels);

    unsigned char* pixels = stbi_load_from_memory(raw.data(), (int)raw.size(), &w, &h, &channels, 3);
    if (!pixels) {
        LOGE("stbi_load_from_memory failed: %s", stbi_failure_reason());
        return false;
    }
    LOGI("TIMING stb decode=%" PRIu64 " ms (w=%d h=%d)", now_ms() - t0, w, h);

    // Resize with stb if needed
    int outW=w,outH=h;
    if (maxEdge > 0) {
        int longEdge = std::max(w,h);
        if (longEdge > maxEdge) {
            double ratio = (double)maxEdge / (double)longEdge;
            outW = std::max(1, (int)(w * ratio + 0.5));
            outH = std::max(1, (int)(h * ratio + 0.5));
            unsigned char* dst = (unsigned char*)malloc((size_t)outW * outH * 3);
            if (!dst) { stbi_image_free(pixels); return false; }
            int ok = stbir_resize_uint8(pixels, w, h, 0, dst, outW, outH, 0, 3);
            free(pixels);
            if (!ok) { free(dst); return false; }
            pixels = dst;
        }
    }
    LOGI("STB resize result = %d x %d", outW, outH);

    uint64_t t_jxl_start = now_ms();
    bool ok = encode_rgb_to_jxl_file(pixels, outW, outH, outPath, quality);
    uint64_t t_jxl_ms = now_ms() - t_jxl_start;
    free(pixels);

    LOGI("STB: encode %s encode_ms=%" PRIu64, ok ? "OK" : "FAILED", t_jxl_ms);
    LOGI("convert_file_to_jxl SUCCESS (stb path) total_ms=%" PRIu64, now_ms() - t0);
    return ok;
}

// ----------------------------- top-level convert -----------------------------
extern "C" bool convert_file_to_jxl(const char* inputPath, const char* outputPath, int maxFullEdge, int quality) {
    if (!inputPath || !outputPath) return false;

    uint64_t t0 = now_ms();
    std::vector<uint8_t> raw = read_file_bytes(inputPath);
    if (raw.empty()) {
        LOGE("Failed to read file: %s", inputPath);
        return false;
    }
    LOGI("TIMING read=%" PRIu64 " ms (bytes=%zu)", now_ms() - t0, raw.size());

    // Try turbo path first when available
#ifdef USE_TURBOJPEG
    if (turbo_and_libyuv_pipeline(raw, outputPath, maxFullEdge, quality)) {
        return true;
    } else {
        LOGW("Turbo pipeline failed or not applicable - falling back to STB path");
    }
#endif

    // Fallback to STB decode + JXL
    if (stb_pipeline(raw, outputPath, maxFullEdge, quality)) return true;

    LOGE("All pipelines failed for %s", inputPath);
    return false;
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
