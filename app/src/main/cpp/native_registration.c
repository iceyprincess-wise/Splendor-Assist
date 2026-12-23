#include "native_breadcrumb.h"
#include <jni.h>

/* NATIVE-CRASH-LOGGER (Dec 10 crash round): in-process SIGSEGV/SIGABRT
 * handler in native_crash_logger.c. Installed first inside JNI_OnLoad. */
extern void splendor_install_native_crash_logger(void);

JNIEXPORT void JNICALL Java_com_assistant_NativeBridge_nativeKickingPostureImpl(
    JNIEnv*, jclass, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloatArray);

/* V4 (round no58): the agility method gained FOUR float params
 * (oppVx, oppVy, leadTimeSec, aggressionFactor) after oppY, so this
 * declaration carries 13 floats before the array (was 9) and the
 * RegisterNatives signature below gains 4 F's (9 -> 13 pre-array).
 * THIS IS NOT THE BOGUS FIX: the earlier draft wrongly REMOVED one F
 * from the V3 string (claiming 22 floats for a 21-float method — a
 * miscount that counted the array's own element-type F as a trailing
 * param). The V3 string was correct for V3. This change ADDS 4 F's for
 * 4 real new params. Leaving the V3 string in place would make
 * RegisterNatives fail (NoSuchMethodError) and JNI_OnLoad return
 * JNI_ERR, failing the WHOLE library load — not just agility. Proven
 * by a HotSpot replica in the no58 round: the new string registers
 * and loads with the V4 method; the old string fails with it. */
JNIEXPORT void JNICALL Java_com_assistant_NativeBridge_nativeAgilityPhysicsImpl(
    JNIEnv*, jclass, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat,
    jfloat, jfloat, jfloat, jfloat,
    jfloatArray, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat,
    jfloat, jfloat, jfloat);

/* Phase 2 (detection stack #3, native_shot_scan): the scan function is
 * defined in native_shot_scan.c with the standard JNIEXPORT name; the
 * RegisterNatives entry below points at that same symbol, so explicit
 * registration wins and the exported name remains as fallback. */
JNIEXPORT jint JNICALL Java_com_assistant_NativeBridge_nativeShotScan(
    JNIEnv*, jclass, jobject, jint, jint, jint, jint, jfloatArray, jint, jfloatArray);

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    JNIEnv* env = NULL;
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK || env == NULL) {
        return JNI_ERR;
    }
    /* NATIVE-CRASH-LOGGER: install first, before any vision/native work
     * runs, so a fault anywhere in the session leaves a record. */
    splendor_install_native_crash_logger();
#ifdef SPLENDOR_BREADCRUMBS
    splendor_native_breadcrumb("JNI_OnLoad");
    splendor_native_breadcrumb_flush(env);
#endif
    
    jclass bridge = (*env)->FindClass(env, "com/assistant/NativeBridge");
    if (bridge == NULL) return JNI_ERR;
    
    static const JNINativeMethod methods[] = {
        {"nativeKickingPostureImpl", "(FFFFFFFF[F)V", (void*)Java_com_assistant_NativeBridge_nativeKickingPostureImpl},
        {"nativeAgilityPhysicsImpl", "(FFFFFFFFFFFFF[FFFFFFFFFFFF)V", (void*)Java_com_assistant_NativeBridge_nativeAgilityPhysicsImpl},
        {"nativeShotScan", "(Ljava/nio/ByteBuffer;IIII[FI[F)I", (void*)Java_com_assistant_NativeBridge_nativeShotScan}
    };
    
    const jint rc = (*env)->RegisterNatives(env, bridge, methods, sizeof(methods) / sizeof(methods[0]));
    (*env)->DeleteLocalRef(env, bridge);

    if (rc != 0) {
        /* Fix 10 (#143) — fail-open: the three methods above also carry
         * standard JNIEXPORT names (native_kicking_posture.c,
         * native_agility_physics.c, native_shot_scan.c), so the VM resolves
         * them by name lookup even without explicit registration, and the
         * other 21 externals always resolve that way. Returning JNI_ERR
         * here used to kill the whole library load — all 24 natives — for
         * one bad signature (proven in the no58 round). Clear the pending
         * NoSuchMethodError and load anyway; a bad method then fails lazily
         * at its first call instead of taking the other 23 down. */
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
#ifdef SPLENDOR_BREADCRUMBS
        splendor_native_breadcrumb("JNI_OnLoad_RegisterNatives_failed_fail_open");
        splendor_native_breadcrumb_flush(env);
#endif
    }
    return JNI_VERSION_1_6;
}
