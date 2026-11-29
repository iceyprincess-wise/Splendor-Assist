package com.assistant

/**
 * Phase 1 foundation: the connection + permission state of the Shizuku
 * shell channel, and the setup guide the UI will render from it.
 *
 * No UI is built here — this file is the seam the UI piece will consume:
 * it asks [ShizukuShellExecutor.state] and renders
 * [ShizukuSetupGuide.steps] in order. Nothing in this file touches the
 * Shizuku API directly, so it is safe to call from anywhere, even when
 * the Shizuku app is not installed.
 */
enum class ShizukuConnectionState {
    /** moe.shizuku.privileged.api is not installed. */
    NOT_INSTALLED,

    /** Installed, but the server is not running (binder dead / not
        reachable). On a non-rooted phone the server must be re-started
        after every reboot (wireless debugging / LADB). */
    SERVER_STOPPED,

    /** Server alive, but this app has not been granted permission in
        the Shizuku app yet. */
    PERMISSION_DENIED,

    /** Server alive, permission not granted, and the user chose
        "Deny and don't ask again" — the in-app request cannot be shown;
        the user must re-enable it inside the Shizuku app. */
    PERMISSION_RATIONALE,

    /** Server alive and permission granted — the shell executor is usable. */
    READY
}

/** One step of the setup flow, in the order the UI shows them. */
data class ShizukuSetupStep(
    val title: String,
    val detail: String,
    val done: Boolean
)

/**
 * The setup flow as data. The UI piece renders these steps and calls
 * [ShizukuShellExecutor.requestPermission] for the permission step.
 * Ed has no home Wi-Fi (MiFi only), so the trusted-Wi-Fi auto-start is
 * likely no help to him — step 2 says the server restart plainly.
 */
object ShizukuSetupGuide {

    fun steps(state: ShizukuConnectionState, shellBound: Boolean = false): List<ShizukuSetupStep> {
        val installed = state != ShizukuConnectionState.NOT_INSTALLED
        val serverUp = installed && state != ShizukuConnectionState.SERVER_STOPPED
        val granted = state == ShizukuConnectionState.READY
        return listOf(
            ShizukuSetupStep(
                title = "Install the Shizuku app",
                detail = "From " + ShizukuShellExecutor.SHIZUKU_DOWNLOAD_URL +
                    " (package " + ShizukuShellExecutor.SHIZUKU_PACKAGE + ").",
                done = installed
            ),
            ShizukuSetupStep(
                title = "Start the Shizuku server",
                detail = "Start it from the Shizuku app (wireless debugging / LADB). " +
                    "It must be re-started after every reboot.",
                done = serverUp
            ),
            ShizukuSetupStep(
                title = "Allow Splendor Assist in the Shizuku app",
                detail = if (state == ShizukuConnectionState.PERMISSION_RATIONALE)
                    "Permission was denied with \"don't ask again\" — re-enable it " +
                        "inside the Shizuku app; the in-app request cannot be shown."
                else
                    "Tap to request — the Shizuku app asks once, then it is remembered.",
                done = granted
            ),
            ShizukuSetupStep(
                title = "Ready",
                detail = if (shellBound)
                    "Shell commands (dumpsys, svc, cmd wifi, ping) run as shell uid 2000."
                else
                    "Permission granted, but the shell service is not bound yet — it binds on the next command or monitor tick.",
                done = granted && shellBound
            )
        )
    }
}
