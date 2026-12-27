package dev.akbxr.herdsman

import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatSyncTest {
    // Paparazzi's rule brings Android's classes (org.json) to the JVM.
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6)

    /**
     * Answers recorded from the server's own test (chatdelta_test.go), of a
     * transcript that grows, is rewound, summarised and left for another, at
     * several limits; each with all the items there were then.
     */
    @Test fun whatTheMacSendsMakesTheWholeChat() {
        val steps = JSONArray(javaClass.getResource("/chat-sync.json")!!.readText())
        var page: ChatPage? = null
        val kinds = HashMap<String, Int>()
        for (i in 0 until steps.length()) {
            val step = steps.getJSONObject(i)
            val reply = step.getJSONObject("reply")
            val kind = when {
                reply.has("delta") -> "delta"
                reply.optBoolean("same") -> "same"
                else -> "whole"
            }
            kinds.merge(kind, 1, Int::plus)
            val had = page
            page = chatPage(had, reply, 12)
            assertNotNull("step $i ($kind)", page)
            val want = ChatLog.from(JSONObject().put("items", step.optJSONArray("want") ?: JSONArray())).items
            assertEquals("step $i ($kind)", want, page!!.items)
            assertEquals(reply.getString("version"), page.version)
            // What a delta doesn't name is the same object, not another like it.
            if (kind == "delta") {
                val old = had!!.items
                val sent = reply.getJSONArray("items").length()
                assertTrue("step $i", page.items.count { n -> old.any { it === n } } >= page.items.size - sent)
            }
        }
        assertTrue("$kinds", kinds.getValue("delta") > 30 && kinds.getValue("whole") > 1 && kinds.getValue("same") > 0)
    }

    private fun whole(version: String, vararg texts: String) = JSONObject().put("version", version).put("agent", "tego").put("source", "/s")
        .put("items", JSONArray(texts.mapIndexed { i, t -> JSONObject().put("id", "e$i").put("kind", "user").put("text", t) }))

    private fun delta(base: String, skip: Int, count: Int, at: List<Int>) =
        JSONObject().put("base", base).put("skip", skip).put("count", count).put("at", JSONArray(at))

    @Test fun nothingNewIsTheSameObjects() {
        val a = chatPage(null, whole("1.a", "one", "two"), 120)!!
        assertSame(a, chatPage(a, JSONObject().put("unchanged", true).put("version", "1.a"), 120))
        // The whole page again (a Mac from before): as before, object for object.
        val b = chatPage(a, whole("1.b", "one", "two"), 120)!!
        assertSame(a.items, b.items)
        assertSame(a.log, b.log)
        val c = chatPage(b, whole("1.c", "one", "three"), 120)!!
        assertSame(a.items[0], c.items[0])
    }

    @Test fun aChangeOfAnotherPageIsRefused() {
        val a = chatPage(null, whole("1.a", "one", "two"), 120)!!
        fun change(d: JSONObject) = whole("2.a", "new").put("delta", d)
        assertNull("no page", chatPage(null, change(delta("1.a", 1, 2, listOf(1))), 120))
        assertNull("another base", chatPage(a, change(delta("0.a", 1, 2, listOf(1))), 120))
        assertNull("items this phone doesn't have", chatPage(a, change(delta("1.a", 5, 3, listOf(2))), 120))
        assertNull("more places than items", chatPage(a, change(delta("1.a", 0, 2, listOf(0, 1))), 120))
        assertNull("same, without a page", chatPage(null, JSONObject().put("same", true).put("version", "x"), 120))
        assertEquals(listOf("two", "new"), chatPage(a, change(delta("1.a", 1, 2, listOf(1))), 120)!!.items.map { it.text })
    }

    @Test fun theMenuComesAlong() {
        val a = chatPage(null, whole("1.a", "one"), 120)!!
        val asks = JSONObject().put("same", true).put("version", "1.b").put("agent", "tego").put("source", "/s")
            .put("status", JSONObject().put("state", "blocked").put("seq", 7))
            .put("prompt", JSONObject().put("question", "Go?").put("options", JSONArray(listOf("Yes", "No"))).put("selected", 0))
        val b = chatPage(a, asks, 120)!!
        assertEquals(listOf("Yes", "No"), b.prompt?.options)
        assertEquals("blocked", b.log.status?.state)
        assertSame(a.items, b.items)
    }

    @Test fun theHerdKeepsWhatIsTheSame() {
        fun herd(state: String) = Herd.from(JSONObject("""{"herdr":{"panes":[
            {"pane_id":"p1","agent_status":"idle"},{"pane_id":"p2","agent_status":"$state"}],"agents":[{"pane_id":"p1","agent":"tego"}]}}"""))
        val a = herd("idle")
        assertSame(a, herd("idle").keeping(a))
        val b = herd("working").keeping(a)
        assertSame(a.agents[0], b.agents[0])
        assertEquals(State.Working, b.agents[1].state)
        assertSame(a.workspaces, b.workspaces)
    }
}
