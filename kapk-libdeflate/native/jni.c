#include <jni.h>
#include "decoder.h"

struct cancel_state {
    JNIEnv *env;
    jobject callback;
};

static jmethodID get_as_boolean;

static int cancelled(void *context) {
    const struct cancel_state *state = context;
    JNIEnv *env = state->env;
    jboolean stop = (*env)->CallBooleanMethod(env, state->callback, get_as_boolean);
    return (*env)->ExceptionCheck(env) || stop;
}

static jint protocol(JNIEnv *env, jclass cls) {
    return 1;
}

static jint inflate(JNIEnv *env, jclass cls, jbyteArray input, jint n,
                    jbyteArray output, jint length, jobject callback) {
    if (!input || !output || !callback || n <= 0 || length <= 0 ||
        (*env)->IsSameObject(env, input, output) ||
        n > (*env)->GetArrayLength(env, input) ||
        length > (*env)->GetArrayLength(env, output))
        return ~0;

    /* Critical sections may not call into the VM. Always use ordinary elements,
     * and budget for copies of both arrays even on runtimes that pin them. */
    jbyte *src = (*env)->GetByteArrayElements(env, input, NULL);
    if (!src) return ~0;
    jbyte *dst = (*env)->GetByteArrayElements(env, output, NULL);
    jint result = ~0;
    if (dst) {
        struct cancel_state state = {env, callback};
        result = kapk_inflate_v1(src, n, dst, length, cancelled, &state);
        (*env)->ReleaseByteArrayElements(env, output, dst, result < 0 ? JNI_ABORT : 0);
    }
    (*env)->ReleaseByteArrayElements(env, input, src, JNI_ABORT);
    return result;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
        return JNI_ERR;
    jclass supplier = (*env)->FindClass(env, "java/util/function/BooleanSupplier");
    if (!supplier) return JNI_ERR;
    get_as_boolean = (*env)->GetMethodID(env, supplier, "getAsBoolean", "()Z");
    if (!get_as_boolean) return JNI_ERR;
    jclass bridge = (*env)->FindClass(env, "io/github/libchecker/kapk/libdeflate/NativeBridge");
    if (!bridge) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"protocol", "()I", (void *)protocol},
        {"inflate", "([BI[BILjava/util/function/BooleanSupplier;)I", (void *)inflate}
    };
    if ((*env)->RegisterNatives(env, bridge, methods, 2) != JNI_OK)
        return JNI_ERR;
    return JNI_VERSION_1_6;
}
