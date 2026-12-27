package dev.akbxr.herdsman

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

/**
 * The conversation's pictures and videos over everything, opened at one:
 * swipe to the others. A picture: pinch or double-tap to zoom, drag when
 * zoomed. A video plays from the Mac while it loads.
 */
@Composable
fun MediaViewer(all: List<ChatMedia>, start: ChatMedia, onDismiss: () -> Unit) {
    // As it was when opened: messages coming in don't move the pages.
    val media = remember(start) { if (all.any { it.id == start.id }) all else listOf(start) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        MediaPages(media, media.indexOfFirst { it.id == start.id }.coerceAtLeast(0), onDismiss)
    }
}

/** The viewer without its window (also for snapshots). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaPages(media: List<ChatMedia>, start: Int, onDismiss: () -> Unit) {
    val pager = rememberPagerState(initialPage = start) { media.size }
    var bars by remember { mutableStateOf(true) }  // a tap on a picture hides them
    var zoomed by remember { mutableStateOf(false) }
    LaunchedEffect(pager.settledPage) { zoomed = false }
    val now = media[pager.currentPage]
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = !zoomed, beyondViewportPageCount = 1, pageSpacing = 16.dp, key = { media[it].id }) { page ->
            val m = media[page]
            val active = pager.settledPage == page
            if (m.video) VideoPage(m, active)
            else PicturePage(m, active, onTap = { bars = !bars }, onZoomed = { if (active) zoomed = it })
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
private fun PicturePage(m: ChatMedia, active: Boolean, onTap: () -> Unit, onZoomed: (Boolean) -> Unit) {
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

    fun open(streams: List<MediaStream>) {
        val from = streams.firstOrNull() ?: return
        val again = wanted
        close()
        wanted = again
        others = streams.drop(1)
        light = from.light
        failed = false
        player = MediaPlayer().apply {
            setAudioAttributes(sound)
            setOnPreparedListener {
                ready = true
                heard = runCatching { it.trackInfo.any { t -> t.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO } }.getOrDefault(true)
                length = it.duration.toLong().coerceAtLeast(0)
                it.isLooping = length in 1..LOOP_MS
                if (wanted) play()
            }
            setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) ratio = w.toFloat() / h }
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
        view.keepScreenOn = true
    }

    fun pause() {
        wanted = false
        if (playing) player?.pause()
        playing = false
        view.keepScreenOn = false
    }

    fun seek(to: Long) {
        at = to
        if (ready) player?.seekTo(to, MediaPlayer.SEEK_CLOSEST)
    }

    fun tick() { if (ready && playing) player?.let { at = it.currentPosition.toLong() } }

    fun close() {
        player?.release()
        player = null
        ready = false; playing = false; waiting = false; drawn = false
        audio.abandonAudioFocusRequest(focus)
        view.keepScreenOn = false
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { surface = Surface(t).also { player?.setSurface(it) } }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) { if (playing && !drawn) drawn = true }
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
        player?.setSurface(null)
        surface?.release()
        surface = null
        return true
    }
}

/** A video: its still until it plays, tap to pause; it stops when swiped away or the app leaves the screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoPage(m: ChatMedia, active: Boolean) {
    val context = LocalContext.current
    val source = LocalChatImages.current
    val player = remember(m.id) { source?.streams(m)?.ifEmpty { null }?.let { VideoPlayer(context) } }
    val onScreen = rememberOnScreen()
    var tries by remember { mutableIntStateOf(0) }
    LaunchedEffect(player, active, tries) {
        if (player == null) return@LaunchedEffect
        if (!active) { player.close(); player.at = 0; return@LaunchedEffect }
        player.play()
        source?.streams(m)?.let(player::open)
    }
    LaunchedEffect(onScreen) { if (!onScreen) player?.pause() }
    DisposableEffect(player) { onDispose { player?.close() } }
    LaunchedEffect(player, player?.playing) { while (player?.playing == true) { player.tick(); delay(60) } }

    var dragged by remember { mutableStateOf<Float?>(null) }
    val still = rememberPicture(m.id, LARGE_PX).first ?: soFar(m.id)
    val ratio = player?.ratio?.takeIf { it > 0f } ?: if (m.w > 0 && m.h > 0) m.w.toFloat() / m.h else still?.let { it.width.toFloat() / it.height } ?: (16f / 9f)
    val length = player?.length?.takeIf { it > 0 } ?: m.ms
    fun toggle() { player?.let { if (it.playing) it.pause() else { if (length > 0 && it.at >= length) it.seek(0); it.play() } } }

    Box(
        Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = "Play or pause") { toggle() },
        contentAlignment = Alignment.Center,
    ) {
        if (player != null) AndroidView(
            factory = { player.view.also { v -> (v.parent as? ViewGroup)?.removeView(v) } },
            modifier = Modifier.aspectRatio(ratio),
        )
        if (player?.drawn != true && still != null) Image(still.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        when {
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
            player?.playing != true -> Box(
                Modifier.size(68.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center,
            ) { Icon(Glyph.Play, contentDescription = "Play", tint = Color.White, modifier = Modifier.size(28.dp)) }
        }
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))))
                .navigationBarsPadding()
                .padding(start = 8.dp, end = 20.dp, top = 24.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = ::toggle), contentAlignment = Alignment.Center) {
                val on = player?.playing == true
                Icon(if (on) Glyph.Pause else Glyph.Play, contentDescription = if (on) "Pause" else "Play", tint = Color.White, modifier = Modifier.size(22.dp))
            }
            val at = dragged?.let { (it * length).toLong() } ?: player?.at ?: 0L
            Text(clock(at), style = Type.small, color = Color.White)
            Slider(
                value = dragged ?: if (length > 0) (at.toFloat() / length).coerceIn(0f, 1f) else 0f,
                // A stream is made from where it is watched: it goes there once, when the finger lifts.
                onValueChange = { dragged = it; if (length > 0 && player?.light == false) player.seek((it * length).toLong()) },
                onValueChangeFinished = { dragged?.let { if (length > 0) player?.seek((it * length).toLong()) }; dragged = null },
                enabled = player?.ready == true && length > 0,
                thumb = { Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(14.dp).clip(CircleShape).background(Color.White)) } },
                track = { st ->
                    Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f))) {
                        Box(Modifier.fillMaxWidth(st.value.coerceIn(0f, 1f)).height(3.dp).background(Color.White))
                    }
                },
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
            )
            Text(clock(length), style = Type.small, color = Color.White.copy(alpha = 0.7f))
        }
    }
}
