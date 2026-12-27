package dev.akbxr.herdsman

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.keyframes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache

fun State.tagColor(): Color = when (this) {
    State.NeedsYou -> Ink.yellow
    State.Working -> Ink.blue
    State.Done -> Ink.mint
    State.Idle -> Ink.dust
}

// Proportions of one tag, as fractions of its width.
private const val HEIGHT = 1.14f    // height / width
private const val NECK_W = 0.40f
private const val BODY_TOP = 0.40f  // where the neck meets the body
private const val FLARE = 0.12f     // the curve from neck into body
private const val HOLE_R = 0.075f

/**
 * The tag's outline: a rounded body, and a tall neck that flares into it
 * with a round top, the hole punched through the neck.
 */
private fun tagPath(w: Float, h: Float): Path {
    val neckW = w * NECK_W
    val left = (w - neckW) / 2
    val right = left + neckW
    val top = w * BODY_TOP
    val f = w * FLARE
    val r = w * 0.2f
    val outline = Path().apply {
        addRoundRect(RoundRect(Rect(0f, top, w, h), CornerRadius(r)))
        addRoundRect(RoundRect(Rect(left, 0f, right, top + r), CornerRadius(neckW / 2)))
    }
    // Concave fillets where the neck meets the body's top edge.
    val fillets = Path().apply {
        moveTo(left - f, top + 0.5f); quadraticTo(left, top, left, top - f); lineTo(left, top + r); lineTo(left - f, top + r); close()
        moveTo(right + f, top + 0.5f); quadraticTo(right, top, right, top - f); lineTo(right, top + r); lineTo(right + f, top + r); close()
    }
    val hole = Path().apply { addOval(Rect(Offset(w / 2, neckW / 2), w * HOLE_R)) }
    val solid = Path.combine(PathOperation.Union, outline, fillets)
    return Path.combine(PathOperation.Difference, solid, hole)
}

/**
 * An ear tag stamped with a terminal's number. Its color is the agent's
 * state; when it turns yellow (needs you) it swings once on its hole.
 */
@Composable
fun EarTag(agent: Agent, width: Dp = 58.dp, modifier: Modifier = Modifier) {
    Tag(agent, width, agent.state.tagColor(), modifier) {
        Text(
            agent.tagNumber,
            style = if (agent.tagNumber.length > 4) Type.tagSmall else Type.tag,
            color = Ink.night, textAlign = TextAlign.Center, maxLines = 1,
        )
    }
}

/**
 * A terminal in the herd and in its heading: a small tag with its program's
 * initial. Grey, and a dot for what it does (blue works, green is done);
 * yellow all over when it needs you, so that one is found at a glance.
 */
@Composable
fun AgentMark(agent: Agent, modifier: Modifier = Modifier, width: Dp = 30.dp) {
    val needs = agent.state == State.NeedsYou
    Box(modifier.size(width + 5.dp, width * HEIGHT + 2.dp)) {
        Tag(agent, width, if (needs) Ink.yellow else Mark) {
            Text(
                if (agent.isShell) ">_" else agent.app.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                style = Type.tagSmall.copy(fontSize = 11.sp, letterSpacing = if (agent.isShell) (-1).sp else 0.sp),
                color = if (needs) Ink.night else if (agent.state == State.Idle) Ink.dust else Ink.text,
                textAlign = TextAlign.Center, maxLines = 1,
            )
        }
        val dot = when (agent.state) { State.Working -> Ink.blue; State.Done -> Ink.mint; else -> null }
        if (dot != null) Box(
            Modifier.align(Alignment.BottomEnd).size(13.dp).clip(CircleShape).background(Ink.night),
            contentAlignment = Alignment.Center,
        ) { if (agent.state == State.Working) PulseDot(dot, size = 8.dp) else Box(Modifier.size(8.dp).clip(CircleShape).background(dot)) }
    }
}

private val Mark = Color(0xFF2E313B)  // a tag at rest

@Composable
private fun Tag(agent: Agent, width: Dp, color: Color, modifier: Modifier = Modifier, stamp: @Composable () -> Unit) {
    val angle = remember(agent.terminal) { Animatable(0f) }
    val context = LocalContext.current
    val swings = remember { animationsOn(context) }
    LaunchedEffect(agent.state) {
        // Swing only on a change to "needs you" seen while the app is open,
        // not for a tag that already needed you when it first showed.
        val before = seen[agent.terminal]
        seen[agent.terminal] = agent.state
        if (agent.state == State.NeedsYou && swings && before != null && before != State.NeedsYou) {
            angle.animateTo(0f, keyframes {
                durationMillis = 1100
                16f at 140
                -11f at 360
                7f at 560
                -3.5f at 760
                1.2f at 930
            })
        }
    }

    Box(
        modifier
            .size(width, width * HEIGHT)
            .graphicsLayer {
                rotationZ = angle.value
                // The tag hangs from its hole.
                transformOrigin = TransformOrigin(0.5f, (NECK_W / 2) / HEIGHT)
            },
    ) {
        Box(Modifier.fillMaxSize().drawWithCache {
            val w = size.width
            val h = size.height
            val tag = tagPath(w, h)  // cut once per size, not on every draw
            onDrawBehind {
                drawPath(tag, color)
                // Molded rim: a faint inset line around the body, like pressed plastic.
                if (width >= 40.dp) {
                    val inset = w * 0.075f
                    drawRoundRect(
                        color = Color.Black.copy(alpha = 0.14f),
                        topLeft = Offset(inset, w * BODY_TOP + inset),
                        size = Size(w - inset * 2, h - w * BODY_TOP - inset * 2),
                        cornerRadius = CornerRadius(w * 0.13f),
                        style = Stroke(width = w * 0.025f),
                    )
                }
            }
        })
        // The stamp, centered in the body, below the neck.
        Box(
            Modifier.align(Alignment.BottomCenter).size(width, width * (HEIGHT - BODY_TOP)),
            contentAlignment = Alignment.Center,
        ) { stamp() }
    }
}

// Which state each tag was last shown in, so a tag that already needed you
// when the app opened doesn't swing, but one that changes while you watch does.
private val seen = mutableMapOf<String, State>()
