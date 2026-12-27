package dev.akbxr.herdsman

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

/** Pixels on the longer side: among others, on its own in the chat, and in the viewer. */
const val THUMB_PX = 640
const val LARGE_PX = 1080
const val FULL_PX = 2048

/**
 * A picture or a video in the conversation: yours, one a tool looked at, or
 * a file an answer names. [w]×[h]: its size, 0 not known; [ms]: a video's
 * length; [heavy]: its file doesn't come as fast as it plays, from afar;
 * [fps]: a video's frames in a second, on average, 0 when they can't be gone
 * through one by one; [frames]: how many there are; [path]: the file as the
 * agent wrote it, when that says more than its name.
 */
data class ChatMedia(
    val id: String, val video: Boolean = false, val name: String = "", val w: Int = 0, val h: Int = 0, val ms: Long = 0, val heavy: Boolean = false,
    val fps: Double = 0.0, val frames: Int = 0, val path: String = "",
) {
    companion object {
        /** An item's media; from a Mac before it sent them, the pictures of your messages. */
        fun listFrom(item: JSONObject): List<ChatMedia> {
            item.optJSONArray("media")?.let { a ->
                return (0 until a.length()).map { i ->
                    val m = a.getJSONObject(i)
                    ChatMedia(
                        m.getString("id"), m.optString("kind") == "video", m.optString("name"), m.optInt("w"), m.optInt("h"), m.optLong("ms"), m.optBoolean("heavy"),
                        m.optDouble("fps", 0.0), m.optInt("frames"), m.optString("path"),
                    )
                }
            }
            return item.optJSONArray("images")?.let { a -> (0 until a.length()).map { ChatMedia(a.getString(it)) } } ?: emptyList()
        }
    }
}

/**
 * Where a video plays from: its address and what the request must carry.
 * [light]: a lighter one the Mac makes while it is watched, not the file.
 */
data class MediaStream(val url: String, val headers: Map<String, String>, val light: Boolean = false)

/**
 * The chat's pictures, from the Mac (GET /api/image): by id, at most [px]
 * on the longer side; of a video, a still. Null: it can't be had (gone from
 * the Mac).
 */
interface ChatImages {
    fun cached(id: String, px: Int): Bitmap?
    suspend fun load(id: String, px: Int): Bitmap?
    /** Where a video can be played from, the best first. */
    fun streams(m: ChatMedia): List<MediaStream> = emptyList()
    /** When each frame of a video shows; null: the Mac can't say. */
    suspend fun frameTimes(id: String): FrameTimes? = null
    /** Frames of a video cut on the Mac, as JPEGs, one after another. */
    fun frames(id: String, batch: Batch): Flow<ByteArray> = emptyFlow()
}

val LocalChatImages = staticCompositionLocalOf<ChatImages?> { null }

/** Fetches with the token, decodes off the main thread, keeps what it decoded. */
class ChatImageLoader(private val api: Api) : ChatImages {
    // An eighth of the app's memory, in KB.
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    override fun cached(id: String, px: Int): Bitmap? = cache.get("$id@$px")

    override suspend fun load(id: String, px: Int): Bitmap? {
        cached(id, px)?.let { return it }
        val bytes = runCatching { api.image(id, px) }.getOrNull() ?: return null
        return withContext(Dispatchers.Default) { decodeSampled(bytes, px) }?.also { cache.put("$id@$px", it) }
    }

    override fun streams(m: ChatMedia) = api.mediaStreams(m)

    override suspend fun frameTimes(id: String): FrameTimes? = try {
        api.frameTimes(id)
    } catch (e: IOException) {
        null
    }

    override fun frames(id: String, batch: Batch) = api.frames(id, batch)
}

/** Decodes at the smallest power-of-two step that keeps [maxPx] on the longer side. */
fun decodeSampled(bytes: ByteArray, maxPx: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

internal enum class Loading { Waiting, Done, Failed }

/** A picture by id, at [px]: what it is so far. */
@Composable
internal fun rememberPicture(id: String, px: Int): Pair<Bitmap?, Loading> {
    val source = LocalChatImages.current
    var bitmap by remember(id, px) { mutableStateOf(source?.cached(id, px)) }
    var state by remember(id, px) { mutableStateOf(if (bitmap != null) Loading.Done else if (source == null) Loading.Failed else Loading.Waiting) }
    LaunchedEffect(id, px) {
        if (bitmap != null || source == null) return@LaunchedEffect
        val b = source.load(id, px)
        bitmap = b
        state = if (b != null) Loading.Done else Loading.Failed
    }
    return bitmap to state
}

/**
 * The pictures and videos in a message of yours: one as it is shaped, more
 * as squares two to a row. Tap one to see it whole.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatPictures(media: List<ChatMedia>, onOpen: (ChatMedia) -> Unit, modifier: Modifier = Modifier) {
    if (media.size == 1) {
        val m = media[0]
        val (w, h) = shape(m, rememberPicture(m.id, THUMB_PX).first, 230.dp, 280.dp)
        MediaTile(m, w, h, THUMB_PX, onOpen, modifier)
        return
    }
    FlowRow(
        modifier.widthIn(max = 230.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        maxItemsInEachRow = 2,
    ) { media.forEach { MediaTile(it, 108.dp, 108.dp, THUMB_PX, onOpen) } }
}

/** What the agent's tools looked at: a row of small ones, under the calls. */
@Composable
fun MediaStrip(media: List<ChatMedia>, onOpen: (ChatMedia) -> Unit, modifier: Modifier = Modifier) {
    LazyRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(media, key = { it.id }) { m ->
            val (w, h) = row(m, rememberPicture(m.id, THUMB_PX).first, 104.dp, 60.dp, 190.dp)
            MediaTile(m, w, h, THUMB_PX, onOpen)
        }
    }
}

