package com.armsx2.runtime

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.mutableStateOf

/**
 * TV mode: while a game runs and a TV (or any presentation display) is connected, the game is drawn
 * on that display itself, in a window of its own, instead of on the handheld.
 *
 * Why: when a handheld like the Odin 3 mirrors to a TV, Android leaves the TV "inactive". The TV
 * gets a copy of the handheld panel's output and shows it at its own refresh clock, while the app
 * paces itself to the panel's. The two clocks drift, so the TV judders, falls behind, and can freeze
 * after the app is backed out of, even with the handheld screen switched off. A window ON the TV is
 * composed for the TV and paced by its own refresh, so none of that applies.
 *
 * The handheld keeps ARMSX3's window: the controllers, the touch controls and the menus stay there,
 * with black behind them where the game was. The emulator only ever draws into one window, the one
 * [EmulationSurface.owner] names.
 */
object TvMode {
    /** True while the game is on the TV; the handheld draws black behind its controls. */
    val active = mutableStateOf(false)

    private val handler = Handler(Looper.getMainLooper())
    private var presentation: Screen? = null
    private var gameActive = false
    private var appContext: Context? = null

    /** Start or stop TV mode for the current state: a game up, and a presentation display connected. */
    fun refresh(activity: Activity, gameActive: Boolean = this.gameActive) {
        this.gameActive = gameActive
        handler.post { apply(activity) }
    }

    private fun apply(activity: Activity) {
        val target = if (gameActive && !activity.isFinishing) tvDisplay(activity) else null
        val current = presentation
        if (current != null && target != null && current.display?.displayId == target.displayId) return
        if (current != null) stop()
        if (target != null) start(activity, target)
    }

    private fun tvDisplay(context: Context): Display? {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        return runCatching { dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION) }
            .getOrNull()
            ?.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY && it.state != Display.STATE_OFF }
    }

    private fun start(activity: Activity, display: Display) {
        appContext = activity.applicationContext
        runCatching {
            // The second-screen panel would take the same display.
            com.armsx2.SecondScreen.detach()
            val screen = Screen(activity, display)
            // Hand the emulator to the TV's surface before it exists: the handheld's stops talking
            // to it now, and the TV's delivers itself the moment Android creates it.
            EmulationSurface.owner = screen.surface
            screen.show()
            screen.surface.setGameActive(true)
            presentation = screen
            active.value = true
            android.util.Log.i("ARMSX3", "TV mode: game on display ${display.displayId} (${display.name}, ${display.mode.physicalWidth}x${display.mode.physicalHeight} @ ${display.mode.refreshRate} Hz)")
        }.onFailure { e ->
            android.util.Log.w("ARMSX3", "TV mode: could not show on display ${display.displayId}: ${e.message}")
            EmulationSurface.owner = null
            presentation = null
            active.value = false
            EmulationSurface.handheld?.redeliverSurface()
        }
    }

    private fun stop() {
        val screen = presentation ?: return
        presentation = null
        active.value = false
        // Back to the handheld first, so the emulator never holds a window that is going away, then
        // take the TV window down.
        EmulationSurface.owner = null
        EmulationSurface.handheld?.redeliverSurface()
        runCatching { screen.surface.setGameActive(false) }
        handler.post {
            runCatching { screen.dismiss() }
            // The second-screen panel may have the display again, if it is turned on.
            appContext?.let { runCatching { com.armsx2.SecondScreen.attach(it) } }
        }
        android.util.Log.i("ARMSX3", "TV mode: game back on the handheld")
    }

    private class Screen(activity: Activity, display: Display) : Presentation(activity, display) {
        val surface = EmulationSurface(context, isTv = true)

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            // Never take the controllers or touches from the handheld's window.
            window?.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            )
            val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
            root.addView(
                surface,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            setContentView(root)
        }
    }
}
