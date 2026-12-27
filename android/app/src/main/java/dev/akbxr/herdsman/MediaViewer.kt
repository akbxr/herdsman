package dev.akbxr.herdsman

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The conversation's pictures and videos over everything, opened at one:
 * swipe to the others. A picture: pinch or double-tap to zoom, drag when
 * zoomed. A video plays from the Mac while it loads, slowly if asked, and
 * goes frame by frame when paused (Frames.kt). Either can be drawn on for the
 * message box (Markup.kt): [onMarked].
 */
@Composable
fun MediaViewer(all: List<ChatMedia>, start: ChatMedia, onMarked: ((Marked) -> Unit)? = null, onDismiss: () -> Unit) {
    // As it was when opened: messages coming in don't move the pages.
    val media = remember(start) { if (all.any { it.id == start.id }) all else listOf(start) }
    var marking by remember(start) { mutableStateOf<Markup?>(null) }
    Dialog(
        onDismissRequest = { marking?.leave { marking = null } ?: onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        MediaPages(media, media.indexOfFirst { it.id == start.id }.coerceAtLeast(0), onMark = if (onMarked == null) null else { m -> marking = m }, onDismiss = onDismiss)
        marking?.let { MarkPage(it, onLeave = { marking = null }) { done -> onMarked?.invoke(done); onDismiss() } }
    }
}

/** The viewer without its window (also for snapshots: with [stepped], a video gone to a frame). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaPages(media: List<ChatMedia>, start: Int, onMark: ((Markup) -> Unit)? = null, stepped: Stepper? = null, onDismiss: () -> Unit) {
    val pager = rememberPagerState(initialPage = start) { media.size }
    var bars by remember { mutableStateOf(true) }  // a tap on a picture hides them
    var zoomed by remember { mutableStateOf(false) }
    LaunchedEffect(pager.settledPage) { zoomed = false }
    var speed by remember { mutableFloatStateOf(1f) }  // for every video here
    val frames = remember { FrameCache.forPhone() }
    val now = media[pager.currentPage]
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = !zoomed, beyondViewportPageCount = 1, pageSpacing = 16.dp, key = { media[it].id }) { page ->
            val m = media[page]
            val active = pager.settledPage == page
            if (m.video) VideoPage(m, active, speed, { speed = it }, frames, onMark, stepped)
            else PicturePage(m, active, onTap = { bars = !bars }, onZoomed = { if (active) zoomed = it }, onMark = onMark.takeIf { bars })
        }
        if (bars || now.video) Row(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                .statusBarsPadding()
                .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    now.name.ifEmpty { if (now.video) "Video" else "Picture" },
                    style = Type.title.copy(fontSize = 15.sp), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val about = listOfNotNull(
                    if (media.size > 1) "${pager.currentPage + 1} of ${media.size}" else null,
                    if (now.w > 0) "${now.w}×${now.h}" else null,
                    if (now.video && LocalChatImages.current?.streams(now)?.firstOrNull()?.light == true) "lighter copy, 720p" else null,
                ).joinToString("  ·  ")
                if (about.isNotEmpty()) Text(about, style = Type.small, color = Color.White.copy(alpha = 0.65f))
            }
            Box(
                Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) { Icon(Glyph.Close, contentDescription = "Close", tint = Color.White, modifier = Modifier.size(24.dp)) }
        }
    }
}

/** What there is of a picture already, while the whole one comes. */
@Composable
private fun soFar(id: String) = LocalChatImages.current?.let { it.cached(id, LARGE_PX) ?: it.cached(id, THUMB_PX) }

@Composable
private fun PicturePage(m: ChatMedia, active: Boolean, onTap: () -> Unit, onZoomed: (Boolean) -> Unit, onMark: ((Markup) -> Unit)? = null) {
    val (full, state) = rememberPicture(m.id, FULL_PX)
    val bitmap = full ?: soFar(m.id)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun zoomTo(to: Float, around: Offset, pan: Offset = Offset.Zero) {
        val s = to.coerceIn(1f, 8f)
        val c = around - Offset(size.width / 2f, size.height / 2f)  // what is under the fingers stays there
        val o = (offset - c) * (s / scale) + c + pan
        val mx = (s - 1f) * size.width / 2f
        val my = (s - 1f) * size.height / 2f
        scale = s
        offset = if (s == 1f) Offset.Zero else Offset(o.x.coerceIn(-mx, mx), o.y.coerceIn(-my, my))
        onZoomed(s > 1f)
    }
    LaunchedEffect(active) { if (!active) { scale = 1f; offset = Offset.Zero } }
    Box(Modifier.fillMaxSize().onSizeChanged { size = it }, contentAlignment = Alignment.Center) {
        when {
            bitmap != null -> Image(
                bitmap.asImageBitmap(),
                contentDescription = "Picture ${m.name}".trim(),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = { if (scale > 1f) zoomTo(1f, it) else zoomTo(2.5f, it) },
                            onTap = { onTap() },
                        )
                    }
                    .pointerInput(Unit) {
                        // One finger on an unzoomed picture is left to the pager.
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var moved = Offset.Zero
                            var ours = false
                            do {
                                val e = awaitPointerEvent()
                                val fingers = e.changes.count { it.pressed }
                                if (fingers > 1) ours = true
                                else if (scale > 1f) { moved += e.calculatePan(); if (moved.getDistance() > viewConfiguration.touchSlop) ours = true }
                                if (ours && (fingers > 1 || scale > 1f)) {
                                    val at = e.calculateCentroid()
                                    if (at != Offset.Unspecified) zoomTo(scale * e.calculateZoom(), at, e.calculatePan())
                                    e.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            } while (e.changes.any { it.pressed })
                        }
                    }
                    .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
            )
            state == Loading.Failed -> Text("This picture isn't on the Mac any more.", style = Type.body, color = Ink.dust)
            else -> ShimmerText("Loading the picture…", Type.small, base = Ink.dust, light = Ink.text)
        }
        if (onMark != null && full != null) Box(
            Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(12.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
        ) { ViewerKey(Glyph.Edit, "Draw on this picture") { onMark(Markup(m, full, markedLine(m))) } }
    }
}

