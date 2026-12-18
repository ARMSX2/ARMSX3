package com.armsx2.runtime

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The handheld's screen while ARMSX3 runs on a TV.
 *
 * Android sends controller input to the screen that was used last. With ARMSX3 alone on the TV, a
 * touch on the handheld would hand that screen to the launcher, and the pads would go with it. So
 * the handheld shows this instead, and every key and stick movement it gets goes straight on to
 * ARMSX3 on the TV: the pads reach ARMSX3 whichever screen Android picks.
 */
class TvRemoteActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        // Focusable on purpose: an activity with no focusable window makes Android wait on it for
        // input until it reports the app as not responding. The keys it gets go on to the TV.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The TV is drawn on the handheld panel's clock, so the panel runs at the TV's 60 Hz while
        // this is up: at 120 Hz the two drift apart and the TV judders.
        runCatching {
            val tvHz = TvMode.tvRefreshRate(this@TvRemoteActivity)
            val modes = display?.supportedModes ?: emptyArray()
            val cur = display?.mode
            modes.filter { cur == null || (it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight) }
                .minByOrNull { kotlin.math.abs(it.refreshRate - tvHz) }
                ?.let { m -> window.attributes = window.attributes.also { it.preferredDisplayModeId = m.modeId } }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
        }
        root.addView(TextView(this).apply {
            text = "ARMSX3 is on your TV"
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Your controllers play there. Unplug the TV to bring ARMSX3 back."
            setTextColor(Color.argb(170, 255, 255, 255))
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(48, 24, 48, 0)
        })
        // A way back that needs no cable: TV mode off, ARMSX3 on this screen again.
        root.addView(android.widget.Button(this).apply {
            text = com.armsx2.i18n.I18n.get("tvmode.playHere")
            setOnClickListener {
                TvMode.playOnHandheld()
                finish()
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 48 })
        setContentView(root)
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    // Android only redraws menus for keys reaching a focused view; the TV window never has window
    // focus (this one does), so its content view is focused by hand before the key goes on.
    private fun focusTv(main: MainActivityRuntime) {
        runCatching {
            val decor = main.window.decorView
            if (decor.findFocus() == null) {
                val content = decor.findViewById<android.view.ViewGroup>(android.R.id.content)
                val v = content?.getChildAt(0) ?: content ?: decor
                v.isFocusable = true
                v.isFocusableInTouchMode = true
                v.requestFocus()
            }
        }
    }

    /** A dialog showing on the TV, which then gets the pads instead of the screen under it. */
    private fun tvDialog(main: MainActivityRuntime): android.view.View? {
        val id = main.window.decorView.display?.displayId ?: return null
        return com.armsx2.input.SonyPadWindows.topDialog(id)?.peekDecorView()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val main = MainActivityRuntime.instance ?: return super.dispatchKeyEvent(event)
        tvDialog(main)?.let { dialog ->
            if (dialog.dispatchKeyEvent(event)) return true
            // A key sent by hand gets none of Android's fallbacks: Cross presses (DPAD_CENTER) and
            // Circle closes (BACK) as they do in a dialog that has the focus.
            val fallback = when (event.keyCode) {
                KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_DPAD_CENTER
                KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BACK
                else -> return true
            }
            dialog.dispatchKeyEvent(KeyEvent(event.downTime, event.eventTime, event.action, fallback,
                event.repeatCount, event.metaState, event.deviceId, 0, event.flags, event.source))
            return true
        }
        focusTv(main)
        return main.dispatchKeyEvent(event) || event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val main = MainActivityRuntime.instance ?: return super.dispatchGenericMotionEvent(event)
        tvDialog(main)?.let { it.dispatchGenericMotionEvent(event); return true }
        return main.dispatchGenericMotionEvent(event)
    }

    companion object {
        @Volatile var current: TvRemoteActivity? = null
    }
}
