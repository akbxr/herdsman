package dev.akbxr.herdsman

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.delay
import java.nio.ByteBuffer

// The picture on a finished agent's notification (Watch.kt): what its turn
// came to, a render or a screenshot, so that you see whether it is any good
// without opening the app. One look at the end of the conversation, at most
// one more, and one picture; whatever goes wrong, the notification stays as
// it was.

/** What is asked for: the last items (a longer turn's result is still at its end), and pixels on the longer side. */
private const val RESULT_ITEMS = 12
private const val RESULT_PX = 800

/** A picture the Mac can't scale (WebP) comes as it is: not when it is heavier than this. */
private const val RESULT_BYTES = 2_000_000L

/** How long the end of the turn may take to reach the transcript, after the agent said it is done. */
private const val LATE_S = 2

/** The time all of it may take. A result later than this is no news anymore. */
const val RESULT_MS = 30_000L

/**
 * What the agent's last turn came to: the last picture or video its answers
 * name, else the last one a tool looked at. Only from after your last message,
 * so never what an earlier turn made.
 */
fun resultOf(items: List<ChatItem>): ChatMedia? {
    val turn = items.drop(items.indexOfLast { it.kind == "user" } + 1)
    fun last(kind: String) = turn.lastOrNull { it.kind == kind && it.media.isNotEmpty() }?.media?.last()
    return last("assistant") ?: last("tools")
}

class ResultPicture(val bitmap: Bitmap, val media: ChatMedia)

/** The picture of what the agent in [terminal] just finished (for a video its still); null when its turn has none. */
suspend fun Api.resultPicture(terminal: String): ResultPicture? {
    val first = chat(terminal, null, RESULT_ITEMS, hold = false)
    var page = first.value ?: return null
    if (page.log.source.isEmpty()) return null  // no conversation to look at
    // A turn ends with an answer. Without one it isn't written down yet: the
    // Mac says when it is (one from before can't, and is asked a bit later).
    if (page.items.lastOrNull()?.kind != "assistant") {
        if (first.heard == Heard.AtOnce) delay(LATE_S * 1000L)
        chat(terminal, page, RESULT_ITEMS, waitS = LATE_S).value?.let { page = it }
    }
    val media = resultOf(page.items) ?: return null
    return decodeWhole(image(media.id, RESULT_PX, RESULT_BYTES), RESULT_PX)?.let { ResultPicture(it, media) }
}

/** The picture, at most [px] on its longer side; null when it isn't one or its end is missing (still being written). */
fun decodeWhole(bytes: ByteArray, px: Int): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT < 28) return decodeSampled(bytes, px)
    // BitmapFactory gives the half that is there, with the rest grey. This one throws.
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
        val (w, h) = info.size.width to info.size.height
        val longer = maxOf(w, h)
        if (longer > px) decoder.setTargetSize((w * px / longer).coerceAtLeast(1), (h * px / longer).coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE  // it goes to another process
    }
}.getOrNull()

/**
 * The picture on a clear ground twice as wide as high, if it isn't that wide
 * itself. Android fills the notification's width and cuts off what is higher
 * than the words and the answer's button leave room for: about half of it. A
 * render without its head and feet says little.
 */
internal fun uncut(b: Bitmap): Bitmap {
    val w = b.height * 2
    if (b.width >= w) return b
    return Bitmap.createBitmap(w, b.height, Bitmap.Config.ARGB_8888).also { Canvas(it).drawBitmap(b, (w - b.width) / 2f, 0f, null) }
}

/**
 * Puts [p] on a notification that is showing already, without a second sound:
 * under the words when unfolded, small beside them when folded. [hidden]: what
 * the lock screen shows instead when you hide sensitive content there.
 */
fun NotificationCompat.Builder.withPicture(p: ResultPicture, hidden: Notification): NotificationCompat.Builder =
    setLargeIcon(p.bitmap)
        .setStyle(
            NotificationCompat.BigPictureStyle()
                .bigPicture(uncut(p.bitmap))
                .bigLargeIcon(null as Bitmap?)
                .setContentDescription((if (p.media.video) "Video " else "Picture ") + p.media.name),
        )
        .setOnlyAlertOnce(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(hidden)
