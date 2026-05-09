#include <jni.h>
#include "opus/include/opus.h"
#include <cstring>
#include <android/log.h>

#define TAG "SvpOpus"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_svp_audio_OpusEncoder_nativeCreate(
        JNIEnv*, jobject,
        jint sampleRate, jint channels, jint application) {
    int error;
    OpusEncoder* enc = opus_encoder_create(sampleRate, channels, application, &error);
    if (error != OPUS_OK) {
        LOGE("opus_encoder_create failed: %s", opus_strerror(error));
        return 0L;
    }
    return reinterpret_cast<jlong>(enc);
}

JNIEXPORT void JNICALL
Java_com_svp_audio_OpusEncoder_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    opus_encoder_destroy(reinterpret_cast<OpusEncoder*>(handle));
}

JNIEXPORT jint JNICALL
Java_com_svp_audio_OpusEncoder_nativeEncode(
        JNIEnv* env, jobject,
        jlong handle,
        jshortArray pcm, jint frameSize,
        jbyteArray output, jint maxOutputLen) {
    OpusEncoder* enc = reinterpret_cast<OpusEncoder*>(handle);

    jshort* pcmData  = env->GetShortArrayElements(pcm, nullptr);
    jbyte*  outData  = env->GetByteArrayElements(output, nullptr);

    int result = opus_encode(
            enc,
            reinterpret_cast<const opus_int16*>(pcmData),
            frameSize,
            reinterpret_cast<unsigned char*>(outData),
            maxOutputLen);

    env->ReleaseShortArrayElements(pcm, pcmData, JNI_ABORT);
    env->ReleaseByteArrayElements(output, outData, 0);

    if (result < 0) LOGE("opus_encode: %s", opus_strerror(result));
    return result;
}

JNIEXPORT void JNICALL
Java_com_svp_audio_OpusEncoder_nativeSetBitrate(JNIEnv*, jobject, jlong handle, jint bitrate) {
    opus_encoder_ctl(reinterpret_cast<OpusEncoder*>(handle), OPUS_SET_BITRATE(bitrate));
}

JNIEXPORT void JNICALL
Java_com_svp_audio_OpusEncoder_nativeSetComplexity(JNIEnv*, jobject, jlong handle, jint complexity) {
    opus_encoder_ctl(reinterpret_cast<OpusEncoder*>(handle), OPUS_SET_COMPLEXITY(complexity));
}

} // extern "C"
