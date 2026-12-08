package com.ogmediaapps.eventbox.view

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.ogmediaapps.eventbox.OGEventBoxLog
import com.ogmediaapps.eventbox.R
import com.ogmediaapps.eventbox.data.OGEventBoxRepository
import com.ogmediaapps.eventbox.model.OGEventBoxBackgroundMode
import com.ogmediaapps.eventbox.sensor.OGEventBoxShakeDetector
import com.ogmediaapps.eventbox.viewmodel.OGEventBoxViewModel
import com.ogmediaapps.eventbox.safeOr
import com.ogmediaapps.eventbox.safely

/**
 * Keeps exactly one [OGEventBoxView] over whichever Activity is in front, for as long as debug mode
 * is on. With [OGEventBoxBackgroundMode.AUTO] or [OGEventBoxBackgroundMode.OVERLAY_ONLY] and the
 * "Display over other apps" permission granted, it uses a system overlay window instead while the
 * app is in the background.
 *
 * The box gets a window of its own (`TYPE_APPLICATION`) on the Activity's token, allowing it to sit
 * above dialogs without requiring `SYSTEM_ALERT_WINDOW` permission.
 */
@SuppressLint("StaticFieldLeak")
internal object OGEventBoxOverlay : Application.ActivityLifecycleCallbacks {

    val viewModel = OGEventBoxViewModel()

