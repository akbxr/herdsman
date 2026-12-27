package dev.akbxr.herdsman

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FramesTest {
    private fun even(frames: Int, scale: Int, step: Int, start: Int = 0) =
        FrameTimes.from(JSONObject("""{"frames":$frames,"fps":0,"scale":$scale,"start":$start,"runs":[[${frames - 1},$step]]}"""))!!

    @Test fun times() {
        val t = even(720, 60, 1)
        assertEquals(720, t.count)
        assertEquals(3_250_000, t.at(195))
        assertEquals("0:03.250", clockMs(t.at(195)))
        // The player says whole milliseconds, cut off: every frame is found again from its own.
        for (n in 0 until t.count) assertEquals(n, t.showing(t.at(n) / 1000))
        assertEquals(195, t.showing(3265))
        assertEquals(0, t.showing(0))
        assertEquals(719, t.showing(99_000))

        val ntsc = even(300, 30000, 1001)
        assertEquals("0:00.033", clockMs(ntsc.at(1)))   // cut off: ffmpeg -ss 0.033 is this frame, 0.034 the next
        for (n in 0 until ntsc.count) assertEquals(n, ntsc.showing(ntsc.at(n) / 1000))

        // A screen recording: frames as they came, the first a little late.
        val uneven = FrameTimes.from(JSONObject("""{"frames":5,"scale":1000,"start":21,"runs":[[2,33],[1,100],[1,16]]}"""))!!
        assertEquals(listOf(21L, 54, 87, 187, 203), (0 until 5).map { uneven.at(it) / 1000 })
        assertEquals(listOf(0, 0, 2, 2, 3, 4), listOf(0L, 40, 87, 186, 187, 5000).map(uneven::showing))
        assertEquals("1:01:01.007", clockMs(3_661_007_900))

        // One picture, and answers that don't add up.
        assertEquals(1, FrameTimes.from(JSONObject("""{"frames":1,"scale":30,"start":0,"runs":[]}"""))!!.count)
        for (bad in listOf("""{}""", """{"frames":3,"scale":0,"runs":[[2,1]]}""", """{"frames":3,"scale":30,"start":0,"runs":[[1,1]]}""")) assertNull(FrameTimes.from(JSONObject(bad)))
    }

    @Test fun mediaSaysItsFrames() {
        fun of(more: String) = ChatMedia.listFrom(JSONObject("""{"media":[{"id":"f1","kind":"video","name":"a.mp4"$more}]}""")).single()
        assertEquals(ChatMedia("f1", true, "a.mp4", fps = 29.97, frames = 300, path = "out/a.mp4"), of(""","fps":29.97,"frames":300,"path":"out/a.mp4""""))
        assertEquals(ChatMedia("f1", true, "a.mp4"), of(""))      // a Mac from before
    }

    @Test fun whatToFetch() {
        val here = mutableSetOf<Int>()
        fun next(n: Int, dir: Int, fast: Boolean = false) = nextBatch(n, dir, fast, 100, here::contains)
        assertEquals(Batch(50, 6, back = false, now = true), next(50, 1))
        assertEquals(Batch(50, 6, back = true, now = true), next(50, -1))
        assertEquals(Batch(50, 1, back = false, now = true), next(50, 0))
        assertEquals(Batch(98, 2, back = false, now = true), next(98, 1))
        assertEquals(Batch(2, 3, back = true, now = true), next(2, -1))
        here += 50..55
        assertNull(next(50, 1))                          // one step: what came is enough
        assertEquals(Batch(56, 12, back = false, now = false), next(51, 1))
        assertEquals(Batch(56, 12, back = false, now = false), next(50, 1, fast = true))
        assertEquals(Batch(49, 12, back = true, now = false), next(52, -1))
        here += 56..67
        assertNull(next(51, 1, fast = true))
        assertEquals(Batch(68, 12, back = false, now = false), next(58, 1, fast = true))
        here += 70..99                                   // up to what is here already
        assertEquals(Batch(68, 2, back = false, now = false), next(64, 1))
        here += 68..69
        assertNull(next(96, 1))                          // the end
        assertTrue(Batch(9, 4, back = true, now = true).let { it.holds(9) && it.holds(6) && !it.holds(5) && !it.holds(10) })
    }

    @Test fun cacheKeepsToItsSize() {
        val c = FrameCache(100)
        c.put("a", ByteArray(40)); c.put("b", ByteArray(40))
        c["a"]                                           // looked at: b goes first
        c.put("c", ByteArray(40))
        assertEquals(listOf(true, false, true), listOf("a", "b", "c").map(c::has))
        assertEquals(80, c.used)
        c.put("c", ByteArray(10))
        assertEquals(50, c.used)
        c.put("d", ByteArray(500))                       // the one just come stays, whatever its size
        assertEquals(listOf(false, false, true), listOf("a", "c", "d").map(c::has))
        assertEquals(500, c.used)
        assertTrue(FrameCache.forPhone().let { it.used == 0L })
    }

    /** A Mac that takes a moment for each frame; its frames say which they are. */
    private class Mac(val broken: Set<Int> = emptySet()) {
        val asked = mutableListOf<Batch>()
        var running = 0
        fun frames(b: Batch) = flow {
            asked += b
            running++
            try {
                delay(10)
                for (i in 0 until b.count) {
                    val n = if (b.back) b.n - i else b.n + i
                    if (n in broken) error("no")
                    emit(byteArrayOf(n.toByte())); delay(1)
                }
            } finally { running-- }
        }
    }

    private fun feeding(mac: Mac, block: suspend (FrameFeed) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        withTimeout(5000) { block(FrameFeed("v", 100, FrameCache(1000), scope, mac::frames)) }
        scope.cancel()
    }

    @Test fun feedGoesAhead() {
        val mac = Mac()
        feeding(mac) { feed ->
            for (n in 10..40) assertArrayEquals(byteArrayOf(n.toByte()), feed.frame(n, 1, false))
            assertEquals(Batch(10, 6, back = false, now = true), mac.asked[0])
            assertEquals(listOf(16, 28, 40), mac.asked.drop(1).map { it.n })   // once each, in one row
            for (n in 40 downTo 5) assertArrayEquals(byteArrayOf(n.toByte()), feed.frame(n, -1, false))
            assertTrue(mac.asked.takeLast(1).single().let { it.back && it.n < 10 })
            delay(60)
            assertEquals(0, mac.running)
        }
    }

    @Test fun feedLetsGoAndFails() {
        val mac = Mac(broken = setOf(33))
        feeding(mac) { feed ->
            feed.frame(70, 1, true)
            feed.frame(20, 1, false)                      // elsewhere: what was coming is let go
            delay(5)
            assertTrue(mac.running <= 1)
            feed.stop(); delay(5)
            assertEquals(0, mac.running)
            assertNull(feed.frame(33, 0, false))          // it can't be had, and that is said
            assertArrayEquals(byteArrayOf(32), feed.frame(32, 0, false))
        }
    }
}