/** Short ones play again from the start, as a render is looked at. */
private const val LOOP_MS = 30_000

/** Plays one video from the Mac into its view. All on the main thread. */
private class VideoPlayer(private val context: Context) : TextureView.SurfaceTextureListener {
    val view = TextureView(context).also { it.surfaceTextureListener = this }
    var ready by mutableStateOf(false)
    var playing by mutableStateOf(false)
    var waiting by mutableStateOf(false)   // for more of it to come
    var drawn by mutableStateOf(false)     // its first frame shows
    var failed by mutableStateOf(false)
    var at by mutableLongStateOf(0L)
    var length by mutableLongStateOf(0L)
    var ratio by mutableFloatStateOf(0f)
    private var pixels = IntSize.Zero
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var wanted = false             // to play once it can
    private var heard = false              // it has sound: a silent render leaves your music on
    private val sound = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(sound)
        .setOnAudioFocusChangeListener { if (it < 0) pause() }.build()

    var light by mutableStateOf(false)     // plays the Mac's lighter stream, not the file
    private var others = emptyList<MediaStream>()  // to try when this one can't be played

    /** How fast it plays: 1, or less for slow motion. */
    var speed = 1f
        set(to) { field = to; if (playing) pace() }
    var onNoPace: () -> Unit = {}          // this phone can't play it slower
    private var paced = 1f                 // as the player was told
    private var seeking = false
    private var landed: (() -> Unit)? = null  // once it shows the place it plays on from

    // Told again with every play and every turn of a loop: some phones forget.
    // Never while paused: that would start it.
    private fun pace() {
        val p = player?.takeIf { ready } ?: return
        if (speed == 1f && paced == 1f) return
        runCatching { p.playbackParams = PlaybackParams().allowDefaults().setPitch(1f).setSpeed(speed) }
            .onSuccess { paced = speed }.onFailure { if (speed != 1f) onNoPace() }
    }

