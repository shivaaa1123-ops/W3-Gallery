// jxl_encoder_turbo_libyuv_optimized.cpp
// Fast TurboJPEG -> libyuv -> libjxl pipeline with auto-scaling, multi-threading & timing logs.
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
#include <future>
#include <queue>
#include <condition_variable>
#include <memory>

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

// ----------------------------- Thread Pool -----------------------------
class ThreadPool {
private:
    std::vector<std::thread> workers;
    std::queue<std::function<void()>> tasks;
    std::mutex queue_mutex;
    std::condition_variable condition;
    bool stop;

public:
    ThreadPool(size_t threads) : stop(false) {
        for(size_t i = 0; i < threads; ++i) {
            workers.emplace_back([this] {
                for(;;) {
                    std::function<void()> task;
                    {
                        std::unique_lock<std::mutex> lock(this->queue_mutex);
                        this->condition.wait(lock, [this]{ return this->stop || !this->tasks.empty(); });
                        if(this->stop && this->tasks.empty()) return;
                        task = std::move(this->tasks.front());
                        this->tasks.pop();
                    }
                    task();
                }
            });
        }
    }

    template<class F, class... Args>
    auto enqueue(F&& f, Args&&... args) -> std::future<typename std::result_of<F(Args...)>::type> {
        using return_type = typename std::result_of<F(Args...)>::type;
        auto task = std::make_shared<std::packaged_task<return_type()>>(
                std::bind(std::forward<F>(f), std::forward<Args>(args)...)
        );
        std::future<return_type> res = task->get_future();
        {
            std::unique_lock<std::mutex> lock(queue_mutex);
            if(stop) throw std::runtime_error("enqueue on stopped ThreadPool");
            tasks.emplace([task](){ (*task)(); });
        }
        condition.notify_one();
        return res;
    }

    ~ThreadPool() {
        {
            std::unique_lock<std::mutex> lock(queue_mutex);
            stop = true;
        }
        condition.notify_all();
        for(std::thread &worker: workers) worker.join();
    }
};

// Global thread pool
static std::unique_ptr<ThreadPool> g_thread_pool;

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

