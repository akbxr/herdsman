package dev.akbxr.herdsman

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What the last word of the message asks for: commands ("/…") or files ("@…"). */
sealed interface Wanted {
    data class Commands(val query: String) : Wanted
    data class Files(val query: String) : Wanted
}

fun wanted(message: String): Wanted? {
    if (message.startsWith("/") && message.none { it.isWhitespace() }) return Wanted.Commands(message)
    val last = message.substringAfterLast(' ').substringAfterLast('\n')
    if (last.startsWith("@")) return Wanted.Files(last.drop(1))
    return null
}

/** The commands for a "/…" query: names starting with it, then names or help holding it. */
fun matchCommands(all: List<Command>, query: String): List<Command> {
    val q = query.lowercase()
    val starts = all.filter { it.name.lowercase().startsWith(q) }
    // Past the slash: in the name ("/msg" finds "/skill:commit-message"),
    // or, for a word, in what it does.
    val word = q.drop(1)
    val holds = all.filter {
        it !in starts && word.isNotEmpty() &&
            (it.name.lowercase().contains(word) || (word.length >= 4 && it.help.lowercase().contains(word)))
    }
    return (starts + holds).take(30)
}

/** The message with its last word ("@que") replaced by the file. */
fun withFile(message: String, path: String): String {
    val cut = maxOf(message.lastIndexOf(' '), message.lastIndexOf('\n')) + 1
    return message.substring(0, cut) + "@" + path + " "
}

/** The suggestions over the message box: a name and what it is. */
@Composable
fun Suggestions(rows: List<Pair<String, String>>, onPick: (Int) -> Unit, modifier: Modifier = Modifier) {
    LazyColumn(
        modifier
            .fillMaxWidth()
            .heightIn(max = 232.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Ink.pen)
            .border(1.dp, Ink.rule, RoundedCornerShape(18.dp)),
    ) {
        itemsIndexed(rows) { i, (name, help) ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { onPick(i) }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            ) {
                Text(name, style = Type.label.copy(fontFamily = JetBrains, fontSize = 13.sp), color = Ink.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (help.isNotEmpty()) Text(help, style = Type.small, color = Ink.dust, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
