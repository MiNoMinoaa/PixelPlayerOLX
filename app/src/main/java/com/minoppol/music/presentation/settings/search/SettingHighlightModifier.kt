package com.minoppol.music.presentation.settings.search

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

fun Modifier.settingHighlight(
    itemKey: String,
    highlightKey: String?,
    onHighlightFinished: (() -> Unit)? = null
): Modifier = composed {
    val isTarget = remember(itemKey, highlightKey) {
        highlightKey != null && highlightKey == itemKey
    }

    val highlightAlpha = remember { Animatable(0f) }
    val primaryColor = MaterialTheme.colorScheme.primary
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    var targetSize by remember { mutableStateOf(Size.Zero) }
    val revealExpandPx = with(LocalDensity.current) { 320.dp.toPx() }

    LaunchedEffect(isTarget, targetSize) {
        if (isTarget && targetSize != Size.Zero) {
            kotlinx.coroutines.delay(150)
            runCatching {
                bringIntoViewRequester.bringIntoView(
                    rect = Rect(
                        left = 0f,
                        top = -revealExpandPx,
                        right = targetSize.width,
                        bottom = targetSize.height + 48f
                    )
                )
            }

            // Wait for autoscroll animation to settle onto the targeted item
            kotlinx.coroutines.delay(350)

            // Pulse 1: Initial bright glow burst
            highlightAlpha.animateTo(0.60f, animationSpec = tween(250, easing = FastOutSlowInEasing))
            highlightAlpha.animateTo(0.20f, animationSpec = tween(250, easing = FastOutSlowInEasing))

            // Pulse 2: Sustained glow holding focus then fading out gracefully
            highlightAlpha.animateTo(0.50f, animationSpec = tween(250, easing = FastOutSlowInEasing))
            highlightAlpha.animateTo(0f, animationSpec = tween(2000, easing = FastOutSlowInEasing))

            onHighlightFinished?.invoke()
        }
    }

    Modifier
        .onGloballyPositioned {
            if (isTarget) targetSize = Size(it.size.width.toFloat(), it.size.height.toFloat())
        }
        .bringIntoViewRequester(bringIntoViewRequester)
        .then(
        if (highlightAlpha.value > 0f) {
            val color = primaryColor.copy(alpha = highlightAlpha.value)
            Modifier.drawWithContent {
                drawContent()
                drawRoundRect(
                    color = color,
                    topLeft = Offset.Zero,
                    size = size,
                    cornerRadius = CornerRadius(16.dp.toPx(), 16.dp.toPx())
                )
            }
        } else {
            Modifier
        }
    )
}
