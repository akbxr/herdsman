package dev.akbxr.herdsman

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolsTest {
    private fun run(vararg names: String) = toolSummary(names.map { ChatTool(it, "", "", false) })

    @Test fun runsInWords() {
        assertEquals("Ran 6 commands", run("bash", "Bash", "shell", "_bash", "exec_command", "bash"))
        assertEquals("Read 1 file, ran 2 commands", run("Read", "bash", "bash"))
        assertEquals("Searched twice, edited 3 files, looked online once", run("grep", "Glob", "edit", "write", "MultiEdit", "web_search"))
        assertEquals("Used 1 tool, updated the todo list, started 1 subagent and more", run("mcp__blender__get_scene", "todo", "todo", "task", "read"))
    }

    @Test fun toolNames() {
        assertEquals("get_scene", toolName("mcp__blender__get_scene"))
        assertEquals("read", toolName("_read"))
        assertEquals("_", toolName("_"))
    }

    @Test fun mediaFromTheMac() {
        val item = JSONObject("""{"kind":"assistant","media":[{"id":"f1","kind":"video","name":"a.mp4","w":1920,"h":1080,"ms":12400},{"id":"t2","kind":"image"}]}""")
        assertEquals(listOf(ChatMedia("f1", true, "a.mp4", 1920, 1080, 12400), ChatMedia("t2")), ChatMedia.listFrom(item))
        // A Mac from before: only your messages' pictures.
        assertEquals(listOf(ChatMedia("b1")), ChatMedia.listFrom(JSONObject("""{"kind":"user","images":["b1"]}""")))
        assertEquals(emptyList<ChatMedia>(), ChatMedia.listFrom(JSONObject("""{"kind":"user"}""")))
    }

    @Test fun heavyVideosPlayLighterFromAfar() {
        fun first(base: String, heavy: Boolean) = Api(base, "k").mediaStreams(ChatMedia("f1", true, heavy = heavy))[0]
        assertEquals("https://x.dev/api/play.m3u8?id=f1", first("https://x.dev/", true).url)
        assertEquals("https://x.dev/api/media?id=f1", first("https://x.dev", false).url)
        assertEquals("http://192.168.1.2:7710/api/media?id=f1", first("http://192.168.1.2:7710", true).url)
        assertEquals(mapOf("Authorization" to "Bearer k"), first("https://x.dev", true).headers)
    }

    @Test fun clocks() {
        assertEquals("0:07", clock(7_200))
        assertEquals("12:30", clock(750_000))
        assertEquals("1:02:03", clock(3_723_000))
    }

    @Test fun shelvesByState() {
        fun a(t: String, s: State, app: String = "tego") = Agent(t, app, null, s, "", "1", false, "")
        val all = listOf(a("t1", State.Idle, "shell"), a("t2", State.Done), a("t3", State.NeedsYou), a("t4", State.Working, "shell"), a("t5", State.Idle))
        assertEquals(
            listOf(Shelf.NeedsYou to listOf("t3"), Shelf.Review to listOf("t2"), Shelf.Working to listOf("t4"), Shelf.Idle to listOf("t5"), Shelf.Shells to listOf("t1")),
            shelves(all).map { (s, l) -> s to l.map { it.terminal } },
        )
    }
}
