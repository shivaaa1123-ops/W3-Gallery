#include <jni.h>
#include <string>
#include <android/log.h>
#include <cpu-features.h>

#include "jxl_wrapper.h"

// libjxl headers
#include <jxl/encode.h>
#include <jxl/thread_parallel_runner.h>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "JXL", __VA_ARGS__)


extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fossify_gallery_jxl_JxlNative_convertPathsNative(
        JNIEnv* env,
        jclass clazz,
        jobjectArray jInputPaths,
        jstring jOutputDir,
        jboolean jPreferWebP,
        jint jMaxEdge,
        jint jQuality
) {
    LOG("convertPathsNative() CALLED SUCCESSFULLY!");

}

extern "C"
JNIEXPORT jint JNICALL
Java_com_shiva_jxl_JXL_encodeJXL(
        JNIEnv* env, jobject,
        jstring jinput,
        jstring joutput,
        jint effort,
        jint threads,
        jint lossy) {

    const char* input = env->GetStringUTFChars(jinput, nullptr);
    const char* output = env->GetStringUTFChars(joutput, nullptr);

    if (android_getCpuFeatures() & ANDROID_CPU_ARM_FEATURE_NEON) {
        LOG("NEON acceleration: ENABLED");
    } else {
        LOG("NEON acceleration: DISABLED");
    }

    int result = convert_jpeg_to_jxl(
            input, output,
            effort,
            threads,
            lossy
    );

    env->ReleaseStringUTFChars(jinput, input);
    env->ReleaseStringUTFChars(joutput, output);

    return result;
}