/**
 * The files an answer names: one as wide as the chat allows, more side by
 * side at one height, each over its file's name.
 */
@Composable
fun MediaShown(media: List<ChatMedia>, onOpen: (ChatMedia) -> Unit, modifier: Modifier = Modifier) {
    if (media.size == 1) {
        val m = media[0]
        val room = (LocalConfiguration.current.screenWidthDp - 32).coerceAtLeast(120).dp
        val (w, h) = shape(m, rememberPicture(m.id, LARGE_PX).first, room, 380.dp)
        Named(m, w, modifier) { MediaTile(m, w, h, LARGE_PX, onOpen) }
        return
    }
    LazyRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(media, key = { it.id }) { m ->
            val (w, h) = row(m, rememberPicture(m.id, THUMB_PX).first, 190.dp, 96.dp, 290.dp)
            Named(m, w) { MediaTile(m, w, h, THUMB_PX, onOpen) }
        }
    }
}

@Composable
private fun Named(m: ChatMedia, width: Dp, modifier: Modifier = Modifier, tile: @Composable () -> Unit) {
    Column(modifier.width(width)) {
        tile()
        if (m.name.isNotEmpty()) Text(
            m.name, style = Type.small.copy(fontSize = 12.sp), color = Ink.dust, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 5.dp, start = 2.dp),
        )
    }
}

/** One picture or video: its shape held while it loads, a video with ▶ and its length. */
@Composable
private fun MediaTile(m: ChatMedia, w: Dp, h: Dp, px: Int, onOpen: (ChatMedia) -> Unit, modifier: Modifier = Modifier) {
    val (bitmap, state) = rememberPicture(m.id, px)
    val what = (if (m.video) "Video" else "Picture") + if (m.name.isEmpty()) "" else " ${m.name}"
    val gone = state == Loading.Failed && !m.video  // a video plays without its still
    Box(
        modifier
            .size(w, h)
            .clip(RoundedCornerShape(12.dp))
            .then(if (state == Loading.Waiting) Modifier.shimmerBackground(Ink.well, Ink.rule) else Modifier.background(Ink.well))
            .then(
                if (gone) Modifier else Modifier.clickable(role = Role.Image, onClickLabel = if (m.video) "Play the video" else "Open the picture") { onOpen(m) },
            )
            .semantics { contentDescription = what },
        contentAlignment = Alignment.Center,
    ) {
        when {
            bitmap != null -> Image(bitmap.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            gone -> Text("Not on the Mac any more", style = Type.small.copy(fontSize = 11.sp, lineHeight = 14.sp), color = Ink.dust, modifier = Modifier.padding(8.dp))
        }
        if (m.video) {
            val small = h < 130.dp
            Box(
                Modifier.size(if (small) 34.dp else 52.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) { Icon(Glyph.Play, contentDescription = null, tint = Color.White, modifier = Modifier.size(if (small) 15.dp else 22.dp)) }
            if (m.ms > 0) Text(
                clock(m.ms), style = Type.small.copy(fontSize = 11.sp, lineHeight = 14.sp), color = Color.White,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

/** "0:07", "12:30", "1:02:03". */
fun clock(ms: Long): String {
    val s = (ms + 500) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Its size in pixels: as the Mac says, else as loaded, else a wide screen's. */
private fun pixels(m: ChatMedia, b: Bitmap?): Pair<Int, Int> = when {
    m.w > 0 && m.h > 0 -> m.w to m.h
    b != null -> b.width to b.height
    else -> 1600 to 900
}

/** Its size within maxW×maxH, keeping its shape; a small one grows at most to twice its pixels, a thin strip stays tall enough to tap. */
private fun shape(m: ChatMedia, b: Bitmap?, maxW: Dp, maxH: Dp): Pair<Dp, Dp> {
    val (w, h) = pixels(m, b)
    val scale = minOf(maxW.value / w, maxH.value / h, 2f)
    return (w * scale).coerceAtLeast(56f).dp to (h * scale).coerceAtLeast(44f).dp
}

/** Its size in a row [high]: as wide as its shape makes it, within reason. */
private fun row(m: ChatMedia, b: Bitmap?, high: Dp, minW: Dp, maxW: Dp): Pair<Dp, Dp> {
    val (w, h) = pixels(m, b)
    return (high * (w.toFloat() / h)).coerceIn(minW, maxW) to high
}
