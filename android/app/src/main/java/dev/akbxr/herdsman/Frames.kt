package dev.akbxr.herdsman

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.abs

// A paused video, frame by frame. The phone's player seeks to about there, in
// a second or so; the Mac cuts exact frames from the file (server/frames.go).
// A few are fetched at a time, ahead in the direction of the steps, so a step
// mostly shows what is here already.

/**
 * When each frame of a video shows, in microseconds, in order: from the
 * file's own header, so a video with uneven frames goes by its real times.
 */
class FrameTimes(private val us: LongArray) {
    val count get() = us.size

    fun at(n: Int): Long = us[n]

    /** The frame on the screen at [ms]. The player's milliseconds are cut off, not rounded. */
    fun showing(ms: Long): Int {
        val i = us.binarySearch(ms * 1000 + 999)
        return (if (i >= 0) i else -i - 2).coerceIn(0, count - 1)
    }

    companion object {
        /** From the Mac's answer: the first one's time, then [how many, ticks apart]. Null when there is none. */
        fun from(o: JSONObject): FrameTimes? {
            val scale = o.optLong("scale")
            val count = o.optInt("frames")
            if (scale <= 0 || count <= 0) return null
            val us = LongArray(count)
            var tick = o.optLong("start")
            us[0] = tick * 1_000_000 / scale
            var n = 1
            val runs = o.optJSONArray("runs")
            for (i in 0 until (runs?.length() ?: 0)) {
                val run = runs!!.getJSONArray(i)
                repeat(run.getInt(0)) { if (n < count) { tick += run.getLong(1); us[n++] = tick * 1_000_000 / scale } }
            }
            return if (n == count) FrameTimes(us) else null
        }
    }
}

/**
 * "0:03.250": a frame's time. Cut off, not rounded up: what is looked for
 * from this time on (ffmpeg -ss) is this frame, not the next.
 */
fun clockMs(us: Long): String {
    val ms = us / 1000
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d.%03d".format(s / 3600, s / 60 % 60, s % 60, ms % 1000) else "%d:%02d.%03d".format(s / 60, s % 60, ms % 1000)
}

/** Frames asked for together: [count] from [n] on, or backwards from it. [now]: the first of them is waited for. */
data class Batch(val n: Int, val count: Int, val back: Boolean, val now: Boolean) {
    fun holds(i: Int) = if (back) i in n - count + 1..n else i in n until n + count
}

private const val FIRST_BATCH = 6
private const val NEXT_BATCH = 12

/**
 * What to fetch when frame [n] is gone to and the steps go [dir] (1, -1; 0:
 * nowhere). [has]: whether a frame is here or on its way. Null: enough is. A
 * key held down ([fast]) needs more ahead than one tapped.
 */
fun nextBatch(n: Int, dir: Int, fast: Boolean, total: Int, has: (Int) -> Boolean): Batch? {
    if (dir == 0) return if (has(n)) null else Batch(n, 1, back = false, now = true)
    val enough = if (fast) 10 else 4
    var from = n
    while (from in 0 until total && has(from)) {
        from += dir
        if (abs(from - n) > enough + 1) return null
    }
    if (from !in 0 until total) return null
    val now = from == n
    var count = 1
    while (count < (if (now) FIRST_BATCH else NEXT_BATCH) && (from + dir * count).let { it in 0 until total && !has(it) }) count++
    return Batch(from, count, dir < 0, now)
}

/** Frames as they came (JPEG), at most [max] bytes of them, those not looked at for longest dropped. */
class FrameCache(private val max: Long) {
    private val kept = LinkedHashMap<String, ByteArray>(64, 0.75f, true)
    var used = 0L
        private set

    operator fun get(key: String): ByteArray? = kept[key]
    fun has(key: String) = kept.containsKey(key)
    fun put(key: String, bytes: ByteArray) {
        used += bytes.size - (kept.put(key, bytes)?.size ?: 0)
        val old = kept.entries.iterator()
        while (used > max && old.hasNext()) {
            val e = old.next()
            if (e.key == key) break
            used -= e.value.size
            old.remove()
        }
    }

    companion object {
        /** An eighth of the app's memory, with the one frame that is drawn (1920×1080 at most, mostly). */
        fun forPhone() = FrameCache((Runtime.getRuntime().maxMemory() / 8 - 1920L * 1080 * 4).coerceAtLeast(4L shl 20))
    }
}

/**
 * Fetches a video's frames and keeps them. Everything on one thread, [scope]'s.
 * [fetch]: a batch, frame after frame as they come.
 */
