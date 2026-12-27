package dev.akbxr.herdsman

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The phone's side of the Mac's held requests, against small servers here. */
class FollowTest {
    // Paparazzi's rule brings Android's classes (org.json) to the JVM.
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6)

    private val asked = CopyOnWriteArrayList<String>()
    private val pool = Executors.newCachedThreadPool()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    /** What a request ("GET /api/chat?…") is answered: JSON, and whether by a Mac that holds requests. */
    private var answer: (String) -> Pair<String, Boolean> = { "{}" to true }

    @Before fun start() {
        pool.execute { runCatching { while (true) server.accept().let { s -> pool.execute { runCatching { s.use(::serve) } } } } }
    }

    @After fun stop() {
        server.close()
        pool.shutdownNow()
    }

    private fun serve(s: Socket) {
        val input = s.getInputStream().bufferedReader()
        while (true) {
            val request = input.readLine()?.substringBeforeLast(' ') ?: return
            var length = 0
            while (true) {
                val h = input.readLine() ?: return
                if (h.isEmpty()) break
                if (h.startsWith("Content-Length:", true)) length = h.substringAfter(':').trim().toInt()
            }
            repeat(length) { input.read() }
            asked += request
            val (json, holds) = answer(request)
            val head = "HTTP/1.1 200 OK\r\nContent-Length: ${json.length}\r\n" + (if (holds) "Herdsman-Waits: 1\r\n" else "") + "\r\n"
            s.getOutputStream().write((head + json).toByteArray())
        }
    }

    private val api get() = Api("http://127.0.0.1:${server.localPort}", "t".repeat(48))

    @Test fun aMacFromBeforeIsAskedAsItUsedToBe() = runBlocking {
        answer = { """{"agent":"tego","source":"/s","version":"5","items":[],"limit":120}""" to false }
        var page: ChatPage? = null
        withTimeoutOrNull(1000) {
            follow(every = { 300 }, onFailure = { throw it }) {
                val a = api.chat("t1", page)
                a.value?.let { page = it }
                a.heard
            }
        }
        // Every 300 ms, not as fast as it answers.
        assertTrue("${asked.size} requests", asked.size in 2..4)
        assertTrue(asked[1], "version=5" in asked[1])
    }

    @Test fun aMacThatHoldsIsAskedOnce() = runBlocking {
        val news = CountDownLatch(1)
        answer = {
            if ("version=1.a" in it) {
                news.await(20, TimeUnit.SECONDS)
                """{"agent":"tego","source":"/s","version":"2.a","limit":120,"delta":{"base":"1.a","skip":0,"count":2,"at":[1]},"items":[{"id":"b","kind":"user","text":"two"}]}""" to true
            } else """{"agent":"tego","source":"/s","version":"1.a","limit":120,"items":[{"id":"a","kind":"user","text":"one"}]}""" to true
        }
        var page: ChatPage? = null
        val following = launch {
            follow(every = { 1 }, onFailure = { throw it }) {
                val a = api.chat("t1", page)
                a.value?.let { page = it }
                if (page!!.items.size == 2) Heard.Enough else a.heard
            }
        }
        delay(1500)
        assertEquals("while nothing is new", 2, asked.size)
        news.countDown()
        withTimeout(3000) { following.join() }
        assertEquals(listOf("one", "two"), page!!.items.map { it.text })
        assertEquals(2, asked.size)
    }

    @Test fun leavingClosesTheConnection() = runBlocking {
        // Raw, to see the socket close.
        val socket = ServerSocket(0)
        val closed = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        pool.execute {
            val s = socket.accept()
            val input = s.getInputStream()
            val buf = ByteArray(4096)
            input.read(buf)
            arrived.countDown()
            runCatching { while (input.read(buf) >= 0) Unit }
            closed.countDown()
        }
        val held = async { Api("http://127.0.0.1:${socket.localPort}", "t".repeat(48)).herd("v") }
        assertTrue(withTimeout(5000) { while (arrived.count > 0) delay(10); true })
        val began = System.nanoTime()
        held.cancel()
        held.join()  // at once, not when the read times out
        assertTrue((System.nanoTime() - began) / 1_000_000 < 1000)
        assertTrue("the Mac still has the connection", closed.await(3, TimeUnit.SECONDS))
        socket.close()
    }

    @Test fun aSendIsNotHeldUp() = runBlocking {
        val news = CountDownLatch(1)
        answer = {
            if (it.startsWith("GET")) news.await(20, TimeUnit.SECONDS)
            """{"unchanged":true,"version":"v"}""" to true
        }
        val a = api
        val held = List(6) { launch { a.herd("v") } }  // more than the five connections kept for a host
        withTimeout(5000) { while (asked.size < 6) delay(10) }
        withTimeout(2000) { a.send("t1", "hello") }
        news.countDown()
        held.forEach { it.join() }
    }

    @Test fun failuresAreTriedLessAndLess() = runBlocking {
        var tries = 0
        val told = ArrayList<Exception>()
        withTimeoutOrNull(3500) {
            follow(every = { 1 }, onFailure = { told += it }) { tries++; throw IOException("no") }
        }
        assertEquals(3, tries)  // at 0, 1 and 3 s
        assertEquals(3, told.size)
    }

    @Test fun oneHeldRequestThatDiedIsNotWorthAWord() = runBlocking {
        var tries = 0
        val told = ArrayList<Exception>()
        follow(every = { 1 }, onFailure = { told += it }) {
            when (++tries) {
                1 -> Heard.News
                2 -> { delay(3100); throw IOException("timeout") }
                else -> Heard.Enough
            }
        }
        assertEquals(3, tries)
        assertTrue(told.isEmpty())
    }

    @Test(expected = CancellationException::class) fun cancelledIsNotAFailure(): Unit = runBlocking {
        follow(every = { 1 }, onFailure = { throw AssertionError(it) }) { throw CancellationException("left") }
    }
}
