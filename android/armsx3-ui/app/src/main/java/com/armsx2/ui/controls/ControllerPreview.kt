package com.armsx2.ui.controls

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.armsx2.R
import com.armsx2.i18n.str
import com.armsx2.input.ControllerMappings
import com.armsx2.input.PadPreview
import com.armsx2.ui.common.ArmsBackdrop
import com.armsx2.ui.common.ArmsTopBar
import com.armsx2.ui.common.GlassPanel
import com.armsx2.ui.common.RoundAction
import com.armsx2.ui.touch.TouchButtonId
import com.armsx2.ui.touch.drawableFor
import com.armsx2.ui.touch.hasPressedSprite
import com.armsx2.ui.touch.skinKeyFor
import com.armsx2.ui.touch.skinPainter
import com.armsx2.ui.xmb.rememberXmbFont
import com.armsx2.ui.xmb.xmbText
import java.util.Locale

/**
 * Controller Preview over whatever opened it (Settings > Controls, the Controls screen, the quick
 * menu), so leaving it is back there, with a game still paused under its menu. XMB mode has its own
 * page of it ([XmbControllerPreview]).
 */
object ControllerPreview {
    val shown = mutableStateOf(false)

    fun open() {
        shown.value = true
    }

    @Composable
    fun Host() {
        if (!shown.value) return
        val close = { shown.value = false }
        BackHandler(onBack = close)
        ControllerPreviewScreen(close)
    }
}

/** While shown, the pad is the preview's ([PadPreview]). */
@Composable
private fun PadPreviewEffect(onLeave: () -> Unit) {
    val current by rememberUpdatedState(onLeave)
    DisposableEffect(Unit) {
        val leave = { current() }
        PadPreview.open(leave)
        onDispose { PadPreview.close(leave) }
    }
}

