package dev.akbxr.herdsman

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * The app's own client against a running server, reading only, skipped unless asked:
 *
 *     HERDSMAN_LIVE_URL=http://127.0.0.1:7799 HERDSMAN_LIVE_TOKEN=… HERDSMAN_LIVE_TERMINAL=herdr:w1:p1 \
 *       ./gradlew :app:testDebugUnitTest --tests '*LiveServerTest'
 */
class LiveServerTest {
    // Paparazzi's rule brings Android's classes (org.json) to the JVM.
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6)

    @Test fun followsAChat() = runBlocking {
        val url = System.getenv("HERDSMAN_LIVE_URL").orEmpty()
        val terminal = System.getenv("HERDSMAN_LIVE_TERMINAL").orEmpty()
        assumeTrue(url.isNotEmpty() && terminal.isNotEmpty())
        val api = Api(url, System.getenv("HERDSMAN_LIVE_TOKEN").orEmpty())
        var page: ChatPage? = null
        var herd: Herd? = null
        val heard = ArrayList<Heard>()
        val herdHeard = ArrayList<Heard>()
        val following = launch {
            launch {
                follow(every = { 900 }, onFailure = { throw it }) {
                    val a = api.chat(terminal, page)
                    a.value?.let { page = it }
                    a.heard.also { heard += it }
                }
            }
            launch {
                var version = ""
                follow(every = { 2000 }, onFailure = { throw it }) {
                    val a = api.herd(version)
                    version = a.version
                    a.value?.let { herd = it.keeping(herd) }
                    a.heard.also { herdHeard += it }
                }
            }
        }
        delay(30_000)
        following.cancel()
        following.join()
        // What came in pieces is what is there.
        var whole = api.chat(terminal, null, hold = false).value!!
        val last = api.chat(terminal, page, hold = false).value ?: page!!
        if (last.version != whole.version) whole = api.chat(terminal, null, hold = false).value!!  // it grew in between
        assertEquals(whole.items, last.items)
        assertEquals(whole.log, last.log)
        println("live: chat ${heard.groupingBy { it }.eachCount()}, herd ${herdHeard.groupingBy { it }.eachCount()}, ${last.items.size} items, ${herd!!.agents.size} terminals")
    }
}
