package dev.akbxr.herdsman

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BeatTest {
    /** The times at which it draws from [from] on, for [ms]. */
    private fun pictures(from: Long, ms: Long) = generateSequence(Beat.next(from)) { Beat.next(it) }.takeWhile { it < from + ms }.toList()

    @Test
    fun `it draws a few pictures a second, not every frame`() {
        val perSecond = pictures(0, 60_000).size / 60f
        assertTrue("$perSecond a second", perSecond <= 5f)
    }

    @Test
    fun `it moves on, then rests until the next beat`() {
        val beat = pictures(0, Beat.ROUND)
        assertEquals((Beat.STEP..Beat.MOVE step Beat.STEP).toList(), beat)
        assertEquals(beat.map { Beat.at(it) }.dropLast(1), beat.map { Beat.at(it) }.dropLast(1).sorted())
        assertEquals(0f, Beat.at(beat.last()))                        // the last picture is the one at rest
        assertEquals(Beat.ROUND + Beat.STEP, Beat.next(beat.last()))  // and stays until the next beat moves
    }

    @Test
    fun `a late step goes on with the clock and draws nothing twice`() {
        assertEquals(Beat.at(300), Beat.at(337))
        assertEquals(400, Beat.next(337))
    }
}
