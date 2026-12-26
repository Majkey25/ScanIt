#include <jni.h>
#include "scan.h"

// Each worker owns its output and temporary luma buffer. Read-only maps may be
// shared between threads. Do not pin a critical array across a runtime call.
JNIEXPORT jboolean JNICALL
Java_com_majkeylab_scanit_BloodPixels_band(
    JNIEnv *env, jobject self, jintArray pixels, jintArray output, jintArray scratch,
    jintArray columns, jbyteArray corrections, jint width, jint height, jint first,
    jint rows, jint operation, jint intensity, jint threshold) {
    (void)self;
    if (!pixels || !output) return JNI_FALSE;
    int ok = 0;
    jint *src = NULL, *dst = NULL, *work = NULL, *map = NULL;
    jbyte *table = NULL;
    src = (*env)->GetIntArrayElements(env, pixels, NULL);
    if (!src) goto done;
    dst = (*env)->GetIntArrayElements(env, output, NULL);
    if (!dst) goto done;
    if (scratch) {
        work = (*env)->GetIntArrayElements(env, scratch, NULL);
        if (!work) goto done;
    }
    if (columns) {
        map = (*env)->GetIntArrayElements(env, columns, NULL);
        if (!map) goto done;
    }
    if (corrections) {
        table = (*env)->GetByteArrayElements(env, corrections, NULL);
        if (!table) goto done;
    }
    ok = scan_band(
        (const uint32_t *)src, (*env)->GetArrayLength(env, pixels),
        (uint32_t *)dst, (*env)->GetArrayLength(env, output),
        (uint32_t *)work, scratch ? (*env)->GetArrayLength(env, scratch) : 0,
        (const uint32_t *)map, columns ? (*env)->GetArrayLength(env, columns) : 0,
        (const uint8_t *)table, corrections ? (*env)->GetArrayLength(env, corrections) : 0,
        width, height, first, rows, operation, intensity, threshold);
    ok = blood_last_trap_code() == 0 && ok == 1;
done:
    if (table) (*env)->ReleaseByteArrayElements(env, corrections, table, JNI_ABORT);
    if (map) (*env)->ReleaseIntArrayElements(env, columns, map, JNI_ABORT);
    if (work) (*env)->ReleaseIntArrayElements(env, scratch, work, JNI_ABORT);
    if (dst) (*env)->ReleaseIntArrayElements(env, output, dst, ok ? 0 : JNI_ABORT);
    if (src) (*env)->ReleaseIntArrayElements(env, pixels, src, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}
