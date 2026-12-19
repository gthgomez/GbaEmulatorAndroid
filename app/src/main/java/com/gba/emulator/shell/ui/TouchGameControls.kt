package com.gba.emulator.shell.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gba.emulator.shell.KeypadButtons

// Keep the keycap translucent. Only the small area under its legend needs a
// minimum combined opacity over bright game frames to keep white text legible.
internal fun legendBacking(keyOpacity: Float): Color {
    val minimum = 0.70f
    if (keyOpacity >= minimum) return Color.Transparent
    return FlowframeColors.DarkSurface.copy(alpha = (minimum - keyOpacity) / (1f - keyOpacity))
}

@Composable
internal fun TouchGameControls(
    profile: TouchProfile,
    onMaskChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    preview: Boolean = false,
) {
    val view = LocalView.current
    val publish by rememberUpdatedState(onMaskChanged)
    var pressed by remember { mutableIntStateOf(0) }

    fun change(mask: Int) {
        if (shouldVibrate(profile.feedback, pressed, mask)) {
            val effect = if (profile.feedback == Feedback.Firm) HapticFeedbackConstants.LONG_PRESS
                else HapticFeedbackConstants.VIRTUAL_KEY
            view.performHapticFeedback(effect)
        }
        pressed = mask
        publish(mask)
    }

    BoxWithConstraints(modifier) {
        val layout = remember(maxWidth, maxHeight, profile) {
            ControlLayout(maxWidth.value, maxHeight.value, profile)
        }
        Box(Modifier.fillMaxSize().pointerInput(enabled, layout, preview) {
            if (!enabled) return@pointerInput
            // Preview gestures must not trap vertical scrolling in the settings dialog.
            val pass = if (preview) PointerEventPass.Final else PointerEventPass.Main
            try {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(pass)
                        var mask = 0
                        for (pointer in event.changes) {
                            if (!pointer.pressed || (preview && pointer.isConsumed)) continue
                            mask = mask or layout.maskAt(pointer.position.x / density, pointer.position.y / density)
                            if (!preview) pointer.consume()
                        }
                        if (mask != pressed) change(mask)
                    }
                }
            } finally {
                // Includes cancellation on focus loss, pause, rotation and layout changes.
                change(0)
            }
        }, contentAlignment = AbsoluteAlignment.TopLeft) {
            for (target in layout.targets) {
                val down = pressed and target.bit != 0
                val action = target.bit == KeypadButtons.A || target.bit == KeypadButtons.B
                val shape = if (action) CircleShape else RoundedCornerShape(12.dp)
                val accent = if (target.bit == KeypadButtons.B) Color(0xFFFF9488) else FlowframeColors.SkyNeon
                val fill = if (down) accent else FlowframeColors.DarkSurface
                val stroke = if (down || action) accent else Color(0xFF889AB2)
                val labelSize = minOf(
                    if (target.label.length > 1) 14f else 22f,
                    target.height * 0.48f, target.width / (target.label.length * 0.72f),
                )
                Box(
                    Modifier.absoluteOffset(target.x.dp, target.y.dp)
                        .size(target.width.dp, target.height.dp)
                        .padding(2.dp)
                        .background(fill.copy(alpha = if (down) 1f else profile.opacity), shape)
                        .border(1.dp, stroke.copy(alpha = profile.opacity), shape)
                        .clearAndSetSemantics {
                            role = Role.Button
                            contentDescription = target.description
                            if (!enabled) disabled() else onClick {
                                val held = pressed
                                change(held or target.bit)
                                change(held)
                                true
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    // Fixed legends are sized to the keycap. Menu text follows system font scaling.
                    Text(
                        target.label,
                        modifier = Modifier.background(
                            if (down) Color.Transparent else legendBacking(profile.opacity),
                            RoundedCornerShape(2.dp),
                        ),
                        fontWeight = FontWeight.Bold,
                        fontSize = with(LocalDensity.current) { labelSize.dp.toSp() },
                        lineHeight = with(LocalDensity.current) { (labelSize * 1.2f).dp.toSp() },
                        maxLines = 1,
                        color = if (down) FlowframeColors.Ink else Color.White,
                    )
                }
            }
        }
    }
}
