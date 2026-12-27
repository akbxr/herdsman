package dev.akbxr.herdsman
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.provider.Settings
import android.os.Build
import android.content.Intent
import android.Manifest

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Checks a pairing by asking the Mac its name with the token. */
suspend fun confirmPairing(info: PairInfo): PairInfo {
    // The QR code lists every way to the Mac: pair over the best that answers
    // here (Tailscale may be off on this phone, the tunnel works anywhere).
    val at = (if (info.routes.size > 1) Routes.probeAll(info.routes, info.token) else null) ?: info.address
    return info.copy(address = at, host = Api(at, info.token).ping())
}

/**
 * Pairing: scan the QR code `herdsman pair` shows on the Mac, or type
 * its address and six-digit code. A herdsman:// link opened from
 * elsewhere (another scanner app) arrives as [incoming].
 */
@Composable
fun ConnectScreen(
    initialAddress: String,
    incoming: String?,
    onIncomingUsed: () -> Unit,
    onPaired: (PairInfo) -> Unit,
    onKeepCurrent: (() -> Unit)? = null,  // already paired: back without changing
) {
    var address by remember { mutableStateOf(initialAddress.removePrefix("http://")) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf<String?>(null) }   // what it is doing, or null
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun pairWith(link: String) {
        val info = PairFlow.parseLink(link)
        if (info == null) {
            problem = "That QR code isn't from herdsman. Run herdsman pair on your Mac and scan the code it shows."
            return
        }
        busy = "Pairing…"
        problem = null
        scope.launch {
            runCatching { confirmPairing(info) }
                .onSuccess { onPaired(it); onIncomingUsed() }
                .onFailure { problem = it.advice() }
            busy = null
        }
    }

    fun pairWithCode() {
        if (busy != null || code.length != 6 || address.isBlank()) return
        busy = "Pairing…"
        problem = null
        scope.launch {
            runCatching { confirmPairing(PairFlow.redeem(PairFlow.normalizeAddress(address), code)) }
                .onSuccess { onPaired(it); onIncomingUsed() }
                .onFailure { problem = it.advice(); code = "" }  // a used or wrong code won't work again
            busy = null
        }
    }

    // A link opened from outside the app (another scanner): pair with it.
    LaunchedEffect(incoming) {
        incoming?.let(::pairWith)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp),
    ) {
        EarTag(Agent("t1", "", null, State.Idle, "", "", false, ""), width = 46.dp)
        Spacer(Modifier.height(28.dp))
        Text("Pair with your Mac", style = Type.headline, color = Ink.text)
        Spacer(Modifier.height(10.dp))
        Text(
            buildAnnotatedString {
                append("On your Mac, run ")
                withStyle(SpanStyle(fontFamily = JetBrains, color = Ink.text)) { append("herdsman pair") }
                append(". It shows a QR code.")
            },
            style = Type.body, color = Ink.dust,
        )
        Spacer(Modifier.height(24.dp))
        PrimaryButton(busy ?: "Scan the code", enabled = busy == null, modifier = Modifier.fillMaxWidth()) {
            problem = null
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(context, options).startScan()
                .addOnSuccessListener { barcode -> barcode.rawValue?.let(::pairWith) }
                .addOnFailureListener {
                    problem = "The scanner didn't open. It needs Google Play services; type the code below instead."
                }
        }
        problem?.let { Spacer(Modifier.height(16.dp)); Notice(it) }

        Spacer(Modifier.height(36.dp))
        Text("No camera? Type what the Mac shows under the QR code.", style = Type.small, color = Ink.dust)
        Spacer(Modifier.height(14.dp))
        Field("Address", address, { address = it.trim() }, "100.101.102.103:7710", keyboard = KeyboardType.Uri)
        Spacer(Modifier.height(16.dp))
        Field(
            "Code", code,
            { typed ->
                val digits = typed.filter(Char::isDigit).take(6)
                val completed = digits.length == 6 && code.length < 6
                code = digits
                if (completed) pairWithCode()  // the sixth digit pairs: the keyboard hides the button
            },
            "000 000",
            keyboard = KeyboardType.NumberPassword,
            style = Type.headline.copy(fontSize = 22.sp, letterSpacing = 2.sp),
            transformation = SixDigits,
            onDone = ::pairWithCode,
        )
        Spacer(Modifier.height(16.dp))
        QuietButton(
            busy ?: "Pair with the code",
            color = if (busy == null && code.length == 6 && address.isNotBlank()) Ink.text else Ink.dust,
            modifier = Modifier.fillMaxWidth(),
            onClick = ::pairWithCode,
        )
        onKeepCurrent?.let {
            Spacer(Modifier.height(8.dp))
            QuietButton("Keep the Mac I'm paired with", modifier = Modifier.fillMaxWidth(), onClick = it)
        }
    }
}