    fun open(streams: List<MediaStream>) {
        val from = streams.firstOrNull() ?: return
        val again = wanted
        close()
        wanted = again
        others = streams.drop(1)
        light = from.light
        failed = false
        paced = 1f
        player = MediaPlayer().apply {
            setAudioAttributes(sound)
            setOnPreparedListener {
                ready = true
                heard = runCatching { it.trackInfo.any { t -> t.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO } }.getOrDefault(true)
                length = it.duration.toLong().coerceAtLeast(0)
                it.isLooping = length in 1..LOOP_MS
                if (wanted) play()
            }
            setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) { ratio = w.toFloat() / h; pixels = IntSize(w, h) } }
            setOnSeekCompleteListener { seeking = false }
            setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> drawn = true
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> waiting = true
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> waiting = false
                }
                false
            }
            setOnCompletionListener { playing = false; at = length; view.keepScreenOn = false }
            setOnErrorListener { _, _, _ -> fail(); true }
            surface?.let(::setSurface)
            runCatching { setDataSource(context, Uri.parse(from.url), from.headers); prepareAsync() }.onFailure { fail() }
        }
    }

    private fun fail() {
        if (!ready && others.isNotEmpty()) { view.post { if (player != null) open(others) }; return }
        failed = true; ready = false; playing = false; waiting = false; view.keepScreenOn = false
    }

    fun play() {
        wanted = true
        val p = player?.takeIf { ready } ?: return
        if (heard) audio.requestAudioFocus(focus)
        p.start()
        playing = true
        pace()
        view.keepScreenOn = true
    }

    fun pause() {
        wanted = false
        if (playing) player?.let { it.pause(); at = it.currentPosition.toLong() }  // the frame it stopped at
        playing = false
        view.keepScreenOn = false
    }

    /** Plays on from [ms]; [then]: its picture is the one from there. */
    fun playFrom(ms: Long, then: () -> Unit) {
        if (!ready) return
        seek(ms)
        seeking = true
        landed = then
        play()
    }

    private fun land() { landed?.let { landed = null; it() } }

    /** What it shows, as large as the video is. */
    fun shot(): Bitmap? {
        if (!drawn || pixels.width <= 0) return null
        val k = minOf(1f, 1920f / maxOf(pixels.width, pixels.height))
        return runCatching { view.getBitmap((pixels.width * k).toInt(), (pixels.height * k).toInt()) }.getOrNull()
    }

    fun seek(to: Long) {
        at = to
        if (ready) player?.seekTo(to, MediaPlayer.SEEK_CLOSEST)
    }

    fun tick() {
        if (!ready || !playing) return
        val now = player?.currentPosition?.toLong() ?: return
        if (now < at - 500 && paced != 1f) pace()       // from the start again
        if (landed != null && now > at + 400) land()    // it went on without a word
        at = now
    }

    fun close() {
        player?.release()
        player = null
        ready = false; playing = false; waiting = false; drawn = false
        seeking = false; landed = null
        audio.abandonAudioFocusRequest(focus)
        view.keepScreenOn = false
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { surface = Surface(t).also { player?.setSurface(it) } }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) { if (playing && !drawn) drawn = true; if (playing && !seeking) land() }
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
        player?.setSurface(null)
        surface?.release()
        surface = null
        return true
    }
}

/** 1x, 0.5x, 0.25x, and 1x again. */
internal fun nextSpeed(speed: Float) = when (speed) { 1f -> 0.5f; 0.5f -> 0.25f; else -> 1f }
internal fun speedName(speed: Float) = when (speed) { 1f -> "1x"; 0.5f -> "0.5x"; else -> "0.25x" }

/**
 * A video: its still until it plays, tap to pause; it stops when swiped away
 * or the app leaves the screen. Paused, the keys beside Play go one frame back
 * or on: exact pictures from the Mac, over the player's own.
 */
