package dev.akbxr.herdsman

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt

// Drawing on a picture or a video's frame, and handing it to the message box:
// "this foot slides", with a ring around the foot.

/** Colours that show on any picture, over a dark edge. */
private val MARK_COLORS = listOf("Red" to Color(0xFFFF3B30), "Yellow" to Color(0xFFFFD60A), "Cyan" to Color(0xFF40D9FF))

/**
 * Where a picture of [pw]×[ph] pixels stands in a view of [vw]×[vh]: whole at
 * [zoom] 1, with the point [cx], [cy] of the picture in the view's middle.
 * Kept in the picture's pixels, so it holds when the phone is turned.
 */
data class Look(
    val pw: Float, val ph: Float, val vw: Float = 0f, val vh: Float = 0f,
    val zoom: Float = 1f, val cx: Float = pw / 2, val cy: Float = ph / 2,
) {
    /** A pixel of the picture, on the screen. */
    val scale get() = if (vw <= 0f || vh <= 0f) 1f else minOf(vw / pw, vh / ph) * zoom

    fun toPicture(at: Offset) = Offset(cx + (at.x - vw / 2) / scale, cy + (at.y - vh / 2) / scale)
    fun toScreen(p: Offset) = Offset((p.x - cx) * scale + vw / 2, (p.y - cy) * scale + vh / 2)

    fun sized(w: Float, h: Float) = copy(vw = w, vh = h).within()

    /** Two fingers: what was under them stays there. */
    fun moved(around: Offset, by: Float, pan: Offset): Look {
        val under = toPicture(around)
        val next = copy(zoom = (zoom * by).coerceIn(1f, 10f))
        val to = around + pan
        return next.copy(cx = under.x - (to.x - vw / 2) / next.scale, cy = under.y - (to.y - vh / 2) / next.scale).within()
    }

    /** The picture fills the view where it can, and stands in the middle where it can't. */
    private fun within(): Look {
        val hw = vw / scale / 2
        val hh = vh / scale / 2
        return copy(
            cx = if (hw * 2 >= pw) pw / 2 else cx.coerceIn(hw, pw - hw),
            cy = if (hh * 2 >= ph) ph / 2 else cy.coerceIn(hh, ph - hh),
        )
    }
}

/** One line drawn, in the picture's pixels. */
class Stroke(val color: Int, val width: Float) {
    private val points = ArrayList<Offset>()
    val path = Path()
    /** Where the path is so far, and where the finger is: a straight bit between them until the next point. */
    var bent = Offset.Zero
        private set
    val last: Offset? get() = points.lastOrNull()

    /** On to [p]; false: too near the last point to matter. */
    fun to(p: Offset, atLeast: Float = 0f): Boolean {
        val last = points.lastOrNull()
        when {
            last == null -> { path.moveTo(p.x, p.y); path.lineTo(p.x + 0.01f, p.y); bent = p }  // a tap is a dot
            hypot(p.x - last.x, p.y - last.y) < atLeast -> return false
            // Bent through the middles between the points: round where the finger was, not in corners.
            else -> { bent = (last + p) / 2f; path.quadTo(last.x, last.y, bent.x, bent.y) }
        }
        points += p
        return true
    }

    fun end() { last?.let { path.lineTo(it.x, it.y); bent = it } }
    fun length(): Float = points.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) }.sum()
}

/** The marks on a picture, drawn the same on the screen and into the picture itself. */
internal fun Canvas.draw(strokes: List<Stroke>) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    strokes.forEach { s ->
        listOf(0xB3000000.toInt() to s.width * 1.5f, s.color to s.width).forEach { (color, width) ->
            paint.color = color
            paint.strokeWidth = width
            drawPath(s.path, paint)
            s.last?.let { if (it != s.bent) drawLine(s.bent.x, s.bent.y, it.x, it.y, paint) }
        }
    }
}