/** Shows six digits as "123 456" while keeping the value plain digits. */
private object SixDigits : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val s = text.text
        val shown = if (s.length > 3) s.substring(0, 3) + " " + s.substring(3) else s
        return TransformedText(AnnotatedString(shown), object : OffsetMapping {
            override fun originalToTransformed(offset: Int) = if (offset > 3) offset + 1 else offset
            override fun transformedToOriginal(offset: Int) = if (offset > 3) offset - 1 else offset.coerceAtMost(s.length)
        })
    }
}

/** A part of the herd by state: what its heading says, and which terminals it holds. */
internal enum class Shelf(val label: String, val icon: ImageVector, val color: Color) {
    NeedsYou("Needs you", Glyph.NeedsYou, Ink.yellow),
    Review("Ready to review", Glyph.Done, Ink.mint),
    Working("Working", Glyph.Working, Ink.blue),
    Idle("Idle", Glyph.Idle, Ink.dust),
    Shells("Shells", Glyph.Shell, Ink.dust);

    companion object {
        fun of(a: Agent) = when (a.state) {
            State.NeedsYou -> NeedsYou
            State.Done -> Review
            State.Working -> Working
            State.Idle -> if (a.isShell) Shells else Idle
        }
    }
}

/** The herd on its shelves, the empty ones left out. */
internal fun shelves(agents: List<Agent>): List<Pair<Shelf, List<Agent>>> =
    Shelf.entries.map { s -> s to agents.filter { Shelf.of(it) == s } }.filter { it.second.isNotEmpty() }

/** "2 need you · 1 working": the herd in a line, what needs you in yellow. */
private fun summary(herd: Herd?): AnnotatedString = buildAnnotatedString {
    val agents = herd?.agents.orEmpty()
    val needs = agents.count { it.state == State.NeedsYou }
    val done = agents.count { it.state == State.Done }
    val working = agents.count { it.state == State.Working }
    val rest = listOfNotNull(if (done > 0) "$done to review" else null, if (working > 0) "$working working" else null)
    when {
        herd == null -> append("Looking for the herd…")
        agents.isEmpty() -> append("No terminals open")
        needs == 0 && rest.isEmpty() -> append("All quiet")
        else -> {
            if (needs > 0) withStyle(SpanStyle(color = Ink.yellow)) { append(if (needs == 1) "1 needs you" else "$needs need you") }
            if (needs > 0 && rest.isNotEmpty()) append(" · ")
            append(rest.joinToString(" · "))
        }
    }
}

