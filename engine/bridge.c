//go:build android || jni

#include <jni.h>
#include <stdlib.h>
#include "_cgo_export.h"

static JavaVM *vm;
static jclass host;
static jmethodID method;
static jmethodID chunk_method;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *machine, void *reserved) {
    vm = machine;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "com/lunanet/app/Native");
    if (!cls) return JNI_ERR;
    host = (*env)->NewGlobalRef(env, cls);
    if (!host) return JNI_ERR;
    method = (*env)->GetStaticMethodID(env, host, "callback", "([B)[B");
    if (method) {
        chunk_method = (*env)->GetStaticMethodID(env, host, "captureChunk", "(Ljava/lang/String;Ljava/lang/String;I[B)Z");
    }
    if (!method || !chunk_method) {
        (*env)->DeleteGlobalRef(env, host);
        host = NULL;
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

static jbyteArray bytes(JNIEnv *env, void *ptr, int size) {
    jbyteArray array = (*env)->NewByteArray(env, size);
    if (array) (*env)->SetByteArrayRegion(env, array, 0, size, ptr);
    return array;
}

static JNIEnv *callback_env(int *attach) {
    JNIEnv *env = NULL;
    jint status = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    *attach = status == JNI_EDETACHED;
    if (!*attach) return status == JNI_OK ? env : NULL;
#ifdef __ANDROID__
    if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return NULL;
#else
    if ((*vm)->AttachCurrentThread(vm, (void **)&env, NULL) != JNI_OK) return NULL;
#endif
    return env;
}

// The long-running writer never retains a Java reference or a Go buffer
// after a call. Treat JNI allocation and Kotlin storage failures identically.
int store_chunk(const char *id, const char *part, int index, void *data, int size) {
    int attach;
    JNIEnv *env = callback_env(&attach);
    if (!env) return 0;
    jboolean saved = JNI_FALSE;
    jstring event = (*env)->NewStringUTF(env, id);
    jstring stream = event ? (*env)->NewStringUTF(env, part) : NULL;
    jbyteArray input = stream ? bytes(env, data, size) : NULL;
    if (input && !(*env)->ExceptionCheck(env)) {
        saved = (*env)->CallStaticBooleanMethod(env, host, chunk_method, event, stream, (jint)index, input);
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        saved = JNI_FALSE;
    }
    if (input) (*env)->DeleteLocalRef(env, input);
    if (stream) (*env)->DeleteLocalRef(env, stream);
    if (event) (*env)->DeleteLocalRef(env, event);
    if (attach) (*vm)->DetachCurrentThread(vm);
    return saved == JNI_TRUE;
}

void *callback(void *data, int size, int *n) {
    int attach;
    JNIEnv *env = callback_env(&attach);
    if (!env) return NULL;
    jbyteArray input = bytes(env, data, size);
    void *result = NULL;
    jbyteArray output = NULL;
    if (input && !(*env)->ExceptionCheck(env)) {
        output = (*env)->CallStaticObjectMethod(env, host, method, input);
    }
    if (!(*env)->ExceptionCheck(env) && output) {
        *n = (*env)->GetArrayLength(env, output);
        result = malloc(*n);
        if (result) (*env)->GetByteArrayRegion(env, output, 0, *n, result);
        (*env)->DeleteLocalRef(env, output);
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        free(result);
        result = NULL;
    }
    if (input) (*env)->DeleteLocalRef(env, input);
    if (attach) (*vm)->DetachCurrentThread(vm);
    return result;
}

JNIEXPORT jbyteArray JNICALL Java_com_lunanet_app_Native_execute(JNIEnv *env, jobject self, jbyteArray data, jint fd) {
    int n;
    int size = (*env)->GetArrayLength(env, data);
    jbyte *in = (*env)->GetByteArrayElements(env, data, NULL);
    if (!in) return NULL;
    void *out = invoke(in, size, fd, &n);
    (*env)->ReleaseByteArrayElements(env, data, in, JNI_ABORT);
    jbyteArray result = bytes(env, out, n);
    free(out);
    return result;
}
