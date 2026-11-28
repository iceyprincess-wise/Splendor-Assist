package com.assistant

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.assistant.diagnostic.RuntimeLogger
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 1 foundation: the ONE shell executor in the repo. Every authority
 * (Execution, Capture, Diagnostics, Network) calls this object; no
 * authority shells out on its own, and the app process never calls
 * Runtime.exec / ProcessBuilder (zero hits in the repo today).
 *
 * HOW SHELL COMMANDS RUN (Shizuku API 13.1.5, verified against the AAR
 * with javap 2026-11-28): Shizuku.newProcess DOES NOT EXIST in 13.1.5 —
 * it was announced for removal in 13.1.1 and is gone. The supported path
 * is a UserService: [ShellUserService] runs in a separate process as
 * shell (uid 2000) and executes commands there. This executor owns the
 * Shizuku connection and the binding to that service; [runCommand]
 * forwards through the AIDL. There is NO command path that does not go
 * through the bound service.
 *
 * MEASURED COST (Phase 0, Ed's phone, shell uid 2000 via LADB): one
 * `input` call costs 114–281ms, mean ~172ms — a fork-per-gesture
 * backend is the SLOW path. This executor is for observability and
 * setup commands (dumpsys, svc, cmd wifi, ping, pm grant), NOT for the
 * hot input path. Backend 3 (binder injection, no fork per gesture) is
 * the fast path and the priority; it will bind its own UserService
 * through the same connection this object owns.
 *
 * FAIL-OPEN (mirrors NativeBridge): Shizuku absent, server stopped, or
 * permission denied returns a clear failure result / state — never a
 * crash, never a block. Every public function catches Throwable.
 * Callers must call [runCommand] off the main thread: the binder call
 * blocks until the service answers or its timeout fires.
 */
object ShizukuShellExecutor {

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    const val SHELL_UID = 2000
    const val ROOT_UID = 0
    const val READ_LOGS_PERMISSION = "android.permission.READ_LOGS"
    const val PERMISSION_REQUEST_CODE = 1001

    private const val TAG = "ShizukuShellExecutor"
    private const val PACKAGE_NAME = "com.assistant.overlay"
    private const val SERVICE_VERSION = 1
    private const val SERVICE_TAG = "splendor-shell-service"
    private const val DEFAULT_TIMEOUT_MS = 10_000L

    /** One shell command result. [ok] is true only on exit code 0. */
    data class ShellResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        val error: String?
    ) {
        val ok: Boolean get() = error == null && !timedOut && exitCode == 0
    }

    @Volatile
    private var binderAlive = false

    @Volatile
    private var shellServiceBound = false

    @Volatile
    private var shellService: IShellService? = null

    @Volatile
    private var lastPermissionResult: Int? = null

    @Volatile
    private var listenersRegistered = false

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        binderAlive = true
        log("SHIZUKU_BINDER_RECEIVED")
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        binderAlive = false
        shellServiceBound = false
        shellService = null
        log("SHIZUKU_BINDER_DEAD")
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PERMISSION_REQUEST_CODE) {
                lastPermissionResult = grantResult
                log("SHIZUKU_PERMISSION_RESULT code=$requestCode granted=${grantResult == PackageManager.PERMISSION_GRANTED}")
            }
        }

    private val shellServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            try {
                shellService = if (service != null) IShellService.Stub.asInterface(service) else null
                shellServiceBound = shellService != null
                log("SHIZUKU_SHELL_SERVICE_CONNECTED bound=$shellServiceBound")
            } catch (e: Throwable) {
                shellService = null
                shellServiceBound = false
                log("SHIZUKU_SHELL_SERVICE_CONNECT_FAILED " + e.toString())
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            shellServiceBound = false
            log("SHIZUKU_SHELL_SERVICE_DISCONNECTED")
        }
    }

    private fun log(message: String) {
        try {
            RuntimeLogger.log(message, TAG)
        } catch (e: Throwable) {
            try {
                android.util.Log.w(TAG, "RuntimeLogger failed: " + e.message)
            } catch (_: Throwable) {
            }
            try {
                android.util.Log.i(TAG, message)
            } catch (_: Throwable) {
            }
        }
    }

    /** True when the Shizuku app package is installed (says nothing about the server). */
    @JvmStatic
    fun isShizukuInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** True when the Shizuku server binder answers right now. */
    @JvmStatic
    fun isBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    /** True when this app holds the Shizuku permission. False when the binder is dead. */
    @JvmStatic
    fun isPermissionGranted(): Boolean {
        return try {
            if (Shizuku.isPreV11()) return false
            if (!isBinderAlive()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    /** Shell uid (2000) or root (0) when the server answers; null otherwise. */
    @JvmStatic
    fun serverUid(): Int? {
        return try {
            if (!isBinderAlive()) return null
            Shizuku.getUid()
        } catch (_: Throwable) {
            null
        }
    }

    /** Server version (13) when the server answers; null otherwise. */
    @JvmStatic
    fun serverVersion(): Int? {
        return try {
            if (!isBinderAlive()) return null
            Shizuku.getVersion()
        } catch (_: Throwable) {
            null
        }
    }

    /** True when the shell service is bound and commands can run. */
    @JvmStatic
    fun isShellServiceBound(): Boolean = shellServiceBound

    /** Current connection state, checked live (binder ping + permission). Never throws. */
    @JvmStatic
    fun state(context: Context): ShizukuConnectionState {
        return try {
            if (!isShizukuInstalled(context)) return ShizukuConnectionState.NOT_INSTALLED
            if (!isBinderAlive()) return ShizukuConnectionState.SERVER_STOPPED
            if (isPermissionGranted()) return ShizukuConnectionState.READY
            if (isRationale()) return ShizukuConnectionState.PERMISSION_RATIONALE
            ShizukuConnectionState.PERMISSION_DENIED
        } catch (_: Throwable) {
            ShizukuConnectionState.SERVER_STOPPED
        }
    }

    /** Same as [state], but also refreshes the cached binder flag the listeners maintain. */
    @JvmStatic
    fun ensureReady(context: Context): ShizukuConnectionState {
        val alive = isBinderAlive()
        binderAlive = alive
        if (!alive) {
            shellServiceBound = false
            shellService = null
        }
        return state(context)
    }

    /** True when the user chose "Deny and don't ask again" — the in-app request cannot be shown. */
    @JvmStatic
    fun isRationale(): Boolean {
        return try {
            if (!isBinderAlive()) return false
            Shizuku.shouldShowRequestPermissionRationale()
        } catch (_: Throwable) {
            false
        }
    }

    /** Ask the Shizuku app for permission (result arrives on the permission listener). No-op when the binder is dead. */
    @JvmStatic
    fun requestPermission() {
        try {
            if (Shizuku.isPreV11()) return
            if (!isBinderAlive()) return
            if (isPermissionGranted()) return
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (e: Throwable) {
            log("SHIZUKU_REQUEST_PERMISSION_FAILED " + e.toString())
        }
    }

    /** Register the binder + permission listeners. Idempotent; safe to call repeatedly. */
    @JvmStatic
    fun registerListeners() {
        if (listenersRegistered) return
        try {
            Shizuku.addBinderReceivedListener(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
            listenersRegistered = true
        } catch (e: Throwable) {
            log("SHIZUKU_REGISTER_LISTENERS_FAILED " + e.toString())
        }
    }

    /** Unregister the listeners. Idempotent. */
    @JvmStatic
    fun unregisterListeners() {
        if (!listenersRegistered) return
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
        } catch (_: Throwable) {
        }
        try {
            Shizuku.removeBinderDeadListener(binderDeadListener)
        } catch (_: Throwable) {
        }
        try {
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        } catch (_: Throwable) {
        }
        listenersRegistered = false
    }

    /**
     * Bind the shell UserService (daemon: it stays up across calls, so a
     * command never pays a process start). Async — [isShellServiceBound]
     * turns true in onServiceConnected. Returns false immediately when
     * the connection is not READY; never throws.
     */
    @JvmStatic
    fun bindShellService(context: Context): Boolean {
        return try {
            if (state(context) != ShizukuConnectionState.READY) return false
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.applicationContext, ShellUserService::class.java)
            ).daemon(true).version(SERVICE_VERSION).tag(SERVICE_TAG)
            Shizuku.bindUserService(args, shellServiceConnection)
            true
        } catch (e: Throwable) {
            log("SHIZUKU_BIND_SHELL_SERVICE_FAILED " + e.toString())
            false
        }
    }

    /** Unbind the shell UserService. The service process is NOT killed by unbind (Shizuku behaviour). */
    @JvmStatic
    fun unbindShellService(context: Context) {
        try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.applicationContext, ShellUserService::class.java)
            ).daemon(true).version(SERVICE_VERSION).tag(SERVICE_TAG)
            Shizuku.unbindUserService(args, shellServiceConnection, false)
        } catch (e: Throwable) {
            log("SHIZUKU_UNBIND_SHELL_SERVICE_FAILED " + e.toString())
        } finally {
            shellService = null
            shellServiceBound = false
        }
    }

    /**
     * Run one shell command through the bound service. The command runs
     * as shell (uid 2000). When the service is not bound the result is a
     * failure, never an exception. Call off the main thread.
     */
    @JvmStatic
    fun runCommand(argv: Array<String>, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellResult {
        val service = shellService
        if (service == null || !shellServiceBound) {
            return ShellResult(-1, "", "", false, "shell service not bound")
        }
        return try {
            val out = arrayOfNulls<String>(1)
            val err = arrayOfNulls<String>(1)
            val exit = service.runCommand(argv, timeoutMs, out, err)
            ShellResult(
                exitCode = exit,
                stdout = out[0] ?: "",
                stderr = err[0] ?: "",
                timedOut = exit == -2,
                error = if (exit == -1) (err[0] ?: "service failure") else null
            )
        } catch (e: Throwable) {
            shellServiceBound = false
            shellService = null
            ShellResult(-1, "", "", false, e.toString())
        }
    }

    /** Run one shell line via `sh -c`. Same failure contract as [runCommand]. */
    @JvmStatic
    fun runShellLine(line: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellResult {
        return runCommand(arrayOf("sh", "-c", line), timeoutMs)
    }

    /**
     * READ_LOGS grant path: `pm grant <package> android.permission.READ_LOGS`
     * run as shell. The permission must be declared in the manifest or
     * `pm grant` refuses it — it is declared (Phase 1). READ_LOGS is
     * signature|privileged, so the user cannot grant it; only the shell
     * can. Returns the raw command result; callers check [ShellResult.ok].
     */
    @JvmStatic
    fun grantReadLogs(): ShellResult {
        return runCommand(arrayOf("pm", "grant", PACKAGE_NAME, READ_LOGS_PERMISSION))
    }

    /** True when this app currently holds READ_LOGS (after a successful grant). */
    @JvmStatic
    fun isReadLogsGranted(context: Context): Boolean {
        return try {
            context.checkSelfPermission(READ_LOGS_PERMISSION) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    /** One-line diagnostics for the heal log / control room. Never throws. */
    @JvmStatic
    fun diagnostics(context: Context): String {
        return try {
            "installed=" + isShizukuInstalled(context) +
                " binderAlive=" + isBinderAlive() +
                " permission=" + isPermissionGranted() +
                " shellBound=" + shellServiceBound +
                " uid=" + (serverUid()?.toString() ?: "none") +
                " serverVersion=" + (serverVersion()?.toString() ?: "none") +
                " state=" + state(context).name
        } catch (_: Throwable) {
            "diagnostics failed"
        }
    }
}