@Composable
fun HerdScreen(
    host: String,
    herd: Herd?,
    problem: String?,
    onOpen: (Agent) -> Unit,
    onPairAgain: () -> Unit,
    problemAction: Pair<String, () -> Unit>? = null,  // e.g. Open Tailscale
    onNew: () -> Unit = {},  // New: a task (an agent on something) or a tab
    onNewTask: () -> Unit = {},
    onActions: (Agent) -> Unit = {},  // ⋮ or long press: pin, split, zoom, rename, close
    notifications: @Composable () -> Unit = {},
    notifyOn: Boolean = false,
    onNotifyMenu: () -> Unit = {},  // the bell: turn off, background setting
    onMachines: () -> Unit = {},  // the machines sheet: add, reconnect, remove
    onScreen: () -> Unit = {},  // the picture of the Mac's window
    search: String? = null,  // open with the search showing these words (snapshots)
    pins: List<String> = emptyList(),  // pinned agents and tabs ([Pins]): on top, in their order
    byPlace: Boolean = false,  // grouped by machine and window, not by state
    onByPlace: (Boolean) -> Unit = {},
) {
    // Search: a field under the header; while it holds words, one flat list of what matches.
    var searching by rememberSaveable { mutableStateOf(search != null) }
    var query by rememberSaveable { mutableStateOf(search.orEmpty()) }
    if (searching) BackHandler { searching = false; query = "" }
    var folded by rememberSaveable { mutableStateOf(emptyList<String>()) }  // the shelves closed
    var groupMenu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    val all = herd?.agents.orEmpty().sortedWith(compareBy({ Shelf.of(it) }, { it.tabName }))
    val filtering = searching && query.isNotBlank()
    // Pinned: their own section on top, out of their shelf.
    val (pinned, rest) = splitPinned(all, pins)
    val groups = herd?.let { machineGroups(it, rest.filter { a -> !a.cli }) }.orEmpty()

    if (groupMenu) ActionSheet(
        title = "Group the terminals", onDismiss = { groupMenu = false },
        actions = listOf(
            SheetAction("By state" + if (!byPlace) "  ✓" else "", "What needs you first, then what is ready, working and idle") { groupMenu = false; onByPlace(false) },
            SheetAction("By place" + if (byPlace) "  ✓" else "", "By machine and window, as they are on the Mac") { groupMenu = false; onByPlace(true) },
        ),
    )
    if (moreMenu) ActionSheet(
        title = host.removeSuffix(".local").ifBlank { "Your Mac" }, subtitle = herd?.layout?.ifBlank { null }?.let { "Layout $it" },
        onDismiss = { moreMenu = false },
        actions = listOfNotNull(
            if (herd?.app != false) SheetAction("Machines", "Add a machine Herdr runs terminals on over ssh, or manage them") { moreMenu = false; onMachines() } else null,
            SheetAction("Pair again", "With this Mac or another: scan its code") { moreMenu = false; onPairAgain() },
        ),
    )

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = if (searching) 24.dp else 108.dp)) {
            item(key = "head") {
                Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 14.dp, bottom = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                host.removeSuffix(".local").ifBlank { "Your Mac" }, style = Type.headline.copy(fontSize = 21.sp, lineHeight = 27.sp), color = Ink.text,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(summary(herd), style = Type.small.copy(fontSize = 13.5.sp), color = Ink.dust, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        val tools = listOfNotNull(
                            if (all.isNotEmpty()) Triple(Glyph.Group, "Group the terminals") { groupMenu = true } else null,
                            if (groups.isNotEmpty()) Triple(Glyph.Machines, "Machines", onMachines) else null,
                            if (notifyOn) Triple(Glyph.Bell, "Notifications are on", onNotifyMenu) else null,
                        )
                        if (tools.isNotEmpty()) Capsule { tools.forEach { (icon, label, run) -> CapsuleKey(icon, label, run) } }
                    }
                    if (problem != null) {
                        Spacer(Modifier.height(14.dp))
                        Notice(problem, Modifier.padding(end = 8.dp), action = problemAction)
                    }
                    if (searching) {
                        Spacer(Modifier.height(14.dp))
                        HerdSearchField(query, onQuery = { query = it }, onClose = { searching = false; query = "" })
                    }
                }
            }
            if (herd != null && all.isEmpty()) {
                item(key = "empty") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 72.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Nothing is running", style = Type.title, color = Ink.text)
                        Text("Give an agent something to do. It works on the Mac, you follow it from here.", style = Type.small, color = Ink.dust, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp, bottom = 20.dp))
                        PrimaryButton("Start a task", onClick = onNewTask)
                    }
                }
            }
            val row: @Composable (Agent) -> Unit = { agent -> AgentRow(agent, onClick = { onOpen(agent) }, onActions = { onActions(agent) }) }
            if (filtering) {
                val found = all.filter { it.matches(query) }
                if (found.isEmpty()) item(key = "nomatch") {
                    Text(
                        "Nothing called “${query.trim()}”. Search looks in agents, session titles, tabs, spaces, folders and addresses.",
                        style = Type.small, color = Ink.dust, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    )
                }
                items(found, key = { it.terminal }) { agent ->
                    AgentRow(agent, onClick = { onOpen(agent) }, onActions = { onActions(agent) }, pinned = agent in pinned, state = true)
                }
                item { notifications() }
                return@LazyColumn
            }
            fun shelf(key: String, label: String, icon: ImageVector, color: Color, agents: List<Agent>, state: Boolean = false) {
                val open = key !in folded
                item(key = "h:$key") { ShelfHeader(label, icon, color, agents.size, open) { folded = if (open) folded + key else folded - key } }
                if (open) items(agents, key = { it.terminal }) { agent ->
                    AgentRow(agent, onClick = { onOpen(agent) }, onActions = { onActions(agent) }, state = state)
                }
            }
            if (pinned.isNotEmpty()) shelf("pinned", "Pinned", PinIcon, Ink.dust, pinned, state = true)
            if (byPlace) byPlace(herd, rest, groups, onMachines, row)
            else {
                // A machine that can't be reached says so, wherever its terminals are.
                groups.filter { it.state != "connected" }.forEach { group ->
                    item(key = "m:" + group.name) { MachineHeader(group, onClick = onMachines) }
                }
                shelves(rest).forEach { (s, agents) -> shelf(s.name, s.label, s.icon, s.color, agents) }
            }
            item { Spacer(Modifier.height(12.dp)); notifications() }
        }

        // Over the list: search, the Mac's window and the rest at the left, a new task at the right.
        if (!searching) Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(0f to Ink.night.copy(alpha = 0f), 0.55f to Ink.night.copy(alpha = 0.92f), 1f to Ink.night))
                .padding(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Capsule {
                if (all.isNotEmpty()) CapsuleKey(Glyph.Search, "Search the terminals") { searching = true }
                CapsuleKey(Glyph.Screen, "The Mac's window", onScreen)
                CapsuleKey(Glyph.More, "More") { moreMenu = true }
            }
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.size(56.dp).clip(CircleShape).background(Ink.text).clickable(role = Role.Button, onClick = onNew),
                contentAlignment = Alignment.Center,
            ) { Icon(Glyph.Plus, contentDescription = "New", tint = Ink.night, modifier = Modifier.size(26.dp)) }
        }
    }
}

