package dev.akbxr.herdsman

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.ScreenOrientation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** The viewer's video page and marking, on a narrow phone (360 dp), upright and turned. */
class ViewerSnapshotTest {
    private val narrow = DeviceConfig.PIXEL_6.copy(screenWidth = 1080, screenHeight = 2340, softButtons = false)
    private val turned = narrow.copy(screenWidth = 2340, screenHeight = 1080, orientation = ScreenOrientation.LANDSCAPE)

    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = narrow.copy(density = com.android.resources.Density.XXHIGH, xdpi = 480, ydpi = 480), theme = "android:Theme.Material.NoActionBar")

    private fun turn() = paparazzi.unsafeUpdateConfig(deviceConfig = turned.copy(density = com.android.resources.Density.XXHIGH, xdpi = 480, ydpi = 480))

    /** Two fighters, the left one's kick [n] frames on. */
    private fun fight(n: Int, w: Int = 1920, h: Int = 1080): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0xFFAFC4D8.toInt(), 0xFFE8D9C0.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null
        p.color = 0xFF6E7F5A.toInt(); c.drawRect(0f, h * 0.8f, w.toFloat(), h.toFloat(), p)
        p.strokeCap = Paint.Cap.ROUND
        fun limb(x: Float, y: Float, angle: Float, long: Float): Offset {
            val to = Offset(x + long * sin(angle), y + long * cos(angle))
            c.drawLine(x, y, to.x, to.y, p)
            return to
        }
        fun fighter(x: Float, color: Int, kick: Float, side: Int) {
            p.color = color; p.strokeWidth = h * 0.055f
            val hip = Offset(x, h * 0.58f)
            limb(hip.x, hip.y, side * -0.25f, h * 0.22f)
            val knee = limb(hip.x, hip.y, side * (0.3f + kick), h * 0.13f)
            limb(knee.x, knee.y, side * kick * 1.4f, h * 0.13f)
            val neck = limb(hip.x, hip.y, Math.PI.toFloat() + side * 0.12f, h * 0.2f)
            limb(neck.x, neck.y, side * 1.2f, h * 0.14f)
            limb(neck.x, neck.y, side * 0.6f, h * 0.14f)
            c.drawCircle(neck.x, neck.y - h * 0.07f, h * 0.05f, p)
        }
        fighter(w * 0.4f, 0xFF8A2F2B.toInt(), 0.25f + n % 40 * 0.03f, 1)
        fighter(w * 0.64f, 0xFF2B4A8A.toInt(), 0f, -1)
        return b
    }

    private val video = ChatMedia("fight", true, "duel_final.mp4", 1920, 1080, 12_000, fps = 60.0, frames = 720, path = "out/duel_final.mp4")
    private val images by lazy {
        object : ChatImages {
            val at = fight(18)
            override fun cached(id: String, px: Int) = at
            override suspend fun load(id: String, px: Int): Bitmap? = awaitCancellation()
        }
    }

    private fun stepper(n: Int, busy: Boolean = false) = Stepper(video.id, images, FrameCache(1000), CoroutineScope(Dispatchers.Unconfined)).apply {
        times = FrameTimes.from(JSONObject("""{"frames":720,"scale":60,"start":0,"runs":[[719,1]]}"""))
        at = n
        if (n >= 0) picture = fight(n)
        coming = busy
    }

    @Composable
    private fun Frame(content: @Composable () -> Unit) = NoShimmer {
        HerdrTheme { Box(Modifier.fillMaxSize().background(Color.Black)) { CompositionLocalProvider(LocalChatImages provides images) { content() } } }
    }

    @Test fun videoPaused() = paparazzi.snapshot { Frame { MediaPages(listOf(video), 0, onMark = {}, stepped = stepper(-1)) {} } }

    @Test fun videoStepped() = paparazzi.snapshot { Frame { MediaPages(listOf(video, video.copy(id = "b")), 0, onMark = {}, stepped = stepper(195)) {} } }

    @Test fun videoSteppedTurned() { turn(); paparazzi.snapshot { Frame { MediaPages(listOf(video), 0, onMark = {}, stepped = stepper(195, busy = true)) {} } } }

    @Test fun picture() = paparazzi.snapshot { Frame { MediaPages(listOf(ChatMedia("sheet", name = "sheet.png", w = 1920, h = 1080)), 0, onMark = {}) {} } }

    /** As fingers draw it: a ring around the kicking foot, an arrow. Screen pixels of a view this large. */
    private fun marked(vw: Float = 1080f, vh: Float = 1900f) = Markup(video, fight(195), markedLine(video, 3_250_000, 195), "Frame 195 of 720  ·  0:03.250").apply {
        look = look.sized(vw, vh)
        fun line(points: List<Offset>) { begin(look.toScreen(points[0]), 13.5f); points.drop(1).forEach { move(look.toScreen(it)) }; end() }
        line((0..40).map { Offset(985f + 120 * sin(it * 0.16f), 680f - 105 * cos(it * 0.16f)) })
        color = Color(0xFFFFD60A)
        line((0..12).map { Offset(1420f - it * 24, 330f + it * 20) })
        line(listOf(Offset(1132f, 500f), Offset(1132f, 570f), Offset(1210f, 566f)))
        color = Color(0xFF40D9FF)
        line(listOf(Offset(700f, 900f)))
    }

    @Test fun marking() { val m = marked(); paparazzi.snapshot { Frame { MarkPage(m, {}) {} } } }

    @Test fun markingZoomed() {
        val m = marked().apply { look = look.moved(look.toScreen(Offset(985f, 680f)), 3.2f, Offset(0f, 0f)) }
        paparazzi.snapshot { Frame { MarkPage(m, {}) {} } }
    }

    @Test fun markingTurned() { turn(); val m = marked(1900f, 1080f); paparazzi.snapshot { Frame { MarkPage(m, {}) {} } } }

    @Test fun markingLeave() { val m = marked().apply { leave {} }; paparazzi.snapshot { Frame { MarkPage(m, {}) {} } } }

    /** What goes to the Mac: the marks in the picture's own pixels, wherever they were drawn from. */
    @Test fun markedPicture() {
        val m = marked()
        val out = paintMarks(m.picture, m.strokes)
        assertEquals(1920 to 1080, out.width to out.height)
        assertEquals(0xFF40D9FF.toInt(), out.getPixel(700, 900))     // a tap's dot
        assertEquals(0xFFFF3B30.toInt(), out.getPixel(985, 575))     // the top of the ring
        assertEquals(m.picture.getPixel(1700, 100), out.getPixel(1700, 100))
        assertEquals(4, m.strokes.size)
        m.clear(); assertTrue(m.strokes.isEmpty())
        m.undo(); assertEquals(4, m.strokes.size)                    // a clear can be taken back
        repeat(9) { m.undo() }
        assertTrue(m.strokes.isEmpty() && !m.canUndo)
        m.begin(Offset(500f, 900f), 13f); m.cut(short = 70f)         // a second finger at once: no mark
        assertTrue(m.strokes.isEmpty() && m.live == null)
        paparazzi.snapshot { Frame { Image(out.asImageBitmap(), null) } }
    }

    @Test fun messageWithMarks() {
        val uri = Uri.parse("file:///x/a.jpg")
        paparazzi.snapshot {
            HerdrTheme {
                Box(Modifier.fillMaxSize().background(Ink.night)) {
                    AgentContent(
                        mode = "chat", chatAvailable = true, terminal = "t12",
                        agent = Agent("t12", "tego", null, State.Idle, "tb1", "1", true, "~"), status = TermStatus(), ctrl = false, problem = null,
                        message = withMarked(markedLine(video, 3_250_000, 195) + "the foot slides here", markedLine(video, 4_100_000, 246)), onMessage = {},
                        attachments = listOf(
                            Attachment(1, uri, "duel_final-frame195-081502.jpg", 412_000, "image/jpeg", thumb = fight(195, 240, 135), path = "/x/a.jpg", progress = 1f),
                            Attachment(2, uri, "duel_final-frame246-081640.jpg", 398_000, "image/jpeg", thumb = fight(20, 240, 135), progress = 0.4f),
                        ),
                        sending = false, refused = false, onBack = {}, onMore = {}, onAttach = {}, onRemove = {}, onSend = {}, onKey = {},
                    ) {}
                }
            }
        }
    }
}
