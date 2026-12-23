/*
 * native_crash_logger.c — in-process native crash logger (Dec 10 crash round).
 *
 * PROBLEM (PROVEN by absence at HEAD 38803ed): the app had NO in-process
 * native crash logger. CrashForensics only arms a Java watchdog;
 * ApplicationExitInfo.traceInputStream came back NULL for pid 13886
 * (SIGSEGV, status 11) and the /data/tombstones fallback found nothing,
 * so the faulting symbol was UNVERIFIED. A native crash was structurally
 * unobservable.
 *
 * DESIGN (conservative, combined): installed from JNI_OnLoad, BEFORE any
 * vision/native work runs.
 *   Phase 1 — async-signal-safe ONLY: open, write (signal, code, fault
 *   address, pid, tid, fault PC / LR / SP on AArch64), fsync, close.
 *   Nothing in Phase 1 allocates, locks, or calls into libc beyond the
 *   async-signal-safe set, so the record survives even if the fault
 *   corrupted the heap.
 *   Phase 2 — best-effort symbolication of fault PC + LR only, in a
 *   SECOND open (Phase 1 is already fsynced to disk, so a fault inside
 *   dladdr loses nothing). dladdr is NOT async-signal-safe; a re-entrant
 *   fault exits via the g_in_handler guard instead of recursing.
 *   NO _Unwind_Backtrace in this piece: its link behaviour in this
 *   NDK/CMake setup is UNVERIFIED (follow-up — add it only after CI
 *   proves the link). PC + LR + dladdr covers the faulting frame, which
 *   is what the Dec 10 crash lacked.
 *   After logging, the saved old handler is restored and the signal is
 *   re-raised, so debuggerd still writes its tombstone and the process
 *   still dies with the original signal — this logger ADDS a record, it
 *   never masks or swallows a crash.
 *
 * PATH: default /sdcard/Splendor-Assist/native_sig_crash.txt (the app's
 * proven writable log path). Kotlin may pass the app filesDir path via
 * nativeSetCrashLogPath() at startup (App.onCreate, guarded) — the
 * filesDir file is the preferred record; the /sdcard default stays as
 * fallback when the setter was never called.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>
#include <ucontext.h>
#include <unistd.h>

#define SPLENDOR_CRASH_LOG_DEFAULT "/sdcard/Splendor-Assist/native_sig_crash.txt"
#define SPLENDOR_CRASH_ALT_STACK_SIZE (64 * 1024)
#define SPLENDOR_CRASH_MAX_PATH 512

static char g_crash_log_path[SPLENDOR_CRASH_MAX_PATH] = SPLENDOR_CRASH_LOG_DEFAULT;
static uint8_t g_alt_stack[SPLENDOR_CRASH_ALT_STACK_SIZE];
static struct sigaction g_old_sa[32];
static volatile sig_atomic_t g_in_handler = 0;
static volatile sig_atomic_t g_logger_installed = 0;

static void safe_write_str(int fd, const char *s) {
    if (!s) return;
    size_t len = 0;
    while (s[len] != '\0') len++;
    if (len > 0) {
        ssize_t unused = write(fd, s, len);
        (void)unused;
    }
}

static void safe_write_hex(int fd, uintptr_t v) {
    char buf[2 + sizeof(uintptr_t) * 2 + 1];
    static const char hex[] = "0123456789abcdef";
    buf[0] = '0';
    buf[1] = 'x';
    int n = (int)(sizeof(uintptr_t) * 2);
    for (int i = n - 1; i >= 0; --i) {
        buf[2 + i] = hex[v & 0xFu];
        v >>= 4;
    }
    buf[2 + n] = '\0';
    safe_write_str(fd, buf);
}

static void safe_write_dec(int fd, long v) {
    char buf[32];
    int pos = 0;
    if (v < 0) {
        buf[pos++] = '-';
        v = -v;
    }
    char rev[24];
    int r = 0;
    do {
        rev[r++] = (char)('0' + (v % 10));
        v /= 10;
    } while (v > 0 && r < 24);
    while (r > 0) buf[pos++] = rev[--r];
    buf[pos] = '\0';
    safe_write_str(fd, buf);
}

/* Phase 2 only: dladdr is NOT async-signal-safe. Called after Phase 1 is
 * already fsynced + closed, and guarded by g_in_handler re-entry exit. */
static void write_frame_info(int fd, int idx, uintptr_t pc) {
    safe_write_str(fd, "  #");
    safe_write_dec(fd, idx);
    safe_write_str(fd, " pc=");
    safe_write_hex(fd, pc);
    Dl_info info;
    if (dladdr((void *)pc, &info) != 0) {
        uintptr_t base = (uintptr_t)info.dli_fbase;
        safe_write_str(fd, " rel=");
        safe_write_hex(fd, pc >= base ? (pc - base) : 0);
        safe_write_str(fd, " lib=");
        safe_write_str(fd, info.dli_fname ? info.dli_fname : "<unknown>");
        if (info.dli_sname) {
            safe_write_str(fd, " sym=");
            safe_write_str(fd, info.dli_sname);
        }
    } else {
        safe_write_str(fd, " lib=<unmapped>");
    }
    safe_write_str(fd, "\n");
}