/** A few round keys in one raised pill. */
@Composable
private fun Capsule(content: @Composable () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(26.dp)).background(Ink.pen).border(1.dp, Ink.rule, RoundedCornerShape(26.dp)).padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
private fun CapsuleKey(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(46.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = label, tint = Ink.text, modifier = Modifier.size(21.dp)) }
}

/** A shelf's heading: its state's mark and name; tap to fold it, its count shows then. */
@Composable
private fun ShelfHeader(label: String, icon: ImageVector, color: Color, count: Int, open: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, top = 14.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = if (open) "Fold" else "Show", onClick = onClick)
            .heightIn(min = 40.dp)
            .padding(start = 17.dp, end = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(20.dp))
        Text(label, style = Type.label, color = Ink.dust, modifier = Modifier.weight(1f))
        if (!open) Text(count.toString(), style = Type.small, color = Ink.dust, modifier = Modifier.padding(end = 8.dp))
        Icon(Glyph.Down, contentDescription = null, tint = Ink.dust, modifier = Modifier.size(16.dp).rotate(if (open) 0f else -90f))
    }
}

/** By machine, or the Herdr app's window and the herdr CLI: a section each, agents before shells. */
private fun LazyListScope.byPlace(herd: Herd?, rest: List<Agent>, groups: List<MachineGroup>, onMachines: () -> Unit, row: @Composable (Agent) -> Unit) {
    val appAgents = rest.filter { !it.cli }
    val cliAgents = rest.filter { it.cli }
    // Panes of the herdr CLI beside the Herdr app's: a section each.
    val sections = cliAgents.isNotEmpty() && (appAgents.isNotEmpty() || groups.isNotEmpty())
    if (sections) item(key = "b:app") {
        val spaces = appAgents.map { it.spaceId }.distinct().size
        BackendHeader("Herdr app", if (spaces > 0) plural(spaces, "space") else null, appAgents.size)
    }
    if (groups.isEmpty()) byKind(if (sections) appAgents else rest, "main", row)
    else groups.forEach { group ->
        item(key = "m:" + group.name) { MachineHeader(group, onClick = onMachines) }
        byKind(group.agents, "m:" + group.name, row)
    }
    if (sections) {
        item(key = "b:cli") {
            val spaces = herd?.workspaces?.size?.takeIf { it > 0 } ?: cliAgents.map { it.spaceId }.distinct().size
            BackendHeader("herdr CLI", plural(spaces, "workspace"), cliAgents.size)
        }
        byKind(cliAgents, "cli", row)
    }
}

