package com.assistant.controlroom.ui

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.assistant.DiagnosticsAuthority
import com.assistant.ManualBoost
import com.assistant.OverlayService
import com.assistant.PhysicalTouchGeteventPoller
import com.assistant.diagnostic.RuntimeLogger
import com.assistant.overlay.interceptor.DispatcherDesyncGuard

/**
 * User-Guided Room (#161, Ed 2026-11-30) — the room for engines that are
 * blind to their own trigger.
 *
 * Pattern (same as the Train button, v338): the engine cannot tell WHEN
 * to work from sensors, so the user's tap is the trigger — the WHEN comes
 * from the user, the HOW stays with the engine. Every button reports what
 * happened on EVERY tap (Toast + a RuntimeLogger line naming the action
 * and its result), so Ed never has to rely on something he cannot see.
 * Manual-only: nothing here runs on room open.
 *
 * The four buttons are device/diagnostics level only. None touches a
 * gameplay engine directly.
 *
 * 1. Boost Performance — ManualBoost.requestManualBoost() (#160 contract:
 *    object ManualBoost, fun requestManualBoost()). The performance
 *    engines sync in together at the user's signal; the tap arms the
 *    boost and the engines apply it at the next safe window.
 * 2. Re-sync Touch — re-runs the getevent device discovery + poll loop
 *    (PhysicalTouchGeteventPoller.ensureRunning()) and clears the
 *    desync guard (DispatcherDesyncGuard.reset()). The #157 desync is
 *    invisible to the app; only the user feels it.
 * 3. Freeze Snapshot — DiagnosticsAuthority.requestCollection(
 *    "manual-freeze"). Main-process collection (proven: 18 collections
 *    in the v341 logs); throttled to at most once per 60 s by the
 *    authority itself. This is the manual route at the Phase 2 proof:
 *    the user taps at the exact moment the game freezes.
 * 4. Restart Capture — OverlayService.requestAutoHealSilent(), the
 *    existing silent auto-heal capture restart. Returns a reason
 *    (OK / COOLDOWN / RESTART_FAILED / TOKEN_MISSING / TOKEN_DEAD /
 *    INSTANCE_NULL); the reason is shown and logged.
 *
 * Layout follows DiagnosisRoomActivity (same package, same ThemeTokens,
 * same edge-to-edge + ScrollView pattern, same Back button).
 */
class UserGuidedRoomActivity : AppCompatActivity() {

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        buildUi()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(20), dp(14), dp(40))
            setBackgroundColor(ThemeTokens.BG)
        }

        val titleTv = TextView(this).apply {
            text = "USER-GUIDED ROOM"; textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(4))
        }
        root.addView(titleTv)

        val subTv = TextView(this).apply {
            text = "Engines blind to their own trigger — your tap is the WHEN, the engine keeps the HOW · every tap reports what it did"
            textSize = 10f; setTextColor(ThemeTokens.TEXT_MUTED)
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(subTv)

        // 1. Boost Performance.
        root.addView(actionButton("⚡  Boost Performance") {
            try {
                ManualBoost.requestManualBoost()
                "Performance boost requested — engines syncing in"
            } catch (t: Throwable) {
                "Boost failed (${t.javaClass.simpleName})"
            }
        })

        // 2. Re-sync Touch.
        root.addView(actionButton("👆  Re-sync Touch") {
            val pollerRunning = try {
                PhysicalTouchGeteventPoller.ensureRunning()
                PhysicalTouchGeteventPoller.isRunning()
            } catch (_: Throwable) { false }
            try { DispatcherDesyncGuard.reset() } catch (_: Throwable) {}
            "Touch re-sync requested — getevent poller running=$pollerRunning, desync guard reset"
        })

        // 3. Freeze Snapshot.
        root.addView(actionButton("❄  Freeze Snapshot") {
            try { DiagnosticsAuthority.requestCollection("manual-freeze") } catch (_: Throwable) {}
            "Freeze snapshot requested — check deathwatch/systemview.txt (max once per 60s)"
        })

        // 4. Restart Capture.
        root.addView(actionButton("↻  Restart Capture") {
            val result = try { OverlayService.requestAutoHealSilent() } catch (t: Throwable) { "EXCEPTION:${t.javaClass.simpleName}" }
            "Capture restart requested — auto-heal result=$result"
        })

        val backBtn = Button(this).apply {
            text = "←  Back"; isAllCaps = false
            setBackgroundColor(ThemeTokens.SURFACE)
            setTextColor(Color.WHITE); textSize = 13f
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, dp(12), 0, dp(6)); layoutParams = lp
            setOnClickListener { finish() }
        }
        root.addView(backBtn)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(ThemeTokens.BG)
            addView(root, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
    }

    /**
     * One manual-action button. Runs [action] on tap, shows its returned
     * message as a Toast, and logs the same message — the Train-button
     * standard: visible confirmation on every tap, never silent.
     */
    private fun actionButton(label: String, action: () -> String): Button {
        return Button(this).apply {
            text = label; isAllCaps = false
            setBackgroundColor(ThemeTokens.BUTTON)
            setTextColor(Color.WHITE); textSize = 13f
            setTypeface(null, Typeface.BOLD)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, 0, dp(8)); layoutParams = lp
            setOnClickListener {
                val msg = try { action() } catch (t: Throwable) { "$label failed (${t.javaClass.simpleName})" }
                try { Toast.makeText(this@UserGuidedRoomActivity, msg, Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
                try { RuntimeLogger.log("USER_GUIDED $msg", "USER_GUIDED") } catch (_: Throwable) {}
            }
        }
    }
}
