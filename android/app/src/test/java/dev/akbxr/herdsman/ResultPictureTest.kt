package dev.akbxr.herdsman

import android.graphics.Bitmap
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Which picture a finished agent's notification shows, and what asking for it takes. */
class ResultPictureTest {
    // Paparazzi's rule brings Android's classes (org.json, pictures) to the JVM.
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6)

    // The choice.

    private fun media(vararg ids: String) = ids.map { ChatMedia(it, video = it.endsWith(".mp4"), name = it) }
    private fun you(text: String = "Render it again", vararg m: String) = ChatItem("user", text, media = media(*m))
    private fun answer(vararg m: String, text: String = "Here it is.") = ChatItem("assistant", text, media = media(*m))
    private fun tools(vararg m: String) = ChatItem("tools", tools = listOf(ChatTool("read", "", "", false)), media = media(*m))
    private val note = ChatItem("note", "The conversation was compacted.")
    private fun pick(vararg items: ChatItem) = resultOf(items.toList())?.id

    @Test fun theLastOneTheAnswerNames() = assertEquals("b.png", pick(you(), tools("x.png"), answer("a.png", "b.png")))

    @Test fun aVideoToo() {
        val m = resultOf(listOf(you(), answer("still.png", "kick.mp4")))
        assertEquals("kick.mp4", m?.id)
        assertEquals(true, m?.video)
    }

    @Test fun anAnswerGoesBeforeWhatAToolLookedAt() {
        assertEquals("a.png", pick(you(), answer("a.png"), tools("later.png")))
        assertEquals("a.png", pick(you(), answer("a.png"), tools("later.png"), answer(text = "Done.")))
    }

    @Test fun theLatestAnswerWithOne() = assertEquals("new.png", pick(you(), answer("old.png"), tools(), answer("new.png"), tools(), answer(text = "Done.")))

    @Test fun elseTheLastAToolLookedAt() = assertEquals("3.png", pick(you(), tools("1.png"), answer(text = "Better."), tools("2.png", "3.png"), tools(), answer(text = "Done.")))

    @Test fun neverOneOfAnEarlierTurn() {
        assertNull(pick(you(), tools("old.png"), answer("old.mp4"), you("Now the tests"), tools(), answer(text = "They pass.")))
        assertNull(pick(you(), answer("old.png"), you("Thanks")))
    }

    @Test fun notOneYouSent() = assertNull(pick(you("Like this", "yours.png"), answer(text = "I see.")))

    @Test fun afterTheLastOfYourMessages() {
        assertNull(pick(you(), answer("old.png"), you("Wait"), you("And this"), answer(text = "Yes.")))
        assertEquals("new.png", pick(you(), answer("old.png"), you("Wait"), you("And this"), answer("new.png")))
    }

    @Test fun anAnswerThatIsOnlyAPicture() = assertEquals("only.png", pick(you(), tools("x.png"), answer("only.png", text = "")))

    @Test fun aCompactionDoesNotEndTheTurn() {
        assertEquals("a.png", pick(you(), answer("a.png"), note, tools(), answer(text = "Done.")))
        assertNull(pick(you(), answer("old.png"), you(), note, answer(text = "Done.")))
    }

    @Test fun aTurnLongerThanWhatWasAskedFor() = assertEquals("a.png", pick(tools(), answer("a.png"), tools(), answer(text = "Done.")))

    @Test fun nothingToShow() {
        assertNull(pick())
        assertNull(pick(you()))
        assertNull(pick(you(), tools(), answer(text = "Done.")))
    }

    // The asking, against a small server here.

    private val asked = CopyOnWriteArrayList<String>()
    private val pool = Executors.newCachedThreadPool()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private var chats: List<String> = emptyList()  // what each look finds, in order
    private var holds = true
    private var image: ByteArray? = null           // null: gone, or changed since

    @Before fun start() {
        pool.execute { runCatching { while (true) server.accept().let { s -> pool.execute { runCatching { s.use(::serve) } } } } }
    }

    @After fun stop() {
        server.close()
        pool.shutdownNow()
    }

    private fun serve(s: Socket) {
        val input = s.getInputStream().bufferedReader()
        val request = input.readLine().substringBeforeLast(' ')
        while (input.readLine().isNotEmpty()) Unit
        asked += request
        val body = if ("/api/image" in request) image else chats[asked.count { "/api/chat" in it } - 1].toByteArray()
        val head = "HTTP/1.1 ${if (body == null) "404 Not Found" else "200 OK"}\r\nContent-Length: ${body?.size ?: 0}\r\nConnection: close\r\n" +
            (if (holds) "Herdsman-Waits: 1\r\n" else "") + "\r\n"
        s.getOutputStream().run { write(head.toByteArray()); body?.let(::write); flush() }
    }

    private fun page(version: String, vararg items: String) =
        """{"agent":"tego","source":"/s","version":"$version","limit":12,"items":[${items.joinToString(",")}]}"""
    private val yours = """{"id":"1","kind":"user","text":"Render it"}"""
    private val looked = """{"id":"2","kind":"tools","tools":[],"media":[{"id":"draft","kind":"image","name":"draft.png"}]}"""
    private val done = """{"id":"3","kind":"assistant","text":"Here.","media":[{"id":"final","kind":"video","name":"final.mp4"}]}"""
    private val words = """{"id":"3","kind":"assistant","text":"Done."}"""

    private fun png(w: Int, h: Int): ByteArray {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (x in 0 until w) for (y in 0 until h) b.setPixel(x, y, 0xFF000000.toInt() or (x * 7919 xor y * 104729))
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun look() = runBlocking {
        val api = Api("http://127.0.0.1:${server.localPort}", "t".repeat(48))
        withTimeoutOrNull(10_000) { runCatching { api.resultPicture("t1") }.getOrNull() }
    }

    @Test fun twoRequestsWhenTheAnswerIsThere() {
        chats = listOf(page("1", yours, looked, done))
        image = png(80, 45)
        val p = look()
        assertEquals("final", p?.media?.id)
        assertEquals(80 to 45, p?.bitmap?.run { width to height })
        assertEquals(listOf("GET /api/chat?terminal=t1&limit=12&wait=0&version=", "GET /api/image?id=final&w=800"), asked)
    }

    @Test fun oneMoreLookWhenTheAnswerIsNotWrittenYet() {
        chats = listOf(page("1", yours, looked), page("2", yours, looked, done))
        image = png(80, 45)
        assertEquals("final", look()?.media?.id)
        assertEquals("GET /api/chat?terminal=t1&limit=12&wait=2&version=1", asked[1])
        assertEquals(3, asked.size)
    }

    @Test fun andNoThirdOne() {
        chats = listOf(page("1", yours, looked), """{"unchanged":true,"version":"1"}""")
        image = png(80, 45)
        assertEquals("draft", look()?.media?.id)
        assertEquals(3, asked.size)
    }

    @Test fun aMacFromBeforeIsAskedLater() {
        holds = false
        chats = listOf(page("1", yours), page("2", yours, done))
        image = png(80, 45)
        val began = System.nanoTime()
        assertEquals("final", look()?.media?.id)
        assertTrue((System.nanoTime() - began) / 1_000_000 >= 2000)
    }

    @Test fun noPictureNoRequestForOne() {
        chats = listOf(page("1", yours, words))
        assertNull(look())
        assertEquals(1, asked.size)
    }

    @Test fun aPictureThatIsGone() {
        chats = listOf(page("1", yours, done))
        assertNull(look())
        assertEquals(2, asked.size)
    }

    @Test fun aPictureStillBeingWritten() {
        chats = listOf(page("1", yours, done))
        val whole = png(120, 90)
        image = whole.copyOf(whole.size / 2)
        assertNull(look())
        image = "not a picture".toByteArray()
        chats = chats + chats
        assertNull(look())
    }

    @Test fun aPictureTooHeavyIsLeftThere() {
        chats = listOf(page("1", yours, done))
        image = png(20, 20) + ByteArray(2_000_001)
        assertNull(look())
    }

    // What the notification gets.

    @Test fun atMostAsManyPixelsAsAskedFor() {
        assertEquals(100 to 50, decodeWhole(png(200, 100), 100)?.run { width to height })
        assertEquals(40 to 20, decodeWhole(png(40, 20), 100)?.run { width to height })
        assertNotNull(decodeWhole(png(300, 1), 100))
    }

    @Test fun aTallPictureIsShownWhole() {
        val wide = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
        assertSame(wide, uncut(wide))
        val tall = Bitmap.createBitmap(40, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF336699.toInt()) }
        val b = uncut(tall)
        assertEquals(160 to 80, b.width to b.height)
        assertEquals(0, b.getPixel(59, 40))
        assertEquals(0xFF336699.toInt(), b.getPixel(60, 0))
        assertEquals(0xFF336699.toInt(), b.getPixel(99, 79))
        assertEquals(0, b.getPixel(100, 40))
    }
}