@Composable
private fun VideoPage(
    m: ChatMedia, active: Boolean, speed: Float, onSpeed: (Float) -> Unit, frames: FrameCache,
    onMark: ((Markup) -> Unit)?, stepped: Stepper?,
) {
    val context = LocalContext.current
    val source = LocalChatImages.current
    val scope = rememberCoroutineScope()
    val player = remember(m.id) { source?.streams(m)?.ifEmpty { null }?.let { VideoPlayer(context) } }
    val steps = stepped ?: remember(m.id) { if (source != null && m.frames > 0) Stepper(m.id, source, frames, scope) else null }
    val onScreen = rememberOnScreen()
    var tries by remember { mutableIntStateOf(0) }
    LaunchedEffect(player, active, tries) {
        if (!active) steps?.leave()
        if (player == null) return@LaunchedEffect
        if (!active) { player.close(); player.at = 0; return@LaunchedEffect }
        player.play()
        source?.streams(m)?.let(player::open)
    }
    LaunchedEffect(player, speed) { player?.onNoPace = { onSpeed(1f) }; player?.speed = speed }
    LaunchedEffect(onScreen) { if (!onScreen) player?.pause() }
    DisposableEffect(player) { onDispose { player?.close() } }
    LaunchedEffect(player, player?.playing) { while (player?.playing == true) { player.tick(); delay(60) } }

    // One the phone can't play can still be gone through.
    val paused = active && (player == null || !player.playing && (player.ready || player.failed))
    LaunchedEffect(steps, paused) { if (paused) steps?.load() }

    var dragged by remember { mutableStateOf<Float?>(null) }
    val still = rememberPicture(m.id, LARGE_PX).first ?: soFar(m.id)
    val ratio = player?.ratio?.takeIf { it > 0f } ?: if (m.w > 0 && m.h > 0) m.w.toFloat() / m.h else still?.let { it.width.toFloat() / it.height } ?: (16f / 9f)
    val length = player?.length?.takeIf { it > 0 } ?: m.ms
    val times = steps?.times
    val frame = steps?.at?.takeIf { it >= 0 && times != null }  // gone to; null: the player's picture shows
    // Read where it is shown only: it changes all the time while it plays.
    fun here() = frame?.let { times!!.at(it) / 1000 } ?: player?.at ?: 0L

    fun toggle() {
        val p = player ?: return
        when {
            p.playing -> p.pause()
            frame != null && frame < times!!.count - 1 -> p.playFrom(here()) { steps.leave() }
            else -> { steps?.leave(); if (frame != null || length > 0 && p.at >= length) p.seek(0); p.play() }
        }
    }

    fun mark() {
        val at = here()
        scope.launch {
            val pic = steps?.exactly(at)
            val t = steps?.times
            if (pic != null && t != null) {
                val n = steps.at
                onMark?.invoke(Markup(m, pic, markedLine(m, t.at(n), n, t.count), "Frame $n of ${t.count}  ·  ${clockMs(t.at(n))}", markedName(m.name, n)))
            } else if (frame == null) player?.shot()?.let {  // the Mac can't cut it: what the phone shows
                steps?.leave()
                onMark?.invoke(Markup(m, it, markedLine(m, at * 1000), clockMs(at * 1000)))
            }
        }
    }

    Box(
        Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = "Play or pause") { toggle() },
        contentAlignment = Alignment.Center,
    ) {
        if (player != null) AndroidView(
            factory = { player.view.also { v -> (v.parent as? ViewGroup)?.removeView(v) } },
            modifier = Modifier.aspectRatio(ratio),
        )
        if (player?.drawn != true && still != null) Image(still.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        val exact = steps?.picture
        if (frame != null && exact != null) Image(
            remember(exact) { exact.asImageBitmap() }, contentDescription = "Frame $frame", contentScale = ContentScale.FillBounds, modifier = Modifier.aspectRatio(ratio),
        )
        when {
            frame != null && player?.playing != true -> {}
            player?.failed == true -> Column(
                Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.75f)).clickable(role = Role.Button) { tries++ }.padding(horizontal = 22.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("It didn't play on this phone", style = Type.label, color = Color.White)
                Text("Tap to try again", style = Type.small, color = Color.White.copy(alpha = 0.7f))
            }
            player != null && active && (!player.ready || player.waiting) -> Box(
                Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 18.dp, vertical = 9.dp),
            ) { ShimmerText("Loading…", Type.label, base = Color.White.copy(alpha = 0.7f), light = Color.White) }
            // Over a paused picture it would hide what is looked at: Play is below.
            player?.playing != true && player?.drawn != true -> Box(
                Modifier.size(68.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center,
            ) { Icon(Glyph.Play, contentDescription = "Play", tint = Color.White, modifier = Modifier.size(28.dp)) }
        }

        BoxWithConstraints(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))))
                .navigationBarsPadding()
                .padding(start = 8.dp, end = 8.dp, top = 24.dp, bottom = 8.dp),
        ) {
            val keys = @Composable {
                val stepping = paused && steps != null
                if (steps != null) FrameKey(Glyph.FrameBack, "One frame back", stepping, { !steps.coming }, steps::rest) { held -> steps.step(-1, player?.at ?: 0, held) }
                val on = player?.playing == true
                ViewerKey(if (on) Glyph.Pause else Glyph.Play, if (on) "Pause" else "Play", onClick = ::toggle)
                if (steps != null) FrameKey(Glyph.FrameOn, "One frame on", stepping, { !steps.coming }, steps::rest) { held -> steps.step(1, player?.at ?: 0, held) }
            }
            val pencil = @Composable {
                if (onMark != null && paused && (steps != null || player?.drawn == true)) ViewerKey(Glyph.Edit, "Draw on this frame", onClick = ::mark)
                else Spacer(Modifier.size(48.dp))
            }
            val wide = maxWidth > 560.dp
            val counted = paused && steps != null && dragged == null && (times != null || steps.coming || steps.failed)
            val count = @Composable {
                val n = frame ?: times?.showing(here())
                val say = if (n == null) "Finding this frame…" else "Frame $n of ${times!!.count}  ·  ${clockMs(times.at(n))}"
                if (steps != null) FrameCount(say, steps.coming, steps.failed)
            }
            val timeline = @Composable { side: Modifier ->
                Row(side, verticalAlignment = Alignment.CenterVertically) {
                    val now = dragged?.let { (it * length).toLong() } ?: here()
                    if (wide && counted) count() else Text(clock(now), style = Type.small, color = Color.White)
                    TimeSlider(
                        value = dragged ?: if (length > 0) (now.toFloat() / length).coerceIn(0f, 1f) else 0f,
                        // A stream is made from where it is watched: it goes there once, when the finger lifts.
                        onChange = { steps?.leave(); dragged = it; if (length > 0 && player?.light == false) player.seek((it * length).toLong()) },
                        onDone = { dragged?.let { if (length > 0) player?.seek((it * length).toLong()) }; dragged = null },
                        enabled = player?.ready == true && length > 0,
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    )
                    Text(clock(length), style = Type.small, color = Color.White.copy(alpha = 0.7f))
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (!wide && counted) Box(Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 14.dp, vertical = 5.dp)) { count() }
                if (wide) Row(verticalAlignment = Alignment.CenterVertically) {
                    SpeedKey(speed, onSpeed)
                    keys()
                    timeline(Modifier.weight(1f).padding(horizontal = 12.dp))
                    pencil()
                } else {
                    timeline(Modifier.padding(horizontal = 12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        SpeedKey(speed, onSpeed)
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) { keys() }
                        pencil()
                    }
                }
            }
        }
    }
}

