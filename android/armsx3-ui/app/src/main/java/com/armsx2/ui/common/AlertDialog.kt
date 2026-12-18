package com.armsx2.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.armsx2.input.SonyPadKeysHere

/**
 * Material 3's AlertDialog, the same in every parameter, with a scrambled PlayStation pad
 * corrected inside it ([SonyPadKeysHere]): an AlertDialog is a window of its own, which the
 * activity's correction never sees. The app's screens import this one in place of Material 3's,
 * and a new dialog should too.
 *
 * A controller works it too. The dialog is its own window, out of reach of the activity's pad
 * router, and nothing in it had focus, so the pad could not get to its buttons (Exit ARMSX3? had
 * no way to pick Cancel or Exit). The first pad press puts focus on its dismiss button (the
 * safe one) when there is one, the focus ring shows while the pad is in use, the D-pad moves
 * between the buttons (SonyPadWindows turns the HAT into D-pad keys), Cross presses, Circle cancels.
 */
@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
    iconContentColor: Color = AlertDialogDefaults.iconContentColor,
    titleContentColor: Color = AlertDialogDefaults.titleContentColor,
    textContentColor: Color = AlertDialogDefaults.textContentColor,
    tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    properties: DialogProperties = DialogProperties(),
) {
    // Again each time a pad press takes a dialog out of touch mode, where buttons cannot hold focus
    // (see SonyPadWindows): that press lands on the first button.
    val first = rememberInitialFocusRequester(com.armsx2.input.SonyPadWindows.padEntered.intValue)
    val ring = Modifier.padFocusRing(RoundedCornerShape(20.dp))
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            SonyPadKeysHere()
            Box(if (dismissButton == null) ring.focusRequester(first) else ring) { confirmButton() }
        },
        modifier = modifier,
        dismissButton = dismissButton?.let { dismiss -> { Box(ring.focusRequester(first)) { dismiss() } } },
        icon = icon,
        title = title,
        text = text,
        shape = shape,
        containerColor = containerColor,
        iconContentColor = iconContentColor,
        titleContentColor = titleContentColor,
        textContentColor = textContentColor,
        tonalElevation = tonalElevation,
        properties = properties,
    )
}