class FrameFeed(
    private val id: String, private val total: Int, private val kept: FrameCache, private val scope: CoroutineScope,
    private val fetch: (Batch) -> Flow<ByteArray>,
) {
    private class Run(val batch: Batch) {
        var got = 0
        var job: Job? = null
        fun brings(i: Int) = batch.holds(i) && abs(i - batch.n) >= got
    }

    private val runs = mutableListOf<Run>()
    private val news = MutableStateFlow(0)
    private var last = Triple(0, 0, false)   // where the steps are, and go

    private fun has(n: Int) = kept.has("$id#$n") || runs.any { it.brings(n) }

    /** Frame [n], once it is here; null when the Mac can't cut it. Those after it in [dir] are fetched too. */
    suspend fun frame(n: Int, dir: Int, fast: Boolean): ByteArray? {
        last = Triple(n, dir, fast)
        more()
        var again = runs.none { it.batch.now && it.brings(n) }  // fetched ahead and it didn't come: asked for itself, once
        while (true) {
            val seen = news.value
            kept["$id#$n"]?.let { return it }
            if (runs.none { it.brings(n) }) {
                if (!again) return null
                again = false
                more()
                continue
            }
            news.first { it != seen }
        }
    }

    private fun more() {
        val (n, dir, fast) = last
        val b = nextBatch(n, dir, fast, total, ::has) ?: return
        if (b.now) stop()                // it is waited for: nothing else on the line
        else if (runs.size > 1 || runs.any { it.batch.count - it.got > 4 }) return  // asked again when the one coming is nearly here
        val run = Run(b)
        runs += run
        run.job = scope.launch {
            var ok = false
            try {
                fetch(b).collect { bytes ->
                    if (run.got < b.count) kept.put("$id#${if (b.back) b.n - run.got else b.n + run.got}", bytes)
                    run.got++
                    news.value++
                    if (b.count - run.got == 4) more()
                }
                ok = run.got >= b.count
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {     // the frame asked for next says so
            } finally {
                runs -= run
                news.value++
            }
            if (ok) more()
        }
    }

    /** The key is let go: no more ahead than for one tapped. */
    fun rest() { last = last.copy(third = false) }

    /** Nothing more is fetched, and the Mac stops cutting. */
    fun stop() {
        val old = runs.toList()
        runs.clear()
        old.forEach { it.job?.cancel() }
    }
}

/** One video gone through frame by frame: which frame shows, and its picture. */
@Stable
class Stepper(private val id: String, private val source: ChatImages, private val kept: FrameCache, private val scope: CoroutineScope) {
    var times by mutableStateOf<FrameTimes?>(null)
        internal set
    /** The frame gone to; -1: none, the player's own picture shows. */
    var at by mutableIntStateOf(-1)
        internal set
    /** The picture of the frame last here, [at] or the one before it. */
    var picture by mutableStateOf<Bitmap?>(null)
        internal set
    var coming by mutableStateOf(false)
        internal set
    var failed by mutableStateOf(false)
        internal set
    private var asked: Deferred<FrameTimes?>? = null
    private var feed: FrameFeed? = null
    private var show: Job? = null
    private var walk = 0                     // counts the times it was left: a step from before is void

    /** When its frames show: asked for once it is paused, as it takes a round trip. */
    suspend fun load(): FrameTimes? {
        times?.let { return it }
        val a = asked ?: scope.async { source.frameTimes(id) }.also { asked = it }
        val t = a.await()
        if (t == null) asked = null else times = t
        return t
    }

    /**
     * One frame on ([dir] 1) or back (-1) from the one showing, or from what
     * the player shows at [ms]; 0: that one itself, exactly. [held]: the key is.
     */
    fun step(dir: Int, ms: Long, held: Boolean = false): Job {
        failed = false
        coming = true
        val mine = walk
        return scope.launch {
            val t = load()
            if (mine != walk) return@launch
            if (t == null) { coming = false; failed = true; return@launch }
            val to = ((if (at >= 0) at else t.showing(ms)) + dir).coerceIn(0, t.count - 1)
            at = to
            val f = feed ?: FrameFeed(id, t.count, kept, scope) { source.frames(id, it) }.also { feed = it }
            show?.cancel()
            show = scope.launch {
                val b = f.frame(to, dir, held)?.let { bytes -> withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } }
                if (b != null) picture = b
                failed = b == null
                coming = false
            }
        }
    }

    /** The key held down is let go. */
    fun rest() { feed?.rest() }

    /** The picture of the frame at [ms], or of the one showing, once it is here; null when it can't be had. */
    suspend fun exactly(ms: Long): Bitmap? {
        if (at < 0 || coming || failed || picture == null) step(0, ms).join()
        do { val now = show; now?.join() } while (now !== show)
        return if (failed) null else picture
    }

    /** Back to the player's own picture; what is on its way is let go. */
    fun leave() {
        walk++
        show?.cancel()
        feed?.stop()
        at = -1; picture = null; coming = false; failed = false
    }
}
