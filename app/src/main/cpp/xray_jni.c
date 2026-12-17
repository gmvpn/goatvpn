#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>

#include "libXray.h"

static char *utf16_to_utf8(JNIEnv *env, jstring value) {
    if (value == NULL) return NULL;
    const jchar *chars = (*env)->GetStringChars(env, value, NULL);
    if (chars == NULL) return NULL;
    jsize length = (*env)->GetStringLength(env, value);
    size_t capacity = ((size_t)length * 4U) + 1U;
    char *out = (char *)malloc(capacity);
    if (out == NULL) {
        (*env)->ReleaseStringChars(env, value, chars);
        return NULL;
    }

    size_t p = 0;
    for (jsize i = 0; i < length; i++) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < length &&
            chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
            cp = 0x10000U + (((cp - 0xD800U) << 10) |
                             ((uint32_t)chars[++i] - 0xDC00U));
        } else if (cp >= 0xD800 && cp <= 0xDFFF) {
            cp = 0xFFFDU;
        }

        if (cp <= 0x7F) {
            out[p++] = (char)cp;
        } else if (cp <= 0x7FF) {
            out[p++] = (char)(0xC0 | (cp >> 6));
            out[p++] = (char)(0x80 | (cp & 0x3F));
        } else if (cp <= 0xFFFF) {
            out[p++] = (char)(0xE0 | (cp >> 12));
            out[p++] = (char)(0x80 | ((cp >> 6) & 0x3F));
            out[p++] = (char)(0x80 | (cp & 0x3F));
        } else {
            out[p++] = (char)(0xF0 | (cp >> 18));
            out[p++] = (char)(0x80 | ((cp >> 12) & 0x3F));
            out[p++] = (char)(0x80 | ((cp >> 6) & 0x3F));
            out[p++] = (char)(0x80 | (cp & 0x3F));
        }
    }
    out[p] = '\0';
    (*env)->ReleaseStringChars(env, value, chars);
    return out;
}

static jstring utf8_to_jstring(JNIEnv *env, const char *input) {
    if (input == NULL) return NULL;
    size_t bytes = strlen(input);
    jchar *out = (jchar *)malloc((bytes + 1U) * sizeof(jchar));
    if (out == NULL) return NULL;

    size_t i = 0;
    jsize n = 0;
    while (i < bytes) {
        uint32_t cp;
        unsigned char c = (unsigned char)input[i++];
        if (c < 0x80) {
            cp = c;
        } else if ((c & 0xE0) == 0xC0 && i < bytes) {
            cp = ((uint32_t)(c & 0x1F) << 6) |
                 ((uint32_t)((unsigned char)input[i++] & 0x3F));
        } else if ((c & 0xF0) == 0xE0 && i + 1 < bytes) {
            cp = ((uint32_t)(c & 0x0F) << 12) |
                 ((uint32_t)((unsigned char)input[i] & 0x3F) << 6) |
                 ((uint32_t)((unsigned char)input[i + 1] & 0x3F));
            i += 2;
        } else if ((c & 0xF8) == 0xF0 && i + 2 < bytes) {
            cp = ((uint32_t)(c & 0x07) << 18) |
                 ((uint32_t)((unsigned char)input[i] & 0x3F) << 12) |
                 ((uint32_t)((unsigned char)input[i + 1] & 0x3F) << 6) |
                 ((uint32_t)((unsigned char)input[i + 2] & 0x3F));
            i += 3;
        } else {
            cp = 0xFFFD;
        }

        if (cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) cp = 0xFFFD;
        if (cp <= 0xFFFF) {
            out[n++] = (jchar)cp;
        } else {
            cp -= 0x10000;
            out[n++] = (jchar)(0xD800 | (cp >> 10));
            out[n++] = (jchar)(0xDC00 | (cp & 0x3FF));
        }
    }

    jstring result = (*env)->NewString(env, out, n);
    free(out);
    return result;
}

 
static JavaVM *g_vm = NULL;
static jobject g_protect_callback = NULL;
static jmethodID g_protect_method = NULL;
static pthread_mutex_t g_java_callback_mutex = PTHREAD_MUTEX_INITIALIZER;

static int GoatProtectFd(uintptr_t fd) {
    JavaVM *vm = g_vm;
    if (vm == NULL) return 0;

    JNIEnv *env = NULL;
    jint state = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    int attached = 0;
    if (state == JNI_EDETACHED) {
        if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return 0;
        attached = 1;
    } else if (state != JNI_OK) {
        return 0;
    }

    pthread_mutex_lock(&g_java_callback_mutex);
    jobject callback = g_protect_callback == NULL
        ? NULL : (*env)->NewLocalRef(env, g_protect_callback);
    jmethodID method = g_protect_method;
    pthread_mutex_unlock(&g_java_callback_mutex);

    int protected = 0;
    if (callback != NULL && method != NULL) {
        jboolean result = (*env)->CallBooleanMethod(env, callback, method, (jlong)fd);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        } else {
            protected = result == JNI_TRUE;
        }
        (*env)->DeleteLocalRef(env, callback);
    }

    if (attached) (*vm)->DetachCurrentThread(vm);
    return protected;
}

