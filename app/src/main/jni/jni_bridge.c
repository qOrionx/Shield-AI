#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <pthread.h>

/* Exported by Go c-shared library (libavtoshield.so) */
typedef int (*protect_cb_t)(int fd);
typedef char* (*resolve_app_cb_t)(int proto, const char* src_ip, int src_port, const char* dst_ip, int dst_port);
typedef char* (*select_route_cb_t)(const char* pkg, const char* domain, const char* dst_ip, int dst_port, const char* proto);
typedef void (*telemetry_cb_t)(const char* json_batch);

extern void AvtoShieldRegisterCallbacks(
    protect_cb_t protectCb,
    resolve_app_cb_t resolveAppCb,
    select_route_cb_t selectRouteCb,
    telemetry_cb_t telemetryCb
);
extern char* AvtoShieldCommand(char* cmdJSON);
extern void AvtoShieldFreeString(char* p);

static JavaVM* g_vm = NULL;
static jobject g_bridge_obj = NULL;
static jmethodID g_mid_protect = NULL;
static jmethodID g_mid_resolve = NULL;
static jmethodID g_mid_route = NULL;
static jmethodID g_mid_telemetry = NULL;
static pthread_mutex_t g_cb_lock = PTHREAD_MUTEX_INITIALIZER;

static pthread_key_t g_attached;

static JNIEnv* get_env(int* needs_detach) {
    *needs_detach = 0;
    if (!g_vm) return NULL;
    JNIEnv* env = NULL;
    jint res = (*g_vm)->GetEnv(g_vm, (void**)&env, JNI_VERSION_1_6);
    if (res == JNI_EDETACHED) {
        /* Attaching creates a Java thread object: do it once per native thread, detach when the thread exits. */
        JavaVMAttachArgs args = {JNI_VERSION_1_6, "avto-core", NULL};
        if ((*g_vm)->AttachCurrentThreadAsDaemon(g_vm, &env, &args) != 0) {
            return NULL;
        }
        pthread_setspecific(g_attached, env);
    } else if (res != JNI_OK) {
        return NULL;
    }
    return env;
}

static void detach_thread(void* env) {
    if (env && g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

static void maybe_detach(int needs_detach) {
    if (needs_detach && g_vm) {
        (*g_vm)->DetachCurrentThread(g_vm);
    }
}

static int jni_protect_cb(int fd) {
    int detach = 0;
    JNIEnv* env = get_env(&detach);
    if (!env || !g_bridge_obj || !g_mid_protect) {
        maybe_detach(detach);
        return 1;
    }
    jboolean ok = (*env)->CallBooleanMethod(env, g_bridge_obj, g_mid_protect, (jint)fd);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        ok = JNI_FALSE;
    }
    maybe_detach(detach);
    return ok ? 1 : 0;
}

static char* dup_jstring(JNIEnv* env, jstring jstr) {
    if (!jstr) return NULL;
    const char* utf = (*env)->GetStringUTFChars(env, jstr, NULL);
    if (!utf) return NULL;
    char* copy = strdup(utf);
    (*env)->ReleaseStringUTFChars(env, jstr, utf);
    (*env)->DeleteLocalRef(env, jstr);
    return copy;
}

static char* jni_resolve_app_cb(int proto, const char* src_ip, int src_port, const char* dst_ip, int dst_port) {
    int detach = 0;
    JNIEnv* env = get_env(&detach);
    if (!env || !g_bridge_obj || !g_mid_resolve) {
        maybe_detach(detach);
        return NULL;
    }
    jstring jSrc = (*env)->NewStringUTF(env, src_ip ? src_ip : "");
    jstring jDst = (*env)->NewStringUTF(env, dst_ip ? dst_ip : "");
    jstring jRes = (jstring)(*env)->CallObjectMethod(env, g_bridge_obj, g_mid_resolve, (jint)proto, jSrc, (jint)src_port, jDst, (jint)dst_port);
    (*env)->DeleteLocalRef(env, jSrc);
    (*env)->DeleteLocalRef(env, jDst);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        maybe_detach(detach);
        return NULL;
    }
    char* out = dup_jstring(env, jRes);
    maybe_detach(detach);
    return out;
}

