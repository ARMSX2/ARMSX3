package com.armsx2.input

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider

/**
 * [SonyPadLayout]'s correction for the windows MainActivityRuntime never sees. A dialog, a bottom
 * sheet or a dropdown menu is an Android window of its own: while one is up its keys go straight to
 * it, past the activity, where the app's own window is corrected. Uncorrected, a scrambled pad
 * would confirm a dialog with Circle and cancel it with Cross, the other way round from everywhere
 * else.
 */
object SonyPadWindows {
    /**
     * A dialog's window callback with the correction in front of it, and the D-pad made to work
     * there. On the Odin 3 and handhelds like it the D-pad is a HAT axis, never a key, and the
     * activity turns it into menu moves itself; a dialog never saw a D-pad press at all, so a
     * controller could not reach any of its buttons. Here the HAT (and the left stick, pushed past
     * half) becomes D-pad key presses for the dialog's own focus to follow, and pad input shows the
     * focus ring as it does in the app's window. Cross confirms and Circle cancels through Android's
     * own fallbacks (DPAD_CENTER and BACK).
     */
    private class Corrected(private val base: Window.Callback, private val window: Window) : Window.Callback by base {
        private var heldX = 0
        private var heldY = 0

        /**
         * The first pad press in a dialog still in touch mode (the pad's HAT never leaves it) only
         * takes the dialog out of it: Compose's buttons cannot take focus in touch mode, which is
         * why asking for focus as the dialog opened did nothing. [padEntered] then tells the dialog
         * to put its focus on its first button, so the press shows where the selection is, as the
         * app's own screens do. True when the press was spent that way.
         */
        private fun enterPadMode(): Boolean {
            val decor = window.peekDecorView() ?: return false
            if (!decor.isInTouchMode) return false
            (compose(decor) ?: decor).requestFocusFromTouch()
            padEntered.intValue++
            return true
        }

        private fun compose(v: View): View? {
            if (v.javaClass.name.endsWith("AndroidComposeView")) return v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) compose(v.getChildAt(i))?.let { return it }
            return null
        }

        private fun press(code: Int, source: MotionEvent) {
            if (enterPadMode()) return
            val now = android.os.SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0, source.deviceId, 0, 0, InputDevice.SOURCE_DPAD)
            base.dispatchKeyEvent(down)
            base.dispatchKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
        }

        /** The direction an axis pair points, -1/0/1 each way, the HAT first. */
        private fun direction(event: MotionEvent, axis: Int, stick: Int): Int {
            val hat = event.getAxisValue(axis)
            val v = if (hat != 0f) hat else event.getAxisValue(stick).takeIf { kotlin.math.abs(it) > 0.5f } ?: 0f
            return if (v > 0.5f) 1 else if (v < -0.5f) -1 else 0
        }

        private fun dpad(event: MotionEvent): Boolean {
            if (event.actionMasked != MotionEvent.ACTION_MOVE ||
                !(event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.isFromSource(InputDevice.SOURCE_GAMEPAD))
            ) return false
            val x = direction(event, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_X)
            val y = direction(event, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_Y)
            // Once per push, as a key press is.
            if (x != heldX && x != 0) press(if (x > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT, event)
            if (y != heldY && y != 0) press(if (y > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP, event)
            heldX = x
            heldY = y
            return true
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            com.armsx2.ui.common.PadInput.onKey(event)
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                (KeyEvent.isGamepadButton(event.keyCode) || event.keyCode in DPAD_KEYS) &&
                event.keyCode != KeyEvent.KEYCODE_BUTTON_B && enterPadMode()
            ) return true
            val fixed = SonyPadLayout.fixKey(event)
            if (fixed === event) return base.dispatchKeyEvent(event)
            return SonyPadLayout.dispatchFixed(fixed) { base.dispatchKeyEvent(it) }
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            com.armsx2.ui.common.PadInput.onMotion(event)
            if (dpad(event)) return true
            val fixed = SonyPadLayout.fixMotion(event)
            if (fixed === event) return base.dispatchGenericMotionEvent(event)
            try {
                return base.dispatchGenericMotionEvent(fixed)
            } finally {
                fixed.recycle()
            }
        }
    }

    /**
     * A popup (a dropdown menu) has no window callback to stand in front of. Its root view hears
     * the keys the menu left unhandled instead, which for these pads are the face and shoulder
     * buttons, and sends them on corrected. The release of a key taken here comes back here too.
     * A class of its own so that Android 8, which lacks the listener type, never loads it.
     */
    @RequiresApi(Build.VERSION_CODES.P)
    private object PopupKeys {
        private val listener = View.OnUnhandledKeyEventListener { root, event ->
            val fixed = SonyPadLayout.fixKey(event)
            fixed !== event && SonyPadLayout.dispatchFixed(fixed) { root.dispatchKeyEvent(it) }
        }

        fun listenOn(root: View): () -> Unit {
            root.addOnUnhandledKeyEventListener(listener)
            return { root.removeOnUnhandledKeyEventListener(listener) }
        }
    }

    /** Counts the times a dialog left touch mode for the pad; a dialog re-places its focus on it. */
    val padEntered = androidx.compose.runtime.mutableIntStateOf(0)

    private val DPAD_KEYS = intArrayOf(
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER,
    )

    /** Corrects [window], a dialog's. Call it once the dialog is created; it goes with its window. */
    fun correct(window: Window?) {
        val base = window?.callback ?: return
        if (base !is Corrected) {
            window.callback = Corrected(base, window)
            synchronized(open) {
                open.removeAll { it.get() == null }
                open.add(java.lang.ref.WeakReference(window))
            }
        }
    }

    private val open = ArrayList<java.lang.ref.WeakReference<Window>>()

    /**
     * The newest dialog showing on [displayId], for TV mode: there the handheld's window has the
     * input focus and hands every key on (TvRemoteActivity), so a dialog on the TV gets nothing
     * unless it is sent there.
     */
    fun topDialog(displayId: Int): Window? = synchronized(open) {
        open.removeAll { it.get() == null }
        open.asReversed().firstNotNullOfOrNull { ref ->
            ref.get()?.takeIf { w ->
                val decor = w.peekDecorView()
                decor != null && decor.isAttachedToWindow && decor.isShown && decor.display?.displayId == displayId
            }
        }
    }

    /** Corrects the window [view] is in, unless that is the activity's own. Returns how to undo it. */
    fun install(view: View): () -> Unit {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            correct(window)
            return {}
        }
        // Android 8 has no way in for a popup: there one is left as it is.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return {}
        val root = view.rootView
        if (root === view.context.activity()?.window?.decorView) return {}
        return PopupKeys.listenOn(root)
    }

    private tailrec fun Context.activity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activity()
        else -> null
    }
}

/**
 * Corrects a scrambled PlayStation pad ([SonyPadLayout]) in the dialog, bottom sheet or dropdown
 * menu this is composed in, which is a window of its own ([SonyPadWindows]). Call it once anywhere
 * in that content; it draws nothing, and does nothing for any other pad.
 */
@Composable
fun SonyPadKeysHere() {
    val view = LocalView.current
    DisposableEffect(view) {
        val undo = SonyPadWindows.install(view)
        onDispose { undo() }
    }
}
