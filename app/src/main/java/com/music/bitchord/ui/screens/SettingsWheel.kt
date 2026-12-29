package com.music.bitchord.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Cylinder "wheel" scroll effect for Settings rows, after the owner's
 * sample: the top ~68% of the screen stays flat, and a row whose centre
 * passes that line rolls away around a cylinder of [WHEEL_RADIUS_DP]
 * radius at the bottom — rotateX grows negative, the row is pulled up
 * along the arc (translateY), pushed back (translateZ via camera
 * distance) and faded with cos(angle), so it reads as wrapping under.
 *
 * Position is tracked in onGloballyPositioned and read inside the
 * graphicsLayer block, so scrolling only invalidates the layer (draw
 * phase), never recomposes the row. Pointer input follows the layer
 * transform, so a rolled row stays tappable where it is drawn.
 */
private const val WHEEL_FLAT_FRACTION = 0.68f
private const val WHEEL_RADIUS_DP = 95f

@Composable
internal fun Modifier.settingsWheel(): Modifier {
    val density = LocalDensity.current
    val screenHeightPx = with(density) {
        LocalConfiguration.current.screenHeightDp.toFloat() * density.density
    }
    val flatY = screenHeightPx * WHEEL_FLAT_FRACTION
    val radiusPx = WHEEL_RADIUS_DP * density.density
    var centreY by remember { mutableFloatStateOf(0f) }
    return this
        .onGloballyPositioned { coordinates ->
            centreY = coordinates.positionInWindow().y + coordinates.size.height / 2f
        }
        .graphicsLayer {
            val extra = centreY - flatY
            if (extra <= 0f) {
                rotationX = 0f
                translationY = 0f
                alpha = 1f
            } else {
                val angle = min(extra / radiusPx, (PI / 2).toFloat())
                rotationX = -Math.toDegrees(angle.toDouble()).toFloat()
                translationY = radiusPx * sin(angle) - extra
                alpha = cos(angle).coerceIn(0f, 1f)
                cameraDistance = 10f * density.density
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0.5f)
            }
        }
}
