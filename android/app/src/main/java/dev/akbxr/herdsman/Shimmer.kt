package dev.akbxr.herdsman

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import kotlin.math.PI
import kotlin.math.sin

/**
 * The shimmer: a band of light sweeping left to right, for what is still
 * happening (an agent thinking, a command running) and for what is still on
 * its way (a skeleton while the chat or the changes load).
 *
 * It moves on the one beat all such things share (Beat.kt): it passes, then
 * rests. LocalShimmer false: nothing moves (the app isn't on screen, Android
 * saves battery or has animations off, and in snapshots: a frame of a moving
 * band is noise).
 */
val LocalShimmer = compositionLocalOf { true }

private const val BAND = 200f   // px: from the light's middle to where it ends, at least

/** Half the light's width over something [w] px wide: wide enough to be soft in the few pictures a beat has. */
private fun half(w: Float) = maxOf(BAND, w * 0.45f)

/** Where the light's middle is on something [w] px wide when the beat is at [p]: from off its left to off its right. */
private fun middle(p: Float, w: Float) = half(w).let { it * (2 * p - 1) + w * p }

private fun band(x: Float, half: Float, base: Color, light: Color) = Brush.horizontalGradient(listOf(base, light, base), startX = x - half, endX = x + half)

/** A background whose light band moves: base color with a brighter band over it. */
@Composable
fun Modifier.shimmerBackground(base: Color, light: Color): Modifier {
    val beat = rememberBeat() ?: return this.background(base)
    return this.drawBehind { drawRect(band(middle(beat.floatValue, size.width), half(size.width), base, light)) }
}

/** Text with the band moving through it ("Thinking…", "Running go test…"). */
@Composable
fun ShimmerText(
    text: String,
    style: TextStyle,
    base: Color,
    modifier: Modifier = Modifier,
    light: Color = Color.White,
    maxLines: Int = 1,
) {
    val beat = rememberBeat()
    // The band is painted over the glyphs only: SrcAtop, on an offscreen layer.
    Box(if (beat == null) modifier else modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }, propagateMinConstraints = true) {
        Text(text, style = style, color = base, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        // A layer that only slides: what it holds and the text are drawn once.
        // (A band drawn anew each time has all of the screen recorded again.)
        if (beat != null) Box(
            Modifier
                .matchParentSize()
                .graphicsLayer {
                    translationX = middle(beat.floatValue, size.width)
                    alpha = if (beat.floatValue == 0f) 0f else 1f  // at rest: not there
                }
                .drawBehind {
                    val h = half(size.width)
                    drawRect(band(0f, h, light.copy(alpha = 0f), light), topLeft = Offset(-h, 0f), size = Size(2 * h, size.height), blendMode = BlendMode.SrcAtop)
                },
        )
    }
}

/**
 * A dot that breathes: a soft ring swells out of it and fades while the dot
 * itself dims a little and comes back; then it rests until the next beat
 * (Beat.kt). The ring is drawn outside the dot's bounds: it takes no room.
 */
@Composable
fun PulseDot(color: Color, modifier: Modifier = Modifier, size: Dp = 8.dp) {
    val beat = rememberBeat()
    Box(modifier.size(size)) {
        val dot = Modifier.size(size).clip(CircleShape).background(color)
        if (beat == null) {
            Box(dot)
            return@Box
        }
        // Read only in the layers' blocks: two layers change, nothing is drawn anew.
        Box(
            Modifier.graphicsLayer {
                val ring = FastOutSlowInEasing.transform(beat.floatValue)
                scaleX = 1f + 1.3f * ring
                scaleY = 1f + 1.3f * ring
                alpha = 0.45f * (1f - ring)  // at rest it lies under the dot
            }.then(dot),
        )
        Box(
            Modifier.graphicsLayer {
                val breath = sin(PI.toFloat() * beat.floatValue) // 0 → 1 → 0 over a beat
                scaleX = 1f - 0.12f * breath
                scaleY = 1f - 0.12f * breath
                alpha = 1f - 0.3f * breath
            }.then(dot),
        )
    }
}

/** A grey bar standing in for a line still loading. */
@Composable
fun SkeletonBar(modifier: Modifier = Modifier, height: Int = 14) {
    Box(
        modifier
            .height(height.dp)
            .clip(RoundedCornerShape(6.dp))
            .shimmerBackground(Ink.pen, Ink.rule),
    )
}

/** A few skeleton messages, while a conversation or a diff loads. */
@Composable
fun SkeletonList(modifier: Modifier = Modifier) {
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.CenterEnd) {
            SkeletonBar(Modifier.fillMaxWidth(0.55f), height = 38)   // your message, on the right
        }
        SkeletonBar(Modifier.fillMaxWidth(0.92f))
        SkeletonBar(Modifier.fillMaxWidth(0.8f))
        SkeletonBar(Modifier.fillMaxWidth(0.86f), height = 34)
        SkeletonBar(Modifier.fillMaxWidth(0.7f))
        SkeletonBar(Modifier.fillMaxWidth(0.9f))
    }
}

/** For snapshots: the same screens, the band left out. */
@Composable
fun NoShimmer(content: @Composable () -> Unit) = CompositionLocalProvider(LocalShimmer provides false, content = content)