/**
 * A terminal: its tag, what it works on (its session's title, else its
 * name), and under it whose it is and where. [state]: its state in words,
 * where its heading doesn't say it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AgentRow(agent: Agent, onClick: () -> Unit, onActions: () -> Unit, pinned: Boolean = false, state: Boolean = false) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onActions, onLongClickLabel = "Pin, split, zoom, rename or close")
            .padding(start = 12.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentMark(agent)
        Spacer(Modifier.width(15.dp))
        Column(Modifier.weight(1f)) {
            Text(
                agent.session ?: agent.title, style = Type.title.copy(fontSize = 16.sp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (agent.state == State.Idle) Ink.text.copy(alpha = 0.82f) else Ink.text,
            )
            Text(
                buildAnnotatedString {
                    if (state) {
                        withStyle(SpanStyle(color = agent.state.tagColor())) { append(agent.state.word) }
                        append("  ·  ")
                    }
                    // A herdr CLI pane: its workspace too, "api / Tab 2".
                    val tab = if (agent.tabName.all(Char::isDigit)) "Tab ${agent.tabName}" else agent.tabName
                    append(
                        listOfNotNull(
                            if (pinned) "Pinned" else null,
                            if (agent.session != null) agent.name else agent.app.takeIf { agent.label != null && it != agent.label },
                            if (agent.cli) "${agent.spaceName} / $tab" else tab,
                            agent.machine.ifEmpty { null },
                            if (agent.tabActive) "on screen" else null,
                        ).joinToString("  ·  "),
                    )
                },
                style = Type.small, color = Ink.dust, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onActions),
            contentAlignment = Alignment.Center,
        ) { Icon(Glyph.MoreDown, contentDescription = "Pin, split, zoom, rename or close", tint = Ink.dust.copy(alpha = 0.8f), modifier = Modifier.size(18.dp)) }
    }
}

/**
 * Whether every word of [query] is somewhere in what the row is: the agent,
 * its session's title, its name, tab, space or workspace, folder, address,
 * machine or state ("claude pki", "api tab 2", "p3", "needs").
 */
internal fun Agent.matches(query: String): Boolean {
    val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return true
    val tab = if (tabName.all(Char::isDigit)) "tab $tabName" else tabName
    val hay = listOfNotNull(app, agentTitle(app), label, session, tab, spaceName, cwd, terminal, tagNumber, machine, state.word)
        .joinToString("\n").lowercase()
    return words.all { it in hay }
}

/** The search field over the herd, as the chat's ([ChatSearchBar]). */
@Composable
private fun HerdSearchField(query: String, onQuery: (String) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .height(46.dp)
                .clip(RoundedCornerShape(23.dp))
                .background(Ink.pen)
                .border(1.dp, Ink.rule, RoundedCornerShape(23.dp))
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Glyph.Search, contentDescription = null, tint = Ink.dust, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = Type.body.copy(color = Ink.text),
                cursorBrush = SolidColor(Ink.text),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.weight(1f).focusRequester(focus),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) Text("Agent, session, tab, space, folder…", style = Type.body, color = Ink.dust.copy(alpha = 0.7f), maxLines = 1)
                        inner()
                    }
                },
            )
        }
        Box(
            Modifier.size(46.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClose),
            contentAlignment = Alignment.Center,
        ) { Icon(Glyph.Close, contentDescription = "Close the search", tint = Ink.text, modifier = Modifier.size(20.dp)) }
    }
}

private fun plural(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"

/**
 * The heading of the Herdr app's terminals or the herdr CLI's panes, when
 * both show: as a machine's ([MachineHeader]), [detail] after its name.
 */
@Composable
private fun BackendHeader(label: String, detail: String?, count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MachineDot("connected")
        Spacer(Modifier.width(9.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = Ink.text)) { append(label) }
                detail?.let { withStyle(SpanStyle(color = Ink.dust)) { append("  ·  $it") } }
            },
            style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (count > 0) Text(count.toString(), style = Type.small, color = Ink.dust)
    }
}

/**
 * One group's terminals: its agents first, then its shells, each under a
 * small heading when both are there ([group]: unique keys per group).
 */
private fun LazyListScope.byKind(terminals: List<Agent>, group: String, row: @Composable (Agent) -> Unit) {
    val (agents, shells) = terminals.partition { !it.isShell }
    val both = agents.isNotEmpty() && shells.isNotEmpty()
    if (both) item(key = "k:$group:agents") { KindHeader("Agents", agents.size) }
    items(agents, key = { it.terminal }) { row(it) }
    if (both) item(key = "k:$group:shells") { KindHeader("Shells", shells.size) }
    items(shells, key = { it.terminal }) { row(it) }
}

/** "Agents  ───  3": a heading under a backend's or machine's, quieter than it. */
@Composable
private fun KindHeader(label: String, count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Type.small, color = Ink.dust)
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f).height(1.dp).background(Ink.rule))
        Spacer(Modifier.width(10.dp))
        Text(count.toString(), style = Type.small, color = Ink.dust)
    }
}