static void splendor_crash_handler(int sig, siginfo_t *info, void *uctx) {
    if (g_in_handler) {
        _exit(128 + sig);
    }
    g_in_handler = 1;

    uintptr_t pc = 0, lr = 0, sp = 0;
#if defined(__aarch64__)
    if (uctx) {
        ucontext_t *uc = (ucontext_t *)uctx;
        pc = (uintptr_t)uc->uc_mcontext.pc;
        lr = (uintptr_t)uc->uc_mcontext.regs[30];
        sp = (uintptr_t)uc->uc_mcontext.sp;
    }
#endif

    /* Phase 1 — async-signal-safe only. */
    int fd = open(g_crash_log_path, O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (fd >= 0) {
        safe_write_str(fd, "\n===== NATIVE SIGNAL CRASH =====\n");
        safe_write_str(fd, "pid=");
        safe_write_dec(fd, (long)getpid());
        safe_write_str(fd, " tid=");
        safe_write_dec(fd, (long)gettid());
        safe_write_str(fd, " sig=");
        safe_write_dec(fd, (long)sig);
        if (info) {
            safe_write_str(fd, " code=");
            safe_write_dec(fd, (long)info->si_code);
            safe_write_str(fd, " fault_addr=");
            safe_write_hex(fd, (uintptr_t)info->si_addr);
        }
        safe_write_str(fd, "\n");
        safe_write_str(fd, "pc=");
        safe_write_hex(fd, pc);
        safe_write_str(fd, "\n");
        safe_write_str(fd, "lr=");
        safe_write_hex(fd, lr);
        safe_write_str(fd, "\n");
        safe_write_str(fd, "sp=");
        safe_write_hex(fd, sp);
        safe_write_str(fd, "\n");
        safe_write_str(fd, "===============================\n");
        fsync(fd);
        close(fd);
    }

    /* Phase 2 — best-effort symbolication of fault PC + LR, second open. */
    int fd2 = open(g_crash_log_path, O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (fd2 >= 0) {
        safe_write_str(fd2, "--- symbolication (best-effort, dladdr) ---\n");
        write_frame_info(fd2, 0, pc);
        write_frame_info(fd2, 1, lr);
        safe_write_str(fd2, "------------------------------------------\n");
        fsync(fd2);
        close(fd2);
    }

    /* Chain to the previous handler so debuggerd still writes a tombstone
     * and the process dies with the original signal. */
    if (sig > 0 && sig < 32) {
        struct sigaction *old = &g_old_sa[sig];
        if (old->sa_handler == SIG_IGN) {
            _exit(128 + sig);
        }
        sigaction(sig, old, NULL);
    }
    raise(sig);
    _exit(128 + sig); /* raise() should not return; belt and braces. */
}

void splendor_set_crash_log_path(const char *path) {
    if (path == NULL || path[0] == '\0') return;
    size_t i = 0;
    while (path[i] != '\0' && i < SPLENDOR_CRASH_MAX_PATH - 1) {
        g_crash_log_path[i] = path[i];
        i++;
    }
    g_crash_log_path[i] = '\0';
}

JNIEXPORT void JNICALL
Java_com_assistant_NativeBridge_nativeSetCrashLogPath(JNIEnv *env, jclass clazz, jstring path) {
    (void)clazz;
    if (path == NULL) return;
    const char *utf = (*env)->GetStringUTFChars(env, path, NULL);
    if (utf == NULL) return;
    splendor_set_crash_log_path(utf);
    (*env)->ReleaseStringUTFChars(env, path, utf);
}

void splendor_install_native_crash_logger(void) {
    if (g_logger_installed) return;
    g_logger_installed = 1;

    stack_t ss;
    memset(&ss, 0, sizeof(ss));
    ss.ss_sp = g_alt_stack;
    ss.ss_size = SPLENDOR_CRASH_ALT_STACK_SIZE;
    ss.ss_flags = 0;
    sigaltstack(&ss, NULL);

    static const int sigs[] = {SIGSEGV, SIGABRT, SIGBUS, SIGFPE, SIGILL};
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = splendor_crash_handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);

    for (size_t i = 0; i < sizeof(sigs) / sizeof(sigs[0]); ++i) {
        int s = sigs[i];
        if (s > 0 && s < 32) {
            sigaction(s, &sa, &g_old_sa[s]);
        }
    }
}