@Composable
private fun ControllerPreviewScreen(onBack: () -> Unit) {
    PadPreviewEffect(onBack)
    ArmsBackdrop {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ArmsTopBar(
                title = str("pad.preview.title"),
                subtitle = str("pad.preview.holdB"),
                leading = { RoundAction("←", str("action.back"), onBack) },
            )
            GlassPanel(Modifier.fillMaxWidth().padding(horizontal = 8.dp), contentPadding = 14.dp) {
                PreviewBody(
                    title = MaterialTheme.typography.titleMedium,
                    label = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
                    value = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

/** Controller Preview as XMB mode has it: in one of its panels, in the XMB's own type. */
@Composable
fun XmbControllerPreview(close: () -> Unit) {
    PadPreviewEffect(close)
    val font = rememberXmbFont()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // As the XMB scales everything else: to the shorter of what the screen gives.
        val u = minOf(maxWidth.value / 860f, maxHeight.value / 400f).coerceIn(0.6f, 2f)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = (16f * u).dp),
            verticalArrangement = Arrangement.spacedBy((12f * u).dp, Alignment.CenterVertically),
        ) {
            PreviewBody(
                title = xmbText(font, 20f * u),
                label = xmbText(font, 15f * u, 0.7f),
                value = xmbText(font, 15f * u),
            )
            Text(str("pad.preview.holdB"), style = xmbText(font, 14f * u, 0.7f))
        }
    }
}

/** The controller's name, the picture of it, and its readings. */
@Composable
private fun PreviewBody(title: TextStyle, label: TextStyle, value: TextStyle) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val name = PadPreview.deviceName.value
        Text(
            name ?: str("pad.preview.noController"),
            style = title, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (name == null) Text(str("pad.preview.connectHint"), style = label)
        // Side by side where the screen is wide: at a landscape handheld's full width the picture
        // would run past the bottom of the screen, and the readings under it with it.
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 600.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    PadPicture(Modifier.weight(0.62f).aspectRatio(2f))
                    PadReadings(label, value, Modifier.weight(0.38f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PadPicture(Modifier.fillMaxWidth().aspectRatio(2f))
                    PadReadings(label, value, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/** In numbers: what is pressed (named as Controls names it), both sticks, and the trigger travel. */
@Composable
private fun PadReadings(label: TextStyle, value: TextStyle, modifier: Modifier) {
    val pressed = PadPreview.pressedTargets()
    val names = ControllerMappings.actions.filter { it.targetKeyCode in pressed }.joinToString(", ") { it.label }
    fun stick(x: Float, y: Float) = String.format(Locale.US, "X %+.2f   Y %+.2f", x, y)
    fun trigger(v: Float) = if (v < 0f) "-" else String.format(Locale.US, "%.2f", v)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        @Composable
        fun reading(name: String, now: String) {
            Row(Modifier.fillMaxWidth()) {
                Text(name, style = label, modifier = Modifier.weight(0.4f))
                Text(now, style = value, modifier = Modifier.weight(0.6f))
            }
        }
        reading(str("pad.preview.pressed"), names.ifEmpty { str("pad.gesture.none") })
        reading(str("pad.leftStick.label"), stick(PadPreview.leftX.floatValue, PadPreview.leftY.floatValue))
        reading(str("pad.rightStick.label"), stick(PadPreview.rightX.floatValue, PadPreview.rightY.floatValue))
        reading("L2 / R2", trigger(PadPreview.leftTrigger.floatValue) + " / " + trigger(PadPreview.rightTrigger.floatValue))
    }
}

/** A button at rest, a little faded, so the ones pressed stand out at full strength. */
private const val IDLE_ALPHA = 0.5f

/** How far the d-pad's arms and the face buttons stand from their cluster's middle, in widths of the picture. */
private const val CLUSTER = 0.07f

/**
 * The pad, in the on-screen controls' own art (the skin in use, else the built-in sprites): each
 * button lit as a game gets it and pressed as the on-screen controls show a press, the sticks where
 * they stand.
 */
@Composable
private fun PadPicture(modifier: Modifier) {
    val pressed = PadPreview.pressedTargets()
    fun on(keyCode: Int) = keyCode in pressed
    // A controller is not mirrored in a right-to-left language.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(modifier) {
            At(0.17f, 0.10f, 0.12f) { ButtonSprite(TouchButtonId.L2, on(KeyEvent.KEYCODE_BUTTON_L2), it) }
            At(0.17f, 0.25f, 0.12f) { ButtonSprite(TouchButtonId.L1, on(KeyEvent.KEYCODE_BUTTON_L1), it) }
            At(0.83f, 0.10f, 0.12f) { ButtonSprite(TouchButtonId.R2, on(KeyEvent.KEYCODE_BUTTON_R2), it) }
            At(0.83f, 0.25f, 0.12f) { ButtonSprite(TouchButtonId.R1, on(KeyEvent.KEYCODE_BUTTON_R1), it) }
            // The d-pad, from the on-screen d-pad's own arms (down is up turned over, as it draws it).
            val dy = CLUSTER * 2f
            DpadArm("up", on(KeyEvent.KEYCODE_DPAD_UP), R.drawable.pad_dpad_up, R.drawable.pad_dpad_up_pressed, 0.17f, 0.58f - dy)
            DpadArm("down", on(KeyEvent.KEYCODE_DPAD_DOWN), R.drawable.pad_dpad_up, R.drawable.pad_dpad_up_pressed, 0.17f, 0.58f + dy, flip = true)
            DpadArm("left", on(KeyEvent.KEYCODE_DPAD_LEFT), R.drawable.pad_dpad_left, R.drawable.pad_dpad_left_pressed, 0.17f - CLUSTER, 0.58f)
            DpadArm("right", on(KeyEvent.KEYCODE_DPAD_RIGHT), R.drawable.pad_dpad_right, R.drawable.pad_dpad_right_pressed, 0.17f + CLUSTER, 0.58f)
            At(0.83f, 0.58f - dy, 0.08f) { ButtonSprite(TouchButtonId.TRIANGLE, on(KeyEvent.KEYCODE_BUTTON_Y), it) }
            At(0.83f, 0.58f + dy, 0.08f) { ButtonSprite(TouchButtonId.CROSS, on(KeyEvent.KEYCODE_BUTTON_A), it) }
            At(0.83f - CLUSTER, 0.58f, 0.08f) { ButtonSprite(TouchButtonId.SQUARE, on(KeyEvent.KEYCODE_BUTTON_X), it) }
            At(0.83f + CLUSTER, 0.58f, 0.08f) { ButtonSprite(TouchButtonId.CIRCLE, on(KeyEvent.KEYCODE_BUTTON_B), it) }
            At(0.42f, 0.42f, 0.08f) { ButtonSprite(TouchButtonId.SELECT, on(KeyEvent.KEYCODE_BUTTON_SELECT), it) }
            At(0.58f, 0.42f, 0.08f) { ButtonSprite(TouchButtonId.START, on(KeyEvent.KEYCODE_BUTTON_START), it) }
            Stick("left", 0.36f, 0.78f, PadPreview.leftX.floatValue, PadPreview.leftY.floatValue, on(KeyEvent.KEYCODE_BUTTON_THUMBL))
            Stick("right", 0.64f, 0.78f, PadPreview.rightX.floatValue, PadPreview.rightY.floatValue, on(KeyEvent.KEYCODE_BUTTON_THUMBR))
        }
    }
}

/** [content] in a square [size] widths of the picture across, its middle at ([cx], [cy]) of the picture's width and height. */
@Composable
private fun BoxWithConstraintsScope.At(cx: Float, cy: Float, size: Float, content: @Composable (Modifier) -> Unit) {
    val s: Dp = maxWidth * size
    Box(Modifier.offset(x = maxWidth * cx - s / 2, y = maxHeight * cy - s / 2).size(s)) {
        content(Modifier.size(s))
    }
}

/** A pad image, pressed as the on-screen controls press theirs: smaller, and darker where it has no pressed art. */
@Composable
private fun PadImage(painter: Painter, lit: Boolean, darken: Boolean, shrink: Float, modifier: Modifier) {
    Image(
        painter = painter,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        alpha = if (lit) 1f else IDLE_ALPHA,
        colorFilter = if (lit && darken) ColorFilter.tint(Color(0xFFB0B0B0), BlendMode.Modulate) else null,
        modifier = modifier.scale(if (lit) shrink else 1f),
    )
}

@Composable
private fun ButtonSprite(id: TouchButtonId, pressed: Boolean, modifier: Modifier) {
    val art = hasPressedSprite(id)
    PadImage(
        painter = skinPainter(skinKeyFor(id)) ?: painterResource(drawableFor(id, pressed)),
        lit = pressed,
        darken = !art,
        shrink = if (art) 0.92f else 0.85f,
        modifier = modifier,
    )
}

@Composable
private fun BoxWithConstraintsScope.DpadArm(skinKey: String, pressed: Boolean, rest: Int, down: Int, cx: Float, cy: Float, flip: Boolean = false) {
    At(cx, cy, 0.08f) { m ->
        val skin = skinPainter(skinKey)
        PadImage(
            painter = skin ?: painterResource(if (pressed) down else rest),
            lit = pressed,
            darken = false,
            shrink = 0.92f,
            modifier = m.rotate(if (flip && skin == null) 180f else 0f),
        )
    }
}

@Composable
private fun BoxWithConstraintsScope.Stick(side: String, cx: Float, cy: Float, x: Float, y: Float, clicked: Boolean) {
    val base = 0.17f
    val thumb = base * 0.62f
    At(cx, cy, base) { m ->
        Image(
            painter = skinPainter("analog_base_$side") ?: skinPainter("analog_base") ?: painterResource(R.drawable.pad_stick_base),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            alpha = IDLE_ALPHA,
            modifier = m,
        )
    }
    // The thumb travels to the base's rim at full tilt (the picture is twice as wide as it is tall).
    val reach = (base - thumb) / 2f
    val moved = x * x + y * y > 0.01f
    At(cx + reach * x.coerceIn(-1f, 1f), cy + reach * 2f * y.coerceIn(-1f, 1f), thumb) { m ->
        PadImage(
            painter = skinPainter("analog_stick_$side") ?: skinPainter("analog_stick") ?: painterResource(R.drawable.pad_thumb),
            lit = clicked || moved,
            darken = clicked,
            shrink = if (clicked) 0.85f else 1f,
            modifier = m,
        )
    }
}