// ----------------------------- Optimized JXL encoding (RGB input) ---------------------
static bool encode_rgb_to_jxl_file_optimized(const uint8_t* rgb, int w, int h, const char* outPath, int quality) {
    JxlEncoder* enc = JxlEncoderCreate(nullptr);
    if (!enc) { LOGE("JxlEncoderCreate failed"); return false; }

    // Parallel runner with optimized thread count for mobile
    uint32_t threads = std::min(std::thread::hardware_concurrency(), 4u);
    if (threads == 0) threads = 2;
    void* runner = nullptr;

    if (threads > 1) {
        runner = JxlThreadParallelRunnerCreate(nullptr, threads);
        if (runner) {
            JxlEncoderStatus s = JxlEncoderSetParallelRunner(enc, JxlThreadParallelRunner, runner);
            if (s == JXL_ENC_SUCCESS) {
                LOGI("JxlThreadParallelRunner created with %u threads", threads);
            } else {
                LOGW("JxlEncoderSetParallelRunner failed, continuing single-threaded");
                JxlThreadParallelRunnerDestroy(runner);
                runner = nullptr;
            }
        }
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

    // Optimized quality -> distance mapping for speed
    double distance;
    if (quality >= 95) distance = 0.1;      // Near-lossless
    else if (quality >= 90) distance = 0.5; // High quality
    else if (quality >= 80) distance = 1.0; // Good quality
    else distance = 2.0;                    // Lower quality (faster)

    JxlEncoderSetFrameDistance(frame_settings, distance);
    JxlEncoderSetFrameLossless(frame_settings, (quality >= 100) ? JXL_TRUE : JXL_FALSE);

    // Speed-optimized settings
    JxlEncoderFrameSettingsSetOption(frame_settings, JXL_ENC_FRAME_SETTING_EFFORT, 3); // Reduced from 5 to 3
    JxlEncoderFrameSettingsSetOption(frame_settings, JXL_ENC_FRAME_SETTING_DECODING_SPEED, 4); // Increased from 7 to 4
    JxlEncoderFrameSettingsSetOption(frame_settings, JXL_ENC_FRAME_SETTING_MODULAR_GROUP_SIZE, 2); // Smaller groups for faster processing
    JxlEncoderFrameSettingsSetOption(frame_settings, JXL_ENC_FRAME_SETTING_MODULAR_PREDICTOR, 1); // Faster predictor
    JxlEncoderFrameSettingsSetOption(frame_settings, JXL_ENC_FRAME_SETTING_EPF, 3);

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

    // Larger buffer for better throughput
    const size_t BUF = 256 * 1024; // Increased from 64KB to 256KB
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

    // Stream processing with larger chunks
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

// Enhanced TurboJPEG pipeline with optimizations
static bool turbo_and_libyuv_pipeline_optimized(const std::vector<uint8_t>& raw, const char* outPath, int maxEdge, int quality) {
#ifdef USE_TURBOJPEG
    if (raw.empty()) return false;

    uint64_t t0 = now_ms();

    // init turbo with faster flags
    tjhandle tj = tjInitDecompress();
    if (!tj) { LOGW("Turbo: tjInitDecompress failed"); return false; }

    int src_w=0, src_h=0, subsamp=0, colorspace=0;
    if (tjDecompressHeader3(tj, raw.data(), (unsigned long)raw.size(), &src_w, &src_h, &subsamp, &colorspace) != 0) {
        LOGW("Turbo: header parse failed: %s", tjGetErrorStr());
        tjDestroy(tj);
        return false;
    }
    LOGI("TurboJPEG header: w=%d h=%d subsamp=%d colorspace=%d", src_w, src_h, subsamp, colorspace);

    // Decide turbo-friendly scaling with preference for faster factors
    int turboW=src_w, turboH=src_h, turboNum=1, turboDen=1;
    find_best_turbo_scale(src_w, src_h, maxEdge, turboW, turboH, turboNum, turboDen);

    uint64_t t_turbo_start = now_ms();

    // Use faster decompression with minimal processing
    int yStride = src_w;
    int uvW = (src_w + 1) / 2;
    int uvH = (src_h + 1) / 2;
    int uStride = uvW;
    int vStride = uvW;

    // Allocate aligned memory for better performance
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

    // Fastest flags for decompression
    int flags = TJFLAG_FASTDCT | TJFLAG_FASTUPSAMPLE | TJFLAG_STOPONWARNING;
    int rc = tjDecompressToYUVPlanes(tj, raw.data(), (unsigned long)raw.size(), planes, src_w, strides, src_h, flags);
    uint64_t t_turbo_ms = now_ms() - t_turbo_start;

    if (rc != 0) {
        LOGW("Turbo: tjDecompressToYUVPlanes failed: %s", tjGetErrorStr());
        free(yPlane); free(uPlane); free(vPlane);
        tjDestroy(tj);
        return false;
    }
    LOGI("Turbo: decompressed to YUV planes (ms=%" PRIu64 ") Y=%d x %d", t_turbo_ms, src_w, src_h);

    // Determine final size
    int longEdge = std::max(src_w, src_h);
    int finalW = src_w, finalH = src_h;
    if (maxEdge > 0 && longEdge > maxEdge) {
        double ratio = (double)maxEdge / (double)longEdge;
        finalW = std::max(1, (int)(src_w * ratio + 0.5));
        finalH = std::max(1, (int)(src_h * ratio + 0.5));
    }

    // Scale with optimized filter for speed
    uint64_t t_scale_start = now_ms();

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
    // Use faster filter for scaling when significant downsampling
    libyuv::FilterMode filter_mode = (finalW * finalH < (src_w * src_h) / 4) ?
                                     libyuv::kFilterBox : libyuv::kFilterBilinear;

    int sc = libyuv::I420Scale(
            yPlane, yStride,
            uPlane, uStride,
            vPlane, vStride,
            src_w, src_h,
            dstY, dstYStride,
            dstU, dstUStride,
            dstV, dstVStride,
            finalW, finalH,
            filter_mode
    );
    if (sc != 0) scale_ok = false;
#endif

    uint64_t t_scale_ms = now_ms() - t_scale_start;
    LOGI("Turbo: libyuv scaled YUV -> %d x %d (ms=%" PRIu64 " ok=%d)", finalW, finalH, t_scale_ms, (int)scale_ok);

    // Convert to RGB with faster method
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
    // Use ARGB first then convert to RGB for better performance on some devices
    int argb_stride = finalW * 4;
    uint8_t* argb_buf = (uint8_t*)malloc((size_t)finalH * argb_stride);
    if (argb_buf) {
        if (libyuv::I420ToARGB(dstY, dstYStride, dstU, dstUStride, dstV, dstVStride,
                               argb_buf, argb_stride, finalW, finalH) == 0) {
            // Convert ARGB to RGB
            if (libyuv::ARGBToRAW(argb_buf, argb_stride, rgb_buf, (int)rgb_stride, finalW, finalH) == 0) {
                conv_ok = true;
            }
        }
        free(argb_buf);
    } else {
        // Fallback to direct conversion
        conv_ok = (libyuv::I420ToRAW(dstY, dstYStride, dstU, dstUStride, dstV, dstVStride,
                                       rgb_buf, (int)rgb_stride, finalW, finalH) == 0);
    }
#endif
    uint64_t t_yuv2rgb_ms = now_ms() - t_yuv2rgb_start;
    LOGI("Turbo: YUV->RGB OK -> %d x %d (ms=%" PRIu64 " ok=%d)", finalW, finalH, t_yuv2rgb_ms, (int)conv_ok);

    // Cleanup
    free(yPlane); free(uPlane); free(vPlane);
    free(dstY); free(dstU); free(dstV);
    tjDestroy(tj);

    // Encode with optimized settings
    uint64_t t_jxl_start = now_ms();
    bool enc_ok = encode_rgb_to_jxl_file_optimized(rgb_buf, finalW, finalH, outPath, quality);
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
static bool stb_pipeline_optimized(const std::vector<uint8_t>& raw, const char* outPath, int maxEdge, int quality) {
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
    bool ok = encode_rgb_to_jxl_file_optimized(pixels, outW, outH, outPath, quality);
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
    if (turbo_and_libyuv_pipeline_optimized(raw, outputPath, maxFullEdge, quality)) {
        return true;
    } else {
        LOGW("Turbo pipeline failed or not applicable - falling back to STB path");
    }
#endif

    // Fallback to STB decode + JXL
    if (stb_pipeline_optimized(raw, outputPath, maxFullEdge, quality)) return true;

    LOGE("All pipelines failed for %s", inputPath);
    return false;
}

// ----------------------------- Multi-file processing structures -----------------------------
struct EncodingResult {
    std::string input_path;
    std::string output_path;
    bool success;
    uint64_t duration_ms;
    int index;
};

// Async processing function
static EncodingResult process_single_file_async(
        const std::string& inputPath,
        const std::string& outputPath,
        int maxEdge,
        int quality,
        int index)
{
    LOGI("### STARTING ASYNC ENCODING [%d]: %s -> %s ###", index, inputPath.c_str(), outputPath.c_str());

    uint64_t start_time = now_ms();
    bool success = convert_file_to_jxl(inputPath.c_str(), outputPath.c_str(), maxEdge, quality);
    uint64_t duration = now_ms() - start_time;

    LOGI("### COMPLETED ASYNC ENCODING [%d]: %s (success=%d, duration=%" PRIu64 "ms) ###",
         index, inputPath.c_str(), success, duration);

    return {inputPath, outputPath, success, duration, index};
}

// ----------------------------- JNI wrapper for single file ---------------------------------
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

// ----------------------------- JNI wrapper for multiple files ---------------------------------
extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fossify_gallery_jxl_JxlNative_convertMultipleFiles(
        JNIEnv* env, jclass /*clazz*/,
        jobjectArray jInputPaths,
        jobjectArray jOutputPaths,
        jint maxEdge,
        jint quality
) {
    LOGI("### MULTI-FILE ENCODING START ###");

    // Initialize thread pool if not already done
    if (!g_thread_pool) {
        unsigned int thread_count = std::min(std::thread::hardware_concurrency(), 4u);
        if (thread_count == 0) thread_count = 2;
        LOGI("Initializing thread pool with %u threads", thread_count);
        g_thread_pool = std::make_unique<ThreadPool>(thread_count);
    }

    jsize n = env->GetArrayLength(jInputPaths);
    if (n != env->GetArrayLength(jOutputPaths)) {
        LOGE("Input and output path arrays must have same length");
        return nullptr;
    }

    LOGI("Processing %d files with multi-threading", (int)n);

    // Submit all tasks to thread pool
    std::vector<std::future<EncodingResult>> futures;
    futures.reserve(n);

    uint64_t submission_start = now_ms();
    for (jsize i = 0; i < n; ++i) {
        jstring jInputPath = (jstring)env->GetObjectArrayElement(jInputPaths, i);
        jstring jOutputPath = (jstring)env->GetObjectArrayElement(jOutputPaths, i);

        const char* inputPath = env->GetStringUTFChars(jInputPath, nullptr);
        const char* outputPath = env->GetStringUTFChars(jOutputPath, nullptr);

        std::string inputStr = inputPath ? inputPath : "";
        std::string outputStr = outputPath ? outputPath : "";

        env->ReleaseStringUTFChars(jInputPath, inputPath);
        env->ReleaseStringUTFChars(jOutputPath, outputPath);
        env->DeleteLocalRef(jInputPath);
        env->DeleteLocalRef(jOutputPath);

        LOGI("Submitting encoding task [%d/%d]: %s", (int)(i+1), (int)n, inputStr.c_str());

        // Submit task to thread pool
        auto future = g_thread_pool->enqueue(
                process_single_file_async,
                inputStr, outputStr, (int)maxEdge, (int)quality, (int)i
        );
        futures.push_back(std::move(future));
    }
    uint64_t submission_time = now_ms() - submission_start;
    LOGI("Task submission completed in %" PRIu64 "ms", submission_time);

    // Collect results
    uint64_t collection_start = now_ms();
    std::vector<EncodingResult> results;
    results.reserve(n);

    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray resultArray = env->NewObjectArray(n * 2, strCls, nullptr);

    for (int i = 0; i < n; ++i) {
        try {
            EncodingResult res = futures[i].get();
            results.push_back(res);

            // Set result in array: [input1, output1, input2, output2, ...]
            env->SetObjectArrayElement(resultArray, i * 2,
                                       env->NewStringUTF(res.input_path.c_str()));
            env->SetObjectArrayElement(resultArray, i * 2 + 1,
                                       res.success ? env->NewStringUTF(res.output_path.c_str()) : env->NewStringUTF(""));

        } catch (const std::exception& e) {
            LOGE("Exception in encoding task [%d]: %s", i, e.what());
            results.push_back({"", "", false, 0, i});
            env->SetObjectArrayElement(resultArray, i * 2, env->NewStringUTF(""));
            env->SetObjectArrayElement(resultArray, i * 2 + 1, env->NewStringUTF(""));
        }
    }
    uint64_t collection_time = now_ms() - collection_start;

    // Log summary statistics
    int success_count = 0;
    uint64_t total_time = 0;
    for (const auto& res : results) {
        if (res.success) success_count++;
        total_time += res.duration_ms;
    }

    LOGI("### MULTI-FILE ENCODING SUMMARY ###");
    LOGI("Total files: %d, Successful: %d, Failed: %d", (int)n, success_count, (int)n - success_count);
    LOGI("Total processing time: %" PRIu64 "ms", total_time);
    LOGI("Submission time: %" PRIu64 "ms, Collection time: %" PRIu64 "ms", submission_time, collection_time);
    LOGI("### MULTI-FILE ENCODING END ###");

    return resultArray;
}
