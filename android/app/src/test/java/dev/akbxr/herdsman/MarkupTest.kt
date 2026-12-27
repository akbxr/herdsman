package dev.akbxr.herdsman

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class MarkupTest {
    private fun near(a: Offset, b: Offset) = assertTrue("$a isn't $b", (a - b).getDistance() < 0.01f)

    @Test fun marksStayInPlace() {
        val whole = Look(1920f, 1080f).sized(1080f, 1800f)
        assertEquals(0.5625f, whole.scale, 0f)
        near(Offset(960f, 540f), whole.toPicture(Offset(540f, 900f)))
        near(Offset(0f, 0f), whole.toPicture(Offset(0f, 900f - 303.75f)))

        // Zoomed around two fingers: what was under them stays there.
        val fingers = Offset(300f, 1000f)
        val foot = whole.toPicture(fingers)
        val near = whole.moved(fingers, 4f, Offset.Zero)
        assertEquals(4f, near.zoom, 0f)
        near(fingers, near.toScreen(foot))
        near(foot, near.toPicture(near.toScreen(foot)))
        // Moved with them.
        near(fingers + Offset(30f, 0f), near.moved(fingers, 1f, Offset(30f, 0f)).toScreen(foot))

        // Turned: the same place in the picture, at the same zoom, in the middle still.
        val turned = near.sized(1800f, 1000f)
        assertEquals(near.zoom, turned.zoom, 0f)
        near(foot, turned.toPicture(turned.toScreen(foot)))
        near(Offset(near.cx, near.cy), Offset(turned.cx, turned.cy))

        // Not smaller than whole, nor past its edges; whole, it is in the middle.
        val small = near.moved(fingers, 0.01f, Offset(500f, 500f))
        assertEquals(whole, small)
        val edge = near.moved(fingers, 1f, Offset(99_999f, 0f))
        near(Offset(0f, 900f), edge.toScreen(Offset(0f, edge.cy)))
        assertEquals(10f, near.moved(fingers, 50f, Offset.Zero).zoom, 0f)
    }

    @Test fun theLine() {
        val video = ChatMedia("f1", true, "final.mp4", 1920, 1080, 12_000, fps = 60.0, frames = 720)
        assertEquals("final.mp4 at 0:03.250 (frame 195 of 720): ", markedLine(video, 3_250_000, 195))
        assertEquals("out/final.mp4 at 0:03.250 (frame 195 of 720): ", markedLine(video.copy(path = "out/final.mp4"), 3_250_000, 195))
        assertEquals("clip.webm at 0:01.500: ", markedLine(ChatMedia("f2", true, "clip.webm"), 1_500_000))
        assertEquals("sheet.png: ", markedLine(ChatMedia("f3", name = "sheet.png")))
        assertEquals("Picture: ", markedLine(ChatMedia("b1")))

        assertEquals("sheet.png: ", withMarked("", "sheet.png: "))
        assertEquals("sheet.png: ", withMarked(" \n", "sheet.png: "))
        val first = withMarked("the finisher", "a.mp4 at 0:01.000: ")
        assertEquals("the finisher\na.mp4 at 0:01.000: ", first)
        assertEquals("the finisher\na.mp4 at 0:01.000: the foot slides\na.mp4 at 0:02.000: ", withMarked(first + "the foot slides ", "a.mp4 at 0:02.000: "))
    }

    @Test fun theFile() {
        val now = Date()
        assertTrue(markedName("final.mp4", 195, now).matches(Regex("final-frame195-\\d{6}\\.jpg")))
        assertTrue(markedName("", null, now).matches(Regex("picture-marked-\\d{6}\\.jpg")))
        assertEquals(1920 to 1080, markedSize(1920, 1080))
        assertEquals(2048 to 1152, markedSize(3840, 2160))
        assertEquals(1152 to 2048, markedSize(2160, 3840))
        assertEquals(2048 to 1, markedSize(9000, 2))
    }

    @Test fun speeds() {
        assertEquals(listOf("1x", "0.5x", "0.25x", "1x"), generateSequence(1f, ::nextSpeed).take(4).map(::speedName).toList())
    }
}