/** A picture being marked: what was drawn on it, and how it is looked at. */
@Stable
class Markup(val media: ChatMedia, val picture: Bitmap, val line: String, val about: String = "", val name: String = markedName(media.name, null)) {
    var strokes by mutableStateOf(emptyList<Stroke>())
        private set
    private val before = ArrayList<List<Stroke>>()       // for undo: a clear can be taken back too
    var canUndo by mutableStateOf(false)
        private set
    var live: Stroke? = null
        private set
    var drawn by mutableIntStateOf(0)                    // counts the live stroke's points: drawn again with each
        private set
    var look by mutableStateOf(Look(picture.width.toFloat(), picture.height.toFloat()))
    var color by mutableStateOf(MARK_COLORS[0].second)
    var asking by mutableStateOf(false)                  // whether to throw the marks away

    /** A finger down: a line [thick] screen pixels wide, never so thin that it is lost on the whole picture. */
    fun begin(at: Offset, thick: Float) {
        live = Stroke(color.toArgb(), maxOf(thick / look.scale, maxOf(picture.width, picture.height) / 400f)).also { it.to(look.toPicture(at)) }
        drawn++
    }

    fun move(at: Offset) { if (live?.to(look.toPicture(at), atLeast = 1.5f / look.scale) == true) drawn++ }

    fun end() {
        val s = live ?: return
        s.end()
        live = null
        change(strokes + s)
    }

    /** A second finger: the first didn't mean to draw, unless it already did ([short] screen pixels). */
    fun cut(short: Float) { if ((live?.length() ?: 0f) * look.scale < short) { live = null; drawn++ } else end() }

    fun undo() {
        strokes = before.removeLastOrNull() ?: return
        canUndo = before.isNotEmpty()
    }

    fun clear() { if (strokes.isNotEmpty()) change(emptyList()) }

    private fun change(to: List<Stroke>) {
        before += strokes
        strokes = to
        canUndo = true
    }
}

/** A marked picture on its way to the message box: its file on the phone, and the words that go before your comment. */
data class Marked(val uri: Uri, val line: String)

/** "out/final.mp4 at 0:03.250 (frame 195 of 720): ", "sheet.png: ". Frames are counted from 0, as ffmpeg does. */
fun markedLine(m: ChatMedia, us: Long? = null, frame: Int? = null, frames: Int = m.frames): String {
    val what = m.path.ifEmpty { m.name }.ifEmpty { if (m.video) "Video" else "Picture" }
    val at = if (us == null) "" else " at " + clockMs(us) + if (frame == null) "" else " (frame $frame of $frames)"
    return "$what$at: "
}

/** The message with the line for a marked picture: on a line of its own, after what is there. */
fun withMarked(message: String, line: String): String = if (message.isBlank()) line else message.trimEnd() + "\n" + line

/** "final-frame195-081502.jpg": says what it is, and no two are the same. */
internal fun markedName(name: String, frame: Int?, now: Date = Date()): String {
    val stem = name.substringBeforeLast('.').ifEmpty { "picture" }.take(60)
    return stem + (if (frame == null) "-marked" else "-frame$frame") + SimpleDateFormat("-HHmmss", Locale.ROOT).format(now) + ".jpg"
}

/** The size a marked picture is sent at: its own, at most [FULL_PX] on the longer side. */
internal fun markedSize(w: Int, h: Int): Pair<Int, Int> {
    val k = minOf(1f, FULL_PX.toFloat() / maxOf(w, h))
    return (w * k).roundToInt().coerceAtLeast(1) to (h * k).roundToInt().coerceAtLeast(1)
}

/** The marks painted into the picture. */
internal fun paintMarks(picture: Bitmap, strokes: List<Stroke>): Bitmap {
    val (w, h) = markedSize(picture.width, picture.height)
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    Canvas(out).apply {
        drawColor(android.graphics.Color.BLACK)      // under what a picture leaves open, as in the viewer
        scale(w.toFloat() / picture.width, h.toFloat() / picture.height)
        drawBitmap(picture, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        draw(strokes)
    }
    return out
}

/** Writes the marked picture where the upload reads it. Null: the phone couldn't. */
private suspend fun save(context: Context, m: Markup): Marked? = withContext(Dispatchers.IO) {
    runCatching {
        val dir = File(context.cacheDir, "marked").apply { mkdirs() }
        // Those of an hour ago are on the Mac, or were given up.
        dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3_600_000) it.delete() }
        val file = File(dir, m.name)
        val out = paintMarks(m.picture, m.strokes)
        val ok = file.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        out.recycle()
        if (ok) Marked(Uri.fromFile(file), m.line) else null
    }.getOrNull()
}

