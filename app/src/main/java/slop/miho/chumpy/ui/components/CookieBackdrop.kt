package slop.miho.chumpy.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.MutableCubic
import kotlin.random.Random

/**
 * One morph for every cookie in the app — immutable, drawn read-only, shared by all:
 * building it is the expensive part of the backdrop, and one cookie is every cookie.
 */
private val CookieMorph = Morph(MaterialShapes.Circle, MaterialShapes.Cookie9Sided)

/**
 * The selection mark's backdrop: a circle at rest that morphs into the MD3 9-sided cookie
 * when selected. The cookie keeps spinning slowly while [animated]; the icon on top of it
 * stays upright.
 *
 * Only the selected row ever needs the morph, its animation state and the optional spin.
 * Resting rows — the vast majority in a long server list — draw a single circle with no
 * animator, no path and no infinite transition attached.
 * Drawn by hand because the library's morph-to-path helpers only speak the framework Path,
 * not the Compose one.
 */
@Composable
fun CookieBackdrop(selected: Boolean, color: Color, animated: Boolean) {
    if (!selected) {
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind { drawCircle(color) },
        )
        return
    }
    val morph = CookieMorph
    val motion = MaterialTheme.motionScheme
    // 0 = circle, 1 = cookie. Spatial spring overshoots a little, and the morph happily
    // interpolates slightly past its range, which reads as a soft shape bounce.
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(1f, motion.defaultSpatialSpec())
    }
    // A resting cookie — its row picked, the tunnel down — parks at its own angle: the
    // same shape across every row would read as a grid, not a handful of picks.
    val restingAngle = remember { Random.nextFloat() * 360f }
    val spinAngle: State<Float>? = if (animated) {
        val spin = rememberInfiniteTransition(label = "cookie spin")
        spin.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                tween(durationMillis = COOKIE_SPIN_MILLIS, easing = LinearEasing),
            ),
            label = "cookie spin angle",
        )
    } else {
        null
    }
    // Reused per frame: the path is rebuilt from the morph's cubics on every redraw.
    val path = remember { Path() }
    val cubic = remember { MutableCubic() }
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind {
                val p = progress.value
                if (p < 0.001f) {
                    drawCircle(color)
                    return@drawBehind
                }
                path.rewind()
                var first = true
                morph.forEachCubic(p, cubic) { c ->
                    if (first) {
                        path.moveTo(c.anchor0X, c.anchor0Y)
                        first = false
                    }
                    path.cubicTo(
                        c.control0X, c.control0Y,
                        c.control1X, c.control1Y,
                        c.anchor1X, c.anchor1Y,
                    )
                }
                path.close()
                val angle = (spinAngle?.value ?: restingAngle) * p
                rotate(degrees = angle, pivot = center) {
                    // Polygon coordinates are normalized to 0..1: scale up to this box.
                    withTransform({ scale(size.width, size.height, pivot = Offset.Zero) }) {
                        drawPath(path, color)
                    }
                }
            },
    )
}

private const val COOKIE_SPIN_MILLIS = 12_000