    private var installed = false
    private var currentActivity: Activity? = null
    private var view: OGEventBoxView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var watchedDecor: View? = null
    private var hostWindowManager: WindowManager? = null
    private var attachedTarget = Target.NONE
    private var startedCount = 0
    private var appContext: Context? = null

    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
        // The Activity also loses focus when the box's own search field takes it; re-adding the
        // window then would throw the keyboard away, so only raise for other windows.
        if (!hasFocus && view?.isSearchInputFocused != true) view?.postDelayed(raiseRunnable, RAISE_DELAY_MS)
    }
    private val raiseRunnable = Runnable { raiseAboveNewWindows() }

    /** Created on first use, so nothing sensor-related exists while shake is off. */
    private var shakeDetector: OGEventBoxShakeDetector? = null

    init {
        OGEventBoxRepository.onStateChangedListener = {
            sync()
            // Ending a session turns a tester's "shake off" back on.
            updateShakeListener()
        }
    }

    fun install(application: Application) {
        if (installed) return
        installed = true
        appContext = application
        // Start from the host's defaults (expanded, pinned), which are set before install.
        viewModel.resetSessionState(application)
        application.registerActivityLifecycleCallbacks(this)
    }

    /** True when the box should be on screen: a session runs and it is not hidden. */
    private val shouldShow: Boolean
        get() = OGEventBoxRepository.isActive && !OGEventBoxRepository.isHidden

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun resetPosition() {
        viewModel.resetSessionState()
    }

    /**
     * Attaches or removes the box so it matches [OGEventBoxRepository.isActive] and
     * [OGEventBoxRepository.isHidden]. Safe from any thread.
     */
    fun sync() {
        safely {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (shouldShow) attach() else detach()
            } else {
                mainHandler.post { if (shouldShow) attach() else detach() }
            }
        }
    }

    // =========================================================================
    // Shake
    // =========================================================================

    /**
     * Starts or stops the shake listener. It runs only while shake is on, the box is allowed in
     * this build and the app is in the foreground. Safe from any thread.
     */
    fun updateShakeListener() {
        safely {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                applyShakeListener()
            } else {
                mainHandler.post { applyShakeListener() }
            }
        }
    }

    private fun applyShakeListener() {
        val context = appContext
        val wanted = context != null && startedCount > 0 &&
            OGEventBoxRepository.shakeEnabled && !OGEventBoxRepository.shakeOffByTester &&
            OGEventBoxRepository.debugModeEnabled
        if (wanted && context != null) {
            val detector = shakeDetector ?: OGEventBoxShakeDetector { onShake() }.also { shakeDetector = it }
            detector.thresholdMs2 = OGEventBoxRepository.shakeSensitivity.thresholdMs2
            detector.start(context)
        } else {
            shakeDetector?.stop()
        }
    }

    /** Main thread. What a shake does depends on the box's state; see the README. */
    private fun onShake() {
        val context = appContext ?: return
        if (!OGEventBoxRepository.shakeEnabled || OGEventBoxRepository.shakeOffByTester ||
            !OGEventBoxRepository.debugModeEnabled
        ) {
            return
        }
        // Never pull the box away from under a finger or a keyboard.
        if (view?.isBusy == true) return
        when {
            !OGEventBoxRepository.isActive -> {
                if (OGEventBoxLog.setEnabled(context, true)) {
                    val minutes = OGEventBoxRepository.remainingMinutes(context)
                    confirmShown(context.getString(R.string.og_event_box_shake_enabled, minutes))
                }
            }
            OGEventBoxRepository.isHidden -> {
                if (OGEventBoxRepository.setHidden(false)) {
                    confirmShown(context.getString(R.string.og_event_box_shake_shown))
                }
            }
            OGEventBoxRepository.canShakeEndSession -> {
                // Same as dropping the box on the close target; give the haptic while it is attached.
                view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                viewModel.closeTargetDropped(context)
                showToast(context.getString(R.string.og_event_box_shake_ended))
            }
            OGEventBoxRepository.canShakeDisabled -> {
                // The box is about to go, so give the haptic while it is still attached.
                view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (OGEventBoxRepository.setHidden(true)) {
                    showToast(context.getString(R.string.og_event_box_shake_hidden))
                }
            }
            // Visible, and a shake may not hide it: open the panel if it is shrunk to the bubble.
            else -> {
                val box = view
                if (box != null && box.expandFromShake()) {
                    box.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
            }
        }
    }

    private fun confirmShown(message: String) {
        // The window was just added; post so the haptic runs once the view is attached.
        view?.let { box -> box.post { box.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) } }
        showToast(message)
    }

    private fun showToast(message: String) {
        val context = appContext ?: return
        safely { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }

    /** Updates the resizing controls in the active view, if attached. Safe from any thread. */
    fun updateResizingState() {
        safely {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                view?.updateResizingState()
            } else {
                mainHandler.post { view?.updateResizingState() }
            }
        }
    }

    /** Re-applies the shown components and defaults in the active view, if attached. Safe from any thread. */
    fun updateComponents() {
        safely {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                view?.updateComponents()
            } else {
                mainHandler.post { view?.updateComponents() }
            }
        }
    }

    /** Re-applies the panel opacity in the active view, if attached. Safe from any thread. */
    fun updatePanelAlpha() {
        safely {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                view?.applyPanelAlpha()
            } else {
                mainHandler.post { view?.applyPanelAlpha() }
            }
        }
    }

    private enum class Target { NONE, ACTIVITY, OVERLAY }

    private fun desiredTarget(): Target {
        val mode = OGEventBoxRepository.backgroundMode
        val overlayOk = mode != OGEventBoxBackgroundMode.OFF && canDrawOverlays(appContext)
        return when {
            mode == OGEventBoxBackgroundMode.OVERLAY_ONLY -> if (overlayOk) Target.OVERLAY else Target.NONE
            currentActivity != null -> Target.ACTIVITY
            overlayOk && startedCount == 0 -> Target.OVERLAY
            else -> Target.NONE
        }
    }

    private fun attach() {
        val target = desiredTarget()
        val activity = currentActivity
        if (target == attachedTarget && (target != Target.ACTIVITY || view?.context === activity)) return
        detach()
        when (target) {
            Target.ACTIVITY -> attachToActivity(activity ?: return)
            Target.OVERLAY -> attachOverlay()
            Target.NONE -> Unit
        }
    }

    private fun attachToActivity(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val box = OGEventBoxView(activity, viewModel)
        val params = OGEventBoxView.windowParams(activity)
        val added = runCatching {
            box.bindWindow(activity.windowManager, params)
            activity.windowManager.addView(box, params)
        }.isSuccess
        if (added) {
            windowParams = params
            hostWindowManager = activity.windowManager
        } else {
            val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            box.bindWindow(null, null)
            content.addView(
                box,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            windowParams = null
            hostWindowManager = null
        }
        view = box
        attachedTarget = Target.ACTIVITY
        watchWindowFocus(activity)
    }

    private fun attachOverlay() {
        val context = appContext ?: return
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val box = OGEventBoxView(context, viewModel)
        val params = OGEventBoxView.overlayWindowParams()
        val added = runCatching {
            box.bindWindow(manager, params)
            manager.addView(box, params)
        }.isSuccess
        if (!added) return
        view = box
        windowParams = params
        hostWindowManager = manager
        attachedTarget = Target.OVERLAY
    }

    private fun detach() {
        stopWatchingWindowFocus()
        view?.let { box ->
            box.onDetaching()
            box.removeCallbacks(raiseRunnable)
            safely {
                if (windowParams != null) {
                    hostWindowManager?.removeViewImmediate(box)
                } else {
                    (box.parent as? ViewGroup)?.removeView(box)
                }
            }
        }
        view = null
        windowParams = null
        hostWindowManager = null
        attachedTarget = Target.NONE
    }

    /** True if the app may draw over other apps. Never throws. */
    fun canDrawOverlays(context: Context?): Boolean {
        if (context == null) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return safeOr(false) { Settings.canDrawOverlays(context) }
    }

    private fun raiseAboveNewWindows() {
        if (attachedTarget != Target.ACTIVITY) return
        val activity = currentActivity ?: return
        val box = view ?: return
        val params = windowParams ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        if (box.isSearchInputFocused) return
        safely {
            activity.windowManager.removeViewImmediate(box)
            activity.windowManager.addView(box, params)
        }
    }

    private fun watchWindowFocus(activity: Activity) {
        stopWatchingWindowFocus()
        if (windowParams == null) return
        val decor = activity.window.decorView
        decor.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        watchedDecor = decor
    }

    private fun stopWatchingWindowFocus() {
        watchedDecor?.let { decor ->
            safely { decor.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener) }
        }
        watchedDecor = null
    }

    override fun onActivityResumed(activity: Activity) {
        currentActivity = activity
        sync()
    }

    override fun onActivityPaused(activity: Activity) {
        if (currentActivity !== activity) return
        // A pause alone (system permission dialog, other translucent screen) keeps the box where it
        // is; the activity is only dropped once it finishes or stops (see onActivityStopped).
        if (!activity.isFinishing) return
        currentActivity = null
        if (OGEventBoxRepository.isActive) sync() else detach()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) {
        startedCount++
        if (startedCount == 1) applyShakeListener()
    }

    override fun onActivityStopped(activity: Activity) {
        if (startedCount > 0) startedCount--
        if (currentActivity === activity) {
            // Stopped without another Activity taking over (e.g. the app went to the background).
            currentActivity = null
            if (OGEventBoxRepository.isActive) sync() else detach()
        }
        // Last Activity gone: the app is in the background, so hand over to the overlay if allowed,
        // and stop listening for shakes (Android 9+ would not deliver them anyway).
        if (startedCount == 0) {
            sync()
            applyShakeListener()
        }
    }
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) {
        if (currentActivity === activity) {
            currentActivity = null
            if (OGEventBoxRepository.isActive) sync() else detach()
        }
    }

    private const val RAISE_DELAY_MS = 150L
}
