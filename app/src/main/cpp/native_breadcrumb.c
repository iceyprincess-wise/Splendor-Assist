#include "native_breadcrumb.h"
#include <android/log.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <stdio.h>
#include <pthread.h>
#include <time.h>

// Lock-free in-memory breadcrumb ring. Every JNI call passes a compile-time
// string literal; storing the pointer atomically eliminates a mutex lock and
// 96-byte strncpy on every JNI crossing while remaining async-signal-safe.
#define SPLENDOR_BC_SLOTS 64u
#define SPLENDOR_BC_TEXT 96

static _Atomic(const char *) bc_ring[SPLENDOR_BC_SLOTS];
static _Atomic uint32_t bc_write_idx = 0u;

/* no59 ITEM 2 — grouped-log state. Own mutex used only on crash/flush
 * (never on the JNI hot path). Only the last location is remembered, so an
 * interleaved location re-headers — exactly the Kotlin rule. */
static pthread_mutex_t bc_group_lock = PTHREAD_MUTEX_INITIALIZER;
static char bc_group_file[64] = "";
static int bc_group_line = -1;

void splendor_log_grouped(const char *file, int line, const char *msg) {
    if (msg == NULL) return;
    /* Short location: basename only ("native_breadcrumb.c"), rendered as
     * "app/<basename>:<line>" — every .c file lives under app/src/main/cpp,
     * so the module is always "app/", matching the Kotlin side. */
    const char *base = file ? strrchr(file, '/') : NULL;
    base = base ? base + 1 : (file ? file : "?");
    pthread_mutex_lock(&bc_group_lock);
    int same = (line == bc_group_line) && (strncmp(bc_group_file, base, sizeof(bc_group_file) - 1) == 0) && (bc_group_file[0] != '\0');
    if (!same) {
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        struct tm tmv;
        localtime_r(&ts.tv_sec, &tmv);
        char tbuf[16];
        strftime(tbuf, sizeof(tbuf), "%H:%M:%S", &tmv);
        __android_log_print(ANDROID_LOG_INFO, "SPLENDOR_BC", "%s.%03ld: app/%s:%d:",
                            tbuf, (long)(ts.tv_nsec / 1000000), base, line);
        strncpy(bc_group_file, base, sizeof(bc_group_file) - 1);
        bc_group_file[sizeof(bc_group_file) - 1] = '\0';
        bc_group_line = line;
    }
    pthread_mutex_unlock(&bc_group_lock);
    __android_log_print(ANDROID_LOG_ERROR, "SPLENDOR_BC", "%s", msg);
}

void splendor_native_breadcrumb(const char *entry) {
    if (entry == NULL) return;
    uint32_t slot = atomic_fetch_add_explicit(&bc_write_idx, 1u, memory_order_relaxed) & (SPLENDOR_BC_SLOTS - 1u);
    atomic_store_explicit(&bc_ring[slot], entry, memory_order_release);
}

void splendor_native_breadcrumb_flush(JNIEnv *env) {
    (void)env;
    uint32_t total = atomic_load_explicit(&bc_write_idx, memory_order_acquire);
    uint32_t count = total < SPLENDOR_BC_SLOTS ? total : SPLENDOR_BC_SLOTS;
    uint32_t start = (total - count) & (SPLENDOR_BC_SLOTS - 1u);
    for (uint32_t i = 0; i < count; i++) {
        const char *entry = atomic_load_explicit(&bc_ring[(start + i) & (SPLENDOR_BC_SLOTS - 1u)], memory_order_acquire);
        if (entry != NULL) {
            /* no59 ITEM 2: every entry in one flush shares this call site, so
             * the grouped logger prints ONE header ("...: app/native_breadcrumb.c:<line>:")
             * and then the entries bare. */
            SPLENDOR_LOG_GROUPED(entry);
        }
    }
}

/* JNI bridge for crash forensics: hand the ring to the JVM as one string. */
JNIEXPORT jstring JNICALL Java_com_assistant_NativeBridge_nativeBreadcrumbDump(
    JNIEnv *env, jclass clazz) {
    (void)clazz;
    char out[SPLENDOR_BC_SLOTS * (SPLENDOR_BC_TEXT + 1)];
    int len = 0;
    uint32_t total = atomic_load_explicit(&bc_write_idx, memory_order_acquire);
    uint32_t count = total < SPLENDOR_BC_SLOTS ? total : SPLENDOR_BC_SLOTS;
    uint32_t start = (total - count) & (SPLENDOR_BC_SLOTS - 1u);
    for (uint32_t i = 0; i < count && len < (int)sizeof(out) - SPLENDOR_BC_TEXT - 2; i++) {
        const char *entry = atomic_load_explicit(&bc_ring[(start + i) & (SPLENDOR_BC_SLOTS - 1u)], memory_order_acquire);
        if (entry != NULL) {
            int n = snprintf(out + len, SPLENDOR_BC_TEXT + 1, "%.*s\n", SPLENDOR_BC_TEXT - 1, entry);
            if (n > 0) len += (n < SPLENDOR_BC_TEXT + 1) ? n : SPLENDOR_BC_TEXT;
        }
    }
    if (len > 0 && out[len - 1] == '\n') out[len - 1] = '\0';
    else out[len] = '\0';
    return (*env)->NewStringUTF(env, out);
}
