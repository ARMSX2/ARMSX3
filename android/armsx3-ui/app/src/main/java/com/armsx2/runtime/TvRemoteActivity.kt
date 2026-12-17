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
        // Never focusable: Android redraws and sends keys to the focused window, and that has to be
        // ARMSX3 on the TV. With nothing focusable here, focus stays there even after a touch.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        // The TV is drawn on the handheld panel's clock, so the panel runs at the TV's 60 Hz while
        // this is up: at 120 Hz the two drift apart and the TV judders.
        runCatching {
            val modes = display?.supportedModes ?: emptyArray()
            val cur = display?.mode
            modes.filter { cur == null || (it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight) }
                .minByOrNull { kotlin.math.abs(it.refreshRate - 60f) }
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
        setContentView(root)
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        MainActivityRuntime.instance?.dispatchKeyEvent(event) ?: super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        MainActivityRuntime.instance?.dispatchGenericMotionEvent(event) ?: super.dispatchGenericMotionEvent(event)

    companion object {
        @Volatile var current: TvRemoteActivity? = null
    }
}