/** The attachment a marked picture is: the phone's file pickers don't know it. */
internal fun markedAttachment(uri: Uri): Attachment {
    val file = File(uri.path!!)
    return Attachment(System.nanoTime(), uri, file.name, file.length(), "image/jpeg")
}

internal fun markedThumb(uri: Uri): Bitmap? = BitmapFactory.decodeFile(uri.path, BitmapFactory.Options().apply { inSampleSize = 8 })

/**
 * The cursor in the message box and the keyboard up, each time [times] counts
 * on: once the viewer's window is gone, as the keyboard comes up only in the
 * window in front.
 */
@Composable
internal fun rememberWriting(times: Int): FocusRequester {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val window = LocalWindowInfo.current
    LaunchedEffect(times) {
        if (times == 0) return@LaunchedEffect
        withTimeoutOrNull(2000) { snapshotFlow { window.isWindowFocused }.first { it } }
        runCatching { focus.requestFocus() }
        delay(80)
        keyboard?.show()
    }
    return focus
}

/** Leaves the marking; with marks on the picture it asks first. */
fun Markup.leave(onLeave: () -> Unit) {
    if (strokes.isEmpty()) onLeave() else asking = !asking
}

/**
 * Draw on a picture with one finger, zoom and move it with two. Done paints
 * the marks into it and hands it on; nothing is sent from here.
 */
@Composable
fun MarkPage(m: Markup, onLeave: () -> Unit, onDone: (Marked) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(false) }
    fun done() {
        if (saving) return
        saving = true
        scope.launch {
            val saved = save(context, m)
            saving = false
            if (saved != null) onDone(saved) else problem = true
        }
    }
    val name = m.media.name.ifEmpty { if (m.media.video) "Video" else "Picture" }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {}.systemBarsPadding(),  // nothing under it is touched
    ) {
        if (maxWidth > maxHeight) Row(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxHeight().padding(horizontal = 6.dp, vertical = 8.dp), verticalArrangement = Arrangement.SpaceBetween) {
                MarkKey(Glyph.Close, "Leave without the marks") { m.leave(onLeave) }
                Column { UndoAndClear(m) }
            }
            Sheet(m, Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.fillMaxHeight().padding(horizontal = 6.dp, vertical = 8.dp), verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.CenterHorizontally) {
                Column { Colors(m) }
                DoneKey(!saving, ::done)
            }
        } else Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(name, style = Type.title.copy(fontSize = 15.sp), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(m.about.ifEmpty { "Draw with one finger, zoom with two" }, style = Type.small, color = Color.White.copy(alpha = 0.65f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                MarkKey(Glyph.Close, "Leave without the marks") { m.leave(onLeave) }
            }
            Sheet(m, Modifier.weight(1f).fillMaxWidth())
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 10.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Colors(m)
                Spacer(Modifier.weight(1f))
                UndoAndClear(m)
                Spacer(Modifier.width(8.dp))
                DoneKey(!saving, ::done)
            }
        }
        if (problem) Text(
            "The phone couldn't save it. Is it full?", style = Type.small, color = Color.White,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 80.dp).clip(CircleShape).background(Ink.rule).padding(horizontal = 16.dp, vertical = 8.dp),
        )
        if (m.asking) Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).clickable(remember { MutableInteractionSource() }, indication = null) { m.asking = false }.padding(24.dp),
            contentAlignment = Alignment.Center,
        ) { LeaveConfirm(onKeep = { m.asking = false }, onLeave = onLeave) }
    }
}