JNIEXPORT void JNICALL
Java_com_goatvpn_app_engine_NativeXrayBridge_registerProtectCallback(
        JNIEnv *env, jclass clazz, jobject callback) {
    (void)clazz;
    if (callback == NULL) {
        jclass exception = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
        if (exception != NULL) (*env)->ThrowNew(env, exception, "protect callback must not be null");
        return;
    }

    JavaVM *vm = NULL;
    if ((*env)->GetJavaVM(env, &vm) != JNI_OK) {
        jclass exception = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (exception != NULL) (*env)->ThrowNew(env, exception, "Unable to obtain JavaVM");
        return;
    }

    jclass callback_class = (*env)->GetObjectClass(env, callback);
    if (callback_class == NULL) return;
    jmethodID method = (*env)->GetMethodID(env, callback_class, "protectFd", "(J)Z");
    (*env)->DeleteLocalRef(env, callback_class);
    if (method == NULL) return;

    jobject global_callback = (*env)->NewGlobalRef(env, callback);
    if (global_callback == NULL) return;

    pthread_mutex_lock(&g_java_callback_mutex);
    if (g_protect_callback != NULL) (*env)->DeleteGlobalRef(env, g_protect_callback);
    g_vm = vm;
    g_protect_callback = global_callback;
    g_protect_method = method;
    pthread_mutex_unlock(&g_java_callback_mutex);

    CGoSetProtectCallback((void *)GoatProtectFd);
    CGoRegisterDialerController();
}

JNIEXPORT void JNICALL
Java_com_goatvpn_app_engine_NativeXrayBridge_clearProtectCallbackNative(
        JNIEnv *env, jclass clazz) {
    (void)clazz;
    CGoSetProtectCallback(NULL);
    pthread_mutex_lock(&g_java_callback_mutex);
    if (g_protect_callback != NULL) (*env)->DeleteGlobalRef(env, g_protect_callback);
    g_protect_callback = NULL;
    g_protect_method = NULL;
    pthread_mutex_unlock(&g_java_callback_mutex);
}

JNIEXPORT jstring JNICALL
Java_com_goatvpn_app_engine_NativeXrayBridge_setDnsNative(
        JNIEnv *env, jclass clazz, jstring server) {
    (void)clazz;
    char *server_utf8 = utf16_to_utf8(env, server);
    if (server_utf8 == NULL) {
        jclass exception = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
        if (exception != NULL) (*env)->ThrowNew(env, exception, "DNS server must not be null");
        return NULL;
    }
    char *error = CGoSetDNS(server_utf8);
    free(server_utf8);
    if (error == NULL) return (*env)->NewStringUTF(env, "");
    jstring result = utf8_to_jstring(env, error);
    CGoFree(error);
    return result;
}

JNIEXPORT void JNICALL
Java_com_goatvpn_app_engine_NativeXrayBridge_resetDnsNative(
        JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    CGoResetDNS();
}

JNIEXPORT jstring JNICALL
Java_com_goatvpn_app_engine_NativeXrayBridge_invokeNative(
        JNIEnv *env, jclass clazz, jstring request_json) {
    (void)clazz;
    if (request_json == NULL) {
        jclass exception = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
        if (exception != NULL) {
            (*env)->ThrowNew(env, exception, "requestJson must not be null");
        }
        return NULL;
    }

    char *request = utf16_to_utf8(env, request_json);
    if (request == NULL) {
        jclass exception = (*env)->FindClass(env, "java/lang/OutOfMemoryError");
        if (exception != NULL) (*env)->ThrowNew(env, exception, "Unable to encode Xray request");
        return NULL;
    }

    char *response = CGoInvoke(request);
    free(request);
    if (response == NULL) {
        jclass exception = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (exception != NULL) (*env)->ThrowNew(env, exception, "libXray returned a null response");
        return NULL;
    }

    jstring result = utf8_to_jstring(env, response);
    CGoFree(response);
    if (result == NULL && !(*env)->ExceptionCheck(env)) {
        jclass exception = (*env)->FindClass(env, "java/lang/OutOfMemoryError");
        if (exception != NULL) (*env)->ThrowNew(env, exception, "Unable to decode Xray response");
    }
    return result;
}
