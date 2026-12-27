package dev.akbxr.herdsman

import org.json.JSONObject

/**
 * The chat as this phone has it: the last answer's [log] (without its items),
 * all its [items], and the [prompt] of an agent that waits. [version]: what
 * the Mac calls exactly this; it answers with what changed since.
 *
 * What didn't change stays the same object, from one page to the next: what
 * draws it has nothing to do.
 */
class ChatPage(val version: String, val log: ChatLog, val items: List<ChatItem>, val prompt: Prompt?)

/**
 * The page an answer [o] makes of the one [had]. Null: it changes a page this
 * phone doesn't have, so the whole one has to be asked for.
 */
fun chatPage(had: ChatPage?, o: JSONObject, limit: Int): ChatPage? {
    if (o.optBoolean("unchanged")) return had?.takeIf { it.version == o.optString("version") }
    val log = ChatLog.from(o, limit)
    val delta = o.optJSONObject("delta")
    val items = when {
        log.items == null -> had?.items ?: return null  // the same as before
        delta == null -> kept(had?.items, log.items)
        else -> withChanges(had ?: return null, delta, log.items) ?: return null
    }
    val rest = log.copy(items = null, version = "", work = if (log.work == had?.log?.work) had?.log?.work else log.work)
    val prompt = o.optJSONObject("prompt")?.let(Prompt::from)?.takeIf { it.options.size >= 2 }
    return ChatPage(
        version = o.optString("version"),
        log = if (rest == had?.log) had.log else rest,
        items = items,
        prompt = if (prompt == had?.prompt) had?.prompt else prompt,
    )
}

/**
 * The items [had] with the changes of a delta (server/chatdelta.go): there are
 * now "count" of them, the ones "at" these places are [changed], and any
 * other is the one "skip" further on in what the phone had.
 */
private fun withChanges(had: ChatPage, delta: JSONObject, changed: List<ChatItem>): List<ChatItem>? {
    if (delta.optString("base") != had.version) return null
    val at = delta.optJSONArray("at") ?: return null
    val skip = delta.optInt("skip")
    val count = delta.optInt("count")
    if (at.length() != changed.size) return null
    if (changed.isEmpty() && skip == 0 && count == had.items.size) return had.items
    val out = ArrayList<ChatItem>(count)
    var next = 0
    for (i in 0 until count) {
        out += if (next < changed.size && at.getInt(next) == i) changed[next++]
        else had.items.getOrNull(i + skip) ?: return null
    }
    return if (next == changed.size) out else null
}

/** [items], with the objects of [had] for those that are still the same; [had] itself when all are. */
private fun kept(had: List<ChatItem>?, items: List<ChatItem>): List<ChatItem> {
    if (had.isNullOrEmpty()) return items
    if (had == items) return had
    val old = had.associateBy { it.id }
    return items.map { i -> old[i.id]?.takeIf { it == i } ?: i }
}

/** This herd, with the parts of [had] that are still the same; [had] itself when all is. */
fun Herd.keeping(had: Herd?): Herd {
    if (had == null) return this
    if (this == had) return had
    val old = had.agents.associateBy { it.terminal }
    return copy(
        agents = if (agents == had.agents) had.agents else agents.map { a -> old[a.terminal]?.takeIf { it == a } ?: a },
        tabs = if (tabs == had.tabs) had.tabs else tabs,
        machines = if (machines == had.machines) had.machines else machines,
        workspaces = if (workspaces == had.workspaces) had.workspaces else workspaces,
    )
}