static char* jni_select_route_cb(const char* pkg, const char* domain, const char* dst_ip, int dst_port, const char* proto) {
    int detach = 0;
    JNIEnv* env = get_env(&detach);
    if (!env || !g_bridge_obj || !g_mid_route) {
        maybe_detach(detach);
        return NULL;
    }
    jstring jPkg = (*env)->NewStringUTF(env, pkg ? pkg : "");
    jstring jDom = (*env)->NewStringUTF(env, domain ? domain : "");
    jstring jDst = (*env)->NewStringUTF(env, dst_ip ? dst_ip : "");
    jstring jPro = (*env)->NewStringUTF(env, proto ? proto : "tcp");
    jstring jRes = (jstring)(*env)->CallObjectMethod(env, g_bridge_obj, g_mid_route, jPkg, jDom, jDst, (jint)dst_port, jPro);
    (*env)->DeleteLocalRef(env, jPkg);
    (*env)->DeleteLocalRef(env, jDom);
    (*env)->DeleteLocalRef(env, jDst);
    (*env)->DeleteLocalRef(env, jPro);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        maybe_detach(detach);
        return NULL;
    }
    char* out = dup_jstring(env, jRes);
    maybe_detach(detach);
    return out;
}

static void jni_telemetry_cb(const char* json_batch) {
    int detach = 0;
    JNIEnv* env = get_env(&detach);
    if (!env || !g_bridge_obj || !g_mid_telemetry || !json_batch) {
        maybe_detach(detach);
        return;
    }
    jstring jJson = (*env)->NewStringUTF(env, json_batch);
    (*env)->CallVoidMethod(env, g_bridge_obj, g_mid_telemetry, jJson);
    (*env)->DeleteLocalRef(env, jJson);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    maybe_detach(detach);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)reserved;
    g_vm = vm;
    pthread_key_create(&g_attached, detach_thread);
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL
Java_ru_avtoshield_vpn_engine_GoCoreNative_nativeRegister(JNIEnv* env, jobject thiz) {
    pthread_mutex_lock(&g_cb_lock);
    if (g_bridge_obj) {
        (*env)->DeleteGlobalRef(env, g_bridge_obj);
        g_bridge_obj = NULL;
    }
    g_bridge_obj = (*env)->NewGlobalRef(env, thiz);
    jclass cls = (*env)->GetObjectClass(env, g_bridge_obj);
    g_mid_protect = (*env)->GetMethodID(env, cls, "onProtectFd", "(I)Z");
    g_mid_resolve = (*env)->GetMethodID(env, cls, "onResolveApp", "(ILjava/lang/String;ILjava/lang/String;I)Ljava/lang/String;");
    g_mid_route = (*env)->GetMethodID(env, cls, "onSelectRoute", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;)Ljava/lang/String;");
    g_mid_telemetry = (*env)->GetMethodID(env, cls, "onTelemetryBatch", "(Ljava/lang/String;)V");
    (*env)->DeleteLocalRef(env, cls);
    AvtoShieldRegisterCallbacks(jni_protect_cb, jni_resolve_app_cb, jni_select_route_cb, jni_telemetry_cb);
    pthread_mutex_unlock(&g_cb_lock);
}

JNIEXPORT jstring JNICALL
Java_ru_avtoshield_vpn_engine_GoCoreNative_nativeCommand(JNIEnv* env, jobject thiz, jstring cmdJson) {
    (void)thiz;
    if (!cmdJson) return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"null command\"}");
    const char* raw = (*env)->GetStringUTFChars(env, cmdJson, NULL);
    if (!raw) return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"oom\"}");
    char* res = AvtoShieldCommand((char*)raw);
    (*env)->ReleaseStringUTFChars(env, cmdJson, raw);
    if (!res) return (*env)->NewStringUTF(env, "{\"ok\":false,\"error\":\"null response\"}");
    jstring jRes = (*env)->NewStringUTF(env, res);
    AvtoShieldFreeString(res);
    return jRes;
}
