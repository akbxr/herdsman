package dev.akbxr.herdsman

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What a tool does, whichever agent's it is: its name in the chat, and a run of them in words. */
enum class ToolKind(val label: String, val icon: ImageVector, private val did: String, private val one: String, private val many: String) {
    Shell("Shell", Glyph.Shell, "ran", "1 command", "commands"),
    Read("Read", Glyph.File, "read", "1 file", "files"),
    Search("Search", Glyph.Search, "searched", "once", "times"),
    Edit("Edit", Glyph.Edit, "edited", "1 file", "files"),
    Web("Web", Glyph.Web, "looked online", "once", "times"),
    Agent("Agent", Glyph.Agent, "started", "1 subagent", "subagents"),
    Todo("Todo", Glyph.Todo, "updated the todo list", "", ""),
    Other("", Glyph.Tool, "used", "1 tool", "tools");

    fun said(n: Int) = when {
        this == Todo -> did
        n == 1 -> "$did $one"
        this == Search && n == 2 || this == Web && n == 2 -> "$did twice"
        else -> "$did $n $many"
    }
}

/** A tool's own name: "mcp__blender__get_scene" is "get_scene", "_read" is "read". */
fun toolName(raw: String): String = raw.substringAfterLast("__").trimStart('_').ifEmpty { raw }

fun toolKind(raw: String): ToolKind = when (toolName(raw).lowercase()) {
    "bash", "shell", "exec", "exec_command", "local_shell", "powershell", "bash_output", "bashoutput", "write_stdin" -> ToolKind.Shell
    "read", "view", "view_image", "notebookread", "read_file" -> ToolKind.Read
    "grep", "glob", "search", "find", "ls", "list_dir", "tool_search", "toolsearch" -> ToolKind.Search
    "edit", "write", "multiedit", "apply_patch", "notebookedit", "str_replace", "write_file" -> ToolKind.Edit
    "web_search", "websearch", "webfetch", "web_fetch", "fetch" -> ToolKind.Web
    "task", "agent", "spawn_agent" -> ToolKind.Agent
    "todo", "todowrite", "update_plan" -> ToolKind.Todo
    else -> ToolKind.Other
}

/** "Read 3 files, ran 2 commands": a run of calls in words, in the order they began. */
fun toolSummary(tools: List<ChatTool>): String {
    val kinds = tools.groupingBy { toolKind(it.name) }.eachCount().entries.toList()
    val said = kinds.take(3).joinToString(", ") { (k, n) -> k.said(n) }
    return (said + if (kinds.size > 3) " and more" else "").replaceFirstChar { it.uppercase() }
}

/** A call's detail on one line: a long command by its beginning. */
private fun oneLine(s: String) = s.replace(Regex("\\s*\\n\\s*"), " ").trim()

/**
 * A run of tool calls, folded to one line that says what they did; tap to
 * see each, tap one to see all of it and its result. A failed one shows its
 * result without asking.
 */
@Composable
fun ToolRun(tools: List<ChatTool>, running: Boolean = false, marks: Marks? = null, startOpen: Boolean = false) {
    var unfolded by rememberSaveable { mutableStateOf(startOpen) }
    val open = unfolded || marks != null  // a match of the search in it: shown
    val failed = tools.count { it.error }
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(if (open) Ink.pen else Ink.well)
                .clickable(role = Role.Button, onClickLabel = if (open) "Fold the tool calls" else "Show the tool calls") { unfolded = !unfolded }
                .heightIn(min = 42.dp)
                .padding(start = 12.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val single = tools.singleOrNull()
            if (running) {
                // What runs now, in the light that says it's still going.
                val now = tools.last()
                Icon(toolKind(now.name).icon, contentDescription = null, tint = Ink.blue, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(10.dp))
                ShimmerText("${named(now)}  ${oneLine(now.detail)}".trim(), Type.small.copy(fontSize = 14.sp), base = Ink.blue, light = Ink.text, modifier = Modifier.weight(1f))
                if (tools.size > 1) Text("${tools.size}", style = Type.small, color = Ink.dust, modifier = Modifier.padding(start = 8.dp))
            } else if (single != null && !open) {
                ToolLine(single, Modifier.weight(1f))
            } else {
                Icon(Glyph.Right, contentDescription = null, tint = Ink.dust, modifier = Modifier.size(16.dp).rotate(if (open) 90f else 0f))
                Spacer(Modifier.width(10.dp))
                Text(toolSummary(tools), style = Type.small.copy(fontSize = 14.sp), color = if (open) Ink.text else Ink.dust, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            if (failed > 0) Text(if (tools.size == 1) "failed" else "$failed failed", style = Type.small, color = Ink.red, modifier = Modifier.padding(start = 10.dp))
        }
        if (open) {
            var occ = 0  // the matches before this call, among the item's
            Column(Modifier.padding(top = 2.dp)) {
                tools.forEachIndexed { i, t ->
                    val (detail, nd) = marked(AnnotatedString(t.detail), marks, occ)
                    val (result, nr) = marked(AnnotatedString(t.result), marks, occ + nd)
                    val here = marks != null && marks.current in occ until occ + nd + nr
                    occ += nd + nr
                    key(i) { ToolCall(t, detail, result, whole = marks != null, modifier = revealIf(here, marks?.current ?: 0)) }
                }
            }
        }
    }
}

private fun named(t: ChatTool) = toolKind(t.name).label.ifEmpty { toolName(t.name) }

/** "▣ Shell  npm run typecheck": one call on one line. */
@Composable
private fun ToolLine(t: ChatTool, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(toolKind(t.name).icon, contentDescription = null, tint = if (t.error) Ink.red else Ink.dust, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(10.dp))
        Text(named(t), style = Type.small.copy(fontSize = 14.sp), color = if (t.error) Ink.red else Ink.dust, maxLines = 1)
        Spacer(Modifier.width(8.dp))
        Text(oneLine(t.detail), style = mono, color = Ink.dust, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

private val mono = Type.small.copy(fontFamily = JetBrains, fontSize = 12.sp, lineHeight = 17.sp)

@Composable
private fun ToolCall(t: ChatTool, detail: AnnotatedString, result: AnnotatedString, whole: Boolean, modifier: Modifier) {
    var opened by rememberSaveable { mutableStateOf(false) }
    val all = opened || whole
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClickLabel = if (all) "Show less" else "Show the whole call and its result") { opened = !opened }
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        if (all && detail.isNotEmpty()) {
            ToolLine(t.copy(detail = ""))
            Text(detail, style = mono, color = Ink.text, modifier = Modifier.padding(start = 26.dp, top = 4.dp))
        } else ToolLine(t)
        if (result.isNotEmpty() && (all || t.error)) Text(
            result, style = mono.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
            color = if (t.error) Ink.red.copy(alpha = 0.9f) else Ink.dust,
            maxLines = if (all) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 26.dp, top = 4.dp),
        )
    }
}