@Composable
private fun LeaveConfirm(onKeep: () -> Unit, onLeave: () -> Unit) {
    Column(
        Modifier.widthIn(max = 380.dp).fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Ink.pen)
            .pointerInput(Unit) {}
            .padding(start = 24.dp, end = 16.dp, top = 24.dp, bottom = 12.dp),
    ) {
        Text("Throw away your marks?", style = Type.title, color = Ink.text)
        Spacer(Modifier.height(12.dp))
        Text("They aren't in your message yet. Done puts them there.", style = Type.body, color = Ink.dust, modifier = Modifier.padding(end = 8.dp))
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            QuietButton("Keep drawing", color = Ink.text, onClick = onKeep)
            Spacer(Modifier.width(4.dp))
            QuietButton("Throw away", color = Ink.red, onClick = onLeave)
        }
    }
}

/** The picture and what is drawn on it. */
@OptIn(ExperimentalComposeUiApi::class)  // the points between two frames
@Composable
private fun Sheet(m: Markup, modifier: Modifier) {
    Box(
        modifier
            .clipToBounds()
            .systemGestureExclusion()     // a line begun at the edge isn't the back gesture
            .onSizeChanged { m.look = m.look.sized(it.width.toFloat(), it.height.toFloat()) }
            .semantics { contentDescription = "The picture to draw on" }
            .pointerInput(m) {
                awaitEachGesture {
                    val first = awaitFirstDown()
                    first.consume()
                    m.begin(first.position, 4.5.dp.toPx())
                    var two = false
                    do {
                        val e = awaitPointerEvent()
                        if (e.changes.count { it.pressed } > 1) {
                            if (!two) { two = true; m.cut(short = 24.dp.toPx()) }
                            val at = e.calculateCentroid(useCurrent = false)
                            if (at != Offset.Unspecified) m.look = m.look.moved(at, e.calculateZoom(), e.calculatePan())
                        } else if (!two) e.changes.firstOrNull { it.id == first.id }?.let { c ->
                            c.historical.forEach { m.move(it.position) }
                            m.move(c.position)
                        }
                        e.changes.forEach { it.consume() }
                    } while (e.changes.any { it.pressed })
                    if (!two) m.end()
                }
            },
    ) {
        // On layers of their own: a line that grows doesn't draw the picture again.
        Image(
            remember(m) { m.picture.asImageBitmap() }, contentDescription = null, contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                val look = m.look
                scaleX = look.zoom; scaleY = look.zoom
                translationX = (look.pw / 2 - look.cx) * look.scale
                translationY = (look.ph / 2 - look.cy) * look.scale
            },
        )
        Canvas(Modifier.fillMaxSize().graphicsLayer {}) {
            val look = m.look
            val live = if (m.drawn > 0) m.live else null
            drawIntoCanvas {
                it.nativeCanvas.apply {
                    save()
                    translate(size.width / 2 - look.cx * look.scale, size.height / 2 - look.cy * look.scale)
                    scale(look.scale, look.scale)
                    clipRect(0f, 0f, look.pw, look.ph)
                    draw(if (live != null) m.strokes + live else m.strokes)
                    restore()
                }
            }
        }
    }
}

@Composable
private fun Colors(m: Markup) = MARK_COLORS.forEach { (name, color) ->
    val on = m.color == color
    Box(
        Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.RadioButton) { m.color = color }.semantics { contentDescription = name; selected = on },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(if (on) 32.dp else 0.dp).border(2.dp, Color.White, CircleShape))
        Box(Modifier.size(22.dp).clip(CircleShape).background(color))
    }
}

@Composable
private fun UndoAndClear(m: Markup) {
    MarkKey(Glyph.Undo, "Undo", enabled = m.canUndo) { m.undo() }
    MarkKey(Glyph.Clear, "Clear all marks", enabled = m.strokes.isNotEmpty()) { m.clear() }
}

@Composable
private fun MarkKey(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = label, tint = Color.White.copy(alpha = if (enabled) 1f else 0.35f), modifier = Modifier.size(22.dp)) }
}

@Composable
private fun DoneKey(on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.height(44.dp).clip(CircleShape).background(if (on) Color.White else Color.White.copy(alpha = 0.16f))
            .clickable(enabled = on, role = Role.Button, onClickLabel = "Put it in your message", onClick = onClick).padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) { Text("Done", style = Type.label, color = if (on) Ink.night else Color.White.copy(alpha = 0.5f)) }
}