/**
 * Notifications while the app is closed: on or off, and what Android needs
 * for them (the permission on 13+, running in the background).
 */
@Composable
fun NotificationsRow(on: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    val pairing = remember { Pairing(context) }
    var allowed by remember { mutableStateOf(Watch.canNotify(context)) }
    var unrestricted by remember { mutableStateOf(Watch.unrestricted(context)) }
    var hintDismissed by remember { mutableStateOf(pairing.backgroundHintDismissed) }
    // Coming back from Android's settings or its dialog: look again.
    val onScreen = rememberOnScreen()
    LaunchedEffect(onScreen) {
        if (onScreen) { allowed = Watch.canNotify(context); unrestricted = Watch.unrestricted(context) }
    }
    val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowed = granted
        if (granted) onChange(true)
    }

    // Once on and working, the herd stays clean: the bell in the header
    // turns it off. The card comes back only when something is wrong.
    val showHint = on && allowed && !unrestricted && !hintDismissed
    if (on && allowed && !showHint) return

    NotificationsCard(
        on = on, allowed = allowed, unrestricted = unrestricted || hintDismissed,
        onToggle = {
            when {
                on -> onChange(false)
                !allowed && Build.VERSION.SDK_INT >= 33 -> askPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                else -> onChange(true)
            }
        },
        onOpenSettings = {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        },
        onUnrestrict = { Watch.askUnrestricted(context) },
        onNotNow = { hintDismissed = true; pairing.backgroundHintDismissed = true },
    )
}

/** What the bell offers: turning notifications off, the result's picture, and the background setting. */
@Composable
fun NotificationsSheet(onTurnOff: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val pairing = remember { Pairing(context) }
    val unrestricted = remember { Watch.unrestricted(context) }
    var pictures by remember { mutableStateOf(pairing.notifyPictures) }
    ActionSheet(
        title = "Notifications are on",
        subtitle = "You'll hear when an agent needs you, finishes or fails, with the app closed.",
        onDismiss = onDismiss,
        actions = notificationMenu(
            unrestricted, pictures,
            onUnrestrict = { onDismiss(); Watch.askUnrestricted(context) },
            onPictures = { pictures = !pictures; pairing.notifyPictures = pictures },
            onTurnOff = { onDismiss(); onTurnOff() },
        ),
    )
}

fun notificationMenu(unrestricted: Boolean, pictures: Boolean, onUnrestrict: () -> Unit, onPictures: () -> Unit, onTurnOff: () -> Unit) = listOfNotNull(
    if (!unrestricted) SheetAction("Let it run in the background", "So Android doesn't stop it while the phone sleeps", run = onUnrestrict) else null,
    SheetAction("Show the result's picture", "When an agent finishes: the last picture or video of its work", on = pictures, run = onPictures),
    SheetAction("Turn off notifications", danger = true, run = onTurnOff),
)

/** The notifications setting as shown, without Android (also for snapshots). */
@Composable
fun NotificationsCard(
    on: Boolean, allowed: Boolean, unrestricted: Boolean,
    onToggle: () -> Unit, onOpenSettings: () -> Unit, onUnrestrict: () -> Unit,
    onNotNow: () -> Unit = {},
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Ink.pen)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Notifications", style = Type.label, color = Ink.text)
                Text(
                    if (on) "On: you'll hear when an agent needs you, finishes or fails."
                    else "Hear when an agent needs you, finishes or fails, with the app closed.",
                    style = Type.small, color = Ink.dust,
                )
            }
            Spacer(Modifier.width(12.dp))
            QuietButton(if (on) "Turn off" else "Turn on", color = Ink.text, onClick = onToggle)
        }
        if (on && !allowed) {
            Spacer(Modifier.height(10.dp))
            Text("Notifications are blocked for Herdsman in Android's settings.", style = Type.small, color = Ink.yellow)
            QuietButton("Open settings", color = Ink.text, onClick = onOpenSettings)
        } else if (on && !unrestricted) {
            Spacer(Modifier.height(10.dp))
            Text(
                "Android may stop it while the phone sleeps. Let it run in the background so notifications keep coming.",
                style = Type.small, color = Ink.dust,
            )
            Row {
                QuietButton("Let it run in the background", color = Ink.text, onClick = onUnrestrict)
                QuietButton("Not now", onClick = onNotNow)
            }
        }
    }
}