/** Which frame of a paused video shows; [coming]: it is on its way from the Mac. */
@Composable
private fun FrameCount(say: String, coming: Boolean, failed: Boolean) {
    val style = Type.label.copy(fontFeatureSettings = "tnum")  // digits of one width: it doesn't tremble from frame to frame
    when {
        failed -> Text("The Mac couldn't cut this frame", style = style, color = Ink.yellow)
        coming -> ShimmerText(say, style, base = Color.White.copy(alpha = 0.6f), light = Color.White)
        else -> Text(say, style = style, color = Color.White)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeSlider(value: Float, onChange: (Float) -> Unit, onDone: () -> Unit, enabled: Boolean, modifier: Modifier) {
    Slider(
        value = value, onValueChange = onChange, onValueChangeFinished = onDone, enabled = enabled,
        thumb = { Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(14.dp).clip(CircleShape).background(Color.White)) } },
        track = { st ->
            Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f))) {
                Box(Modifier.fillMaxWidth(st.value.coerceIn(0f, 1f)).height(3.dp).background(Color.White))
            }
        },
        modifier = modifier,
    )
}

@Composable
private fun ViewerKey(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(22.dp))
    }
}

/** The speed it plays at; a tap takes the next one. */
@Composable
private fun SpeedKey(speed: Float, onSpeed: (Float) -> Unit) {
    val slow = speed != 1f
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = "Play at " + speedName(nextSpeed(speed))) { onSpeed(nextSpeed(speed)) }
            .semantics { contentDescription = "Speed " + speedName(speed) },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            speedName(speed), style = Type.label, color = if (slow) Ink.night else Color.White,
            modifier = if (slow) Modifier.clip(CircleShape).background(Color.White).padding(horizontal = 7.dp, vertical = 3.dp) else Modifier,
        )
    }
}

/**
 * A key that steps when it is touched, and goes on while it is held: each
 * step once the one before shows ([settled]), nine a second at most. Not
 * [shown], it keeps its room, so Play stays where it is.
 */
@Composable
private fun FrameKey(icon: ImageVector, label: String, shown: Boolean, settled: () -> Boolean, onUp: () -> Unit, onStep: (held: Boolean) -> Unit) {
    if (!shown) { Spacer(Modifier.size(48.dp)); return }
    val scope = rememberCoroutineScope()
    val step by rememberUpdatedState(onStep)
    val there by rememberUpdatedState(settled)
    var down by remember { mutableStateOf(false) }
    Box(
        Modifier.size(48.dp).clip(CircleShape).background(Color.White.copy(alpha = if (down) 0.22f else 0f))
            .semantics { role = Role.Button; contentDescription = label; onClick { step(false); true } }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    down = true
                    step(false)
                    val going = scope.launch {
                        delay(400)
                        while (true) { if (there()) step(true); delay(110) }
                    }
                    try {
                        do { val e = awaitPointerEvent(); e.changes.forEach { it.consume() } } while (e.changes.any { it.pressed })
                    } finally {
                        going.cancel()
                        down = false
                        onUp()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp)) }
}
