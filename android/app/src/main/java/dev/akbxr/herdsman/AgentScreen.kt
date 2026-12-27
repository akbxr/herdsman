package dev.akbxr.herdsman

import android.app.Activity
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Size
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import kotlinx.coroutines.delay
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle

internal val TermBg = Color(0xFF24283B)  // the terminal's own background (Tokyo Night Storm)

/** The key bar: what a phone keyboard lacks, and enough to answer a menu without one. */
private val KEYS = listOf(
    "Esc" to "esc", "Tab" to "tab", "Ctrl" to "ctrl",
    "↑" to "up", "↓" to "down", "←" to "left", "→" to "right", "⏎" to "enter",
    "Paste" to "paste", "⌨" to "keyboard",
)

/** A file on its way to the Mac, then sent along with the message. */
data class Attachment(
    val id: Long,
    val uri: Uri,
    val name: String,
    val size: Long,
    val mime: String,
    val thumb: Bitmap? = null,
    val progress: Float = 0f,
    val path: String? = null,     // where it landed beside the terminal
    val error: String? = null,
) {
    val ready get() = path != null
}

/** The chat as the Mac last sent it; what the screen shows may be ahead (an answer just given). */
private class Synced { var page: ChatPage? = null }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentScreen(api: Api, terminal: String, agent: Agent?, appScope: CoroutineScope, onBack: () -> Unit) {
    val context = LocalContext.current
    var status by remember { mutableStateOf(TermStatus()) }
    var ctrl by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    // The message box's text and cursor, in one place: typing fast can't race
    // with text put in from outside (a suggestion, a quick reply).
    var field by remember { mutableStateOf(TextFieldValue("")) }
    val message = field.text
    fun setMessage(text: String) { field = TextFieldValue(text, TextRange(text.length)) }
    var sending by remember { mutableStateOf(false) }
    var refused by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    var attachMenu by remember { mutableStateOf(false) }
    val attachments = remember { mutableStateListOf<Attachment>() }
    var writing by remember { mutableIntStateOf(0) }  // counts on when the message box takes the keyboard (Markup.kt)
    val scope = rememberCoroutineScope()
    val controller = remember(terminal) { TerminalController(context) { status = it } }
    controller.onCtrlUsed = { ctrl = false }

    val onScreen = rememberOnScreen()
    val rawLink by rememberLink()
    val link = rawLink.forRoutes(api.routes)
    val network by rememberNetwork()

    // The chat: the agent's conversation, read from its transcript (Chat.kt).
    // It shows first for an agent; a shell (no transcript) shows its terminal.
    var chat by remember(terminal) { mutableStateOf<ChatLog?>(null) }
    var chatItems by remember(terminal) { mutableStateOf<List<ChatItem>>(emptyList()) }
    var chatTried by remember(terminal) { mutableStateOf(false) }
    var chatProblem by remember(terminal) { mutableStateOf<String?>(null) }
    val synced = remember(terminal) { Synced() }
    // The Mac holds requests and sends the menu of a waiting agent along; one from before is asked for it.
    var macHolds by remember(terminal) { mutableStateOf(false) }
    var prompt by remember(terminal) { mutableStateOf<Prompt?>(null) }
    var userMode by rememberSaveable(terminal) { mutableStateOf<String?>(null) }
    // How far back the chat reaches: more as you scroll up, all of it for a
    // search. Every request asks with it, so what was loaded stays.
    var chatLimit by remember(terminal) { mutableIntStateOf(CHAT_PAGE) }
    val chatList = remember(terminal) { LazyListState() }
    var searchOpen by remember(terminal) { mutableStateOf(false) }
    var workOpen by remember(terminal) { mutableStateOf(false) }
    var searchQuery by remember(terminal) { mutableStateOf("") }
    // The match shown, by its item's key and number: it stays when older items come in above.
    var searchAt by remember(terminal) { mutableStateOf<Pair<String, Int>?>(null) }
    var searchHits by remember(terminal) { mutableStateOf<List<SearchHit>>(emptyList()) }
    var searchedIn by remember(terminal) { mutableStateOf<Pair<List<ChatItem>, String>?>(null) }  // what searchHits are of
    val images = remember(api) { ChatImageLoader(api) }
    // An agent runs in it (even one that has said nothing yet): it has a chat.
    val chatAvailable = chat?.agent?.isNotEmpty() == true
    val mode = userMode ?: when {
        chatAvailable -> "chat"
        chatTried -> "terminal"
        else -> "loading"
    }
    // Another program in the terminal (claude typed in a shell, or the agent
    // quit back to it): the view follows, Chat for an agent, Terminal for a shell.
    var lastAgent by remember(terminal) { mutableStateOf<String?>(null) }
    LaunchedEffect(chat?.agent) {
        val a = chat?.agent ?: return@LaunchedEffect
        if (lastAgent != null && lastAgent != a) userMode = null
        lastAgent = a
    }
    // On the chat, followed (Follow.kt): each tool call shows as it starts.
    // Elsewhere it is only there to notice an agent starting, and what it
    // does: asked once, and again when the herd says that changed.
    val showsChat = mode == "chat"
    val elsewhere = if (showsChat) null else agent?.app to agent?.state
    WhileOnScreen(terminal, showsChat, elsewhere, chatLimit, api.base, network, link) {
        follow(
            every = { if (!showsChat) 3000 else if (chat?.status?.state == "working") 900 else 2000 },
            onFailure = { chatTried = true; if (showsChat) chatProblem = it.advice(link) },
        ) {
            val a = api.chat(terminal, synced.page, chatLimit, hold = showsChat)
            macHolds = a.heard != Heard.AtOnce
            a.value?.let { p ->
                // Another session (a new one, /clear, /resume): not as far back as the last one was read.
                if (chat != null && p.log.source != chat?.source && chatLimit > CHAT_PAGE && !searchOpen) chatLimit = CHAT_PAGE
                synced.page = p
                chatItems = p.items
                chat = p.log
                if (macHolds) prompt = p.prompt
            }
            chatProblem = null
            chatTried = true
            if (showsChat || !macHolds) a.heard else Heard.Enough
        }
    }
    // An answer sent takes the question away at once; if the Mac has no news a
    // moment later, the agent still asks it.
    suspend fun answered() {
        chat = chat?.copy(status = null)
        delay(2500)
        synced.page?.let { chat = it.log; if (macHolds) prompt = it.prompt }
    }

    // Older messages: asked for (a larger limit) until a reply with that many comes.
    val chatHasOlder = chat?.start == false
    val chatLoadingOlder = chat != null && chat!!.limit < chatLimit
    // Back at the newest messages, not searching: after a while the chat
    // goes back to its last page, so answers stay small.
    val chatAtBottom by remember(chatList) {
        derivedStateOf {
            val last = chatList.layoutInfo.visibleItemsInfo.lastOrNull()
            last == null || last.index >= chatList.layoutInfo.totalItemsCount - 2
        }
    }
    LaunchedEffect(chatLimit, searchOpen, chatAtBottom) {
        if (chatLimit > CHAT_PAGE && !searchOpen && chatAtBottom) {
            delay(30_000)
            chatLimit = CHAT_PAGE
        }
    }

    // Search: the whole conversation is loaded while it is open; the matches
    // are found off the main thread as you type.
    LaunchedEffect(searchOpen) { if (searchOpen) chatLimit = CHAT_ALL else { searchQuery = ""; searchAt = null } }
    LaunchedEffect(mode) { if (mode != "chat") searchOpen = false }
    LaunchedEffect(chatItems, searchQuery) {
        if (searchQuery.isBlank()) { searchHits = emptyList(); return@LaunchedEffect }
        if (searchedIn?.second != searchQuery) delay(150)  // typing on: once it pauses
        val items = chatItems
        val query = searchQuery
        searchHits = withContext(Dispatchers.Default) { findHits(items, query) }
        searchedIn = items to query
    }
    val searchKeys = remember(chatItems) { chatKeys(chatItems) }
    // A new query starts at the newest match.
    val searchCurrent = searchAt?.let { (key, occ) -> searchHits.indexOfFirst { searchKeys.getOrNull(it.item) == key && it.occ == occ } }
        ?.takeIf { it >= 0 } ?: (searchHits.size - 1)
    fun searchMove(by: Int) {
        if (searchHits.isEmpty()) return
        val hit = searchHits[(searchCurrent + by).mod(searchHits.size)]
        searchAt = searchKeys.getOrNull(hit.item)?.let { it to hit.occ }
    }

    // Messages sent from the chat show at once, until the transcript has them.
    // The Mac shows attachments as pictures, not their paths: a message is
    // recognised by its text, or (pictures alone) by a new message of yours.
    val pending = remember(terminal) { mutableStateListOf<Pending>() }
    LaunchedEffect(chat?.source) { pending.clear() }  // another session: not its messages
    LaunchedEffect(chatItems, pending.size) {
        val mine = chatItems.takeLast(12).filter { it.kind == "user" }
        val lastMine = chatItems.lastOrNull { it.kind == "user" }?.id
        val now = System.currentTimeMillis()
        pending.removeAll { p ->
            now - p.at > 120_000 ||
                (p.match.isNotEmpty() && mine.any { it.text.contains(p.match.take(60).trim()) }) ||
                (p.match.isEmpty() && lastMine != p.lastMine)
        }
    }

    // The menu a waiting agent shows: its real choices (Chat.kt, Answer.kt).
    // It comes with the chat; a Mac from before is asked for it.
    val blockedSeq = chat?.status?.takeIf { it.state == "blocked" }?.seq
    WhileOnScreen(terminal, blockedSeq, showsChat, macHolds) {
        if (macHolds) return@WhileOnScreen
        prompt = null
        if (blockedSeq == null || !showsChat) return@WhileOnScreen
        delay(400)  // the menu is drawn just after the status says so
        while (true) {
            runCatching { api.prompt(terminal) }.onSuccess { prompt = it }
            delay(2500)
        }
    }

    // Changes: the git diff of the agent's folder (Changes.kt), while that tab shows.
    var changes by remember(terminal) { mutableStateOf<Changes?>(null) }
    var changedFiles by remember(terminal) { mutableStateOf<List<ChangedFile>>(emptyList()) }
    var changesTick by remember(terminal) { mutableIntStateOf(0) }  // bumped: ask again now (after a commit or discard)
    WhileOnScreen(terminal, mode == "changes", changesTick, api.base, network, link) {
        if (mode != "changes") return@WhileOnScreen
        follow(every = { 4000 }, onFailure = { chatProblem = it.advice(link) }) {
            val a = api.changes(terminal, changes?.version.orEmpty())
            // An unchanged reply carries only its version: keep what we have.
            a.value?.let { c -> if (c.files != null) { changedFiles = c.files; changes = c } }
            chatProblem = null
            a.heard
        }
    }

    // Commit and discard from the Changes tab (Commit.kt). The draft message
    // stays when the sheet closes; files are ticked unless you untick them,
    // new ones included.
    var commitSheet by remember(terminal) { mutableStateOf(false) }
    var commitMessage by rememberSaveable(terminal) { mutableStateOf("") }
    var unpicked by remember(terminal) { mutableStateOf<Set<String>>(emptySet()) }
    var committing by remember(terminal) { mutableStateOf(false) }
    var commitError by remember(terminal) { mutableStateOf<String?>(null) }
    var suggesting by remember(terminal) { mutableStateOf(false) }
    var committed by remember(terminal) { mutableStateOf<CommitDone?>(null) }
    var discardAsk by remember(terminal) { mutableStateOf<ChangedFile?>(null) }
    val picked = changedFiles.map { it.path }.filter { it !in unpicked }
    val work = chat?.work
    if (workOpen && work != null) {
        WorkSheet(work.seenWhile(chat?.status?.state), agent?.title ?: agentTitle(chat?.agent.orEmpty()), onDismiss = { workOpen = false })
    }
    if (commitSheet) {
        val agentName = chat?.agent?.takeIf { it.isNotEmpty() }?.let { agent?.title ?: agentTitle(it) }
        val busyState = chat?.status?.state
        CommitSheet(onDismiss = { if (!committing) commitSheet = false }) {
            CommitSheetContent(
                files = changedFiles, more = changes?.more ?: 0, branch = changes?.branch.orEmpty(),
                picked = picked.toSet(),
                onPick = { path, on -> unpicked = if (on) unpicked - path else unpicked + path },
                onPickAll = { on -> unpicked = if (on) emptySet() else changedFiles.map { it.path }.toSet() },
                message = commitMessage, onMessage = { commitMessage = it },
                onSuggest = {
                    suggesting = true
                    val all = picked.size == changedFiles.size && (changes?.more ?: 0) == 0
                    scope.launch {
                        runCatching { api.suggestCommit(terminal, if (all) emptyList() else picked) }
                            .onSuccess { if (it.isNotBlank()) commitMessage = it; commitError = null }
                            .onFailure { commitError = it.advice() }
                        suggesting = false
                    }
                },
                suggesting = suggesting,
                ask = agentName,
                askBlocked = when (busyState) {
                    "working" -> "$agentName is working; ask it when it's done."
                    "blocked" -> "$agentName is waiting for you; answer it first."
                    else -> null
                },
                onAsk = {
                    val text = askToCommitText(changedFiles, picked, changes?.more ?: 0)
                    commitSheet = false
                    problem = null
                    scope.launch {
                        runCatching { api.send(terminal, text) }
                            .onSuccess {
                                pending += Pending(text, text, chatItems.lastOrNull { it.kind == "user" }?.id, System.currentTimeMillis())
                                userMode = "chat"
                            }
                            .onFailure { problem = it.advice() }
                    }
                },
                busy = committing,
                error = commitError,
                onCommit = {
                    committing = true
                    commitError = null
                    val paths = picked
                    scope.launch {
                        runCatching { api.commit(terminal, commitMessage, paths) }
                            .onSuccess {
                                committed = it
                                commitMessage = ""
                                unpicked = emptySet()
                                commitSheet = false
                                changesTick++
                            }
                            .onFailure { commitError = it.advice() }
                        committing = false
                    }
                },
                onCancel = { commitSheet = false },
            )
        }
    }
    discardAsk?.let { f ->
        DiscardDialog(
            f,
            onConfirm = {
                discardAsk = null
                problem = null
                scope.launch {
                    runCatching { api.discard(terminal, f.path) }
                        .onSuccess { changesTick++ }
                        .onFailure { problem = it.advice() }
                }
            },
            onDismiss = { discardAsk = null },
        )
    }

    // The terminal: attached only while it shows. In a pocket, or on the
    // chat, nothing streams.
    // Keyed on the route too: moved to another (Wi-Fi gone, the tunnel now), it attaches there.
    LaunchedEffect(controller, onScreen, mode, api.base) {
        if (onScreen && mode == "terminal") controller.connect(api, terminal)
        else controller.web.evaluateJavascript("window.hr && hr.close()", null)
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    // Wi-Fi or Tailscale back: reconnect now, not at the next try.
    LaunchedEffect(controller, link) { if (link == Link.Up) controller.retryNow() }
    // The keyboard covering the screen (for the terminal's own keys or the
    // message box): the terminal keeps its rows and scrolls instead.
    val keyboardUp = WindowInsets.isImeVisible
    LaunchedEffect(controller, keyboardUp) { controller.keyboard(keyboardUp) }

    // "/" and "@" in the message box (Composer.kt).
    var commands by remember(terminal) { mutableStateOf<List<Command>?>(null) }
    var files by remember(terminal) { mutableStateOf<List<String>>(emptyList()) }
    val want = wanted(message)
    LaunchedEffect(terminal, want is Wanted.Commands) {
        if (want is Wanted.Commands && commands == null) commands = runCatching { api.commands(terminal) }.getOrNull()
    }
    val fileQuery = (want as? Wanted.Files)?.query
    LaunchedEffect(terminal, fileQuery) {
        if (fileQuery == null) { files = emptyList(); return@LaunchedEffect }
        delay(150)  // typing on: ask once
        files = runCatching { api.files(terminal, fileQuery) }.getOrDefault(emptyList())
    }
    val commandHits = (want as? Wanted.Commands)?.let { matchCommands(commands.orEmpty(), it.query) }.orEmpty()
    val suggestions = when (want) {
        is Wanted.Commands -> commandHits.map { it.name to it.help }
        is Wanted.Files -> files.map { it.substringAfterLast('/') to it }
        null -> emptyList()
    }

    // Picked files go up right away, so Send only has paths to pass on.
    fun add(uris: List<Uri>) {
        uris.forEach { uri ->
            val a = describe(context, uri)
            attachments += a
            scope.launch {
                val thumb = withContext(Dispatchers.IO) { thumbnail(context, a) }
                update(attachments, a.id) { it.copy(thumb = thumb) }
                runCatching {
                    api.upload(context, a.uri, a.name, a.size, terminal) { p -> scope.launch { update(attachments, a.id) { it.copy(progress = p) } } }
                }.onSuccess { path -> update(attachments, a.id) { it.copy(path = path, progress = 1f) } }
                    .onFailure { e -> update(attachments, a.id) { it.copy(error = e.advice()) } }
            }
        }
    }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { add(it) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { add(it) }

    fun send(force: Boolean) {
        val paths = attachments.mapNotNull { it.path }
        val text = listOf(message.trim(), paths.joinToString(" ")).filter { it.isNotEmpty() }.joinToString(" ")
        if (text.isEmpty() || sending) return
        sending = true
        problem = null
        scope.launch {
            runCatching { api.send(terminal, text, force) }
                .onSuccess {
                    val typed = message.trim()
                    setMessage(""); attachments.clear(); refused = false
                    if (mode == "chat") pending += Pending(text, if (paths.isEmpty()) text else typed, chatItems.lastOrNull { it.kind == "user" }?.id, System.currentTimeMillis())
                }
                .onFailure {
                    // hc send won't type into a program that is asking something.
                    if (!force && agent?.state == State.NeedsYou) {
                        refused = true
                        problem = "${agent.title} is waiting on a question. Answer it in the terminal, or send anyway to type into it."
                    } else problem = it.advice()
                }
            sending = false
        }
    }

    if (more && agent != null) {
        PaneActions(api, agent, appScope, onDismiss = { more = false }, onProblem = { problem = it }, onClosed = onBack)
    }
    if (attachMenu) {
        ActionSheet(
            title = "Attach", subtitle = "It goes to the Mac beside ${agent?.title ?: terminal}, and its path goes with your message.",
            onDismiss = { attachMenu = false },
            actions = listOf(
                SheetAction("Photos and videos") {
                    attachMenu = false
                    pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                },
                SheetAction("Files", "Documents, archives, anything") { attachMenu = false; pickFiles.launch(arrayOf("*/*")) },
            ),
        )
    }

    // The model and thinking level (Models.kt): the chip on the Chat tab and
    // its sheet. A switch shows at once, then the next poll says what took.
    val chatAgent = chat?.agent
    var modelSheet by remember(terminal) { mutableStateOf(false) }
    var modelChoices by remember(terminal) { mutableStateOf<ModelChoices?>(null) }
    var modelLoadProblem by remember(terminal) { mutableStateOf<String?>(null) }
    var switchingTo by remember(terminal) { mutableStateOf<CurrentModel?>(null) }
    val currentModel = switchingTo ?: chat?.current ?: CurrentModel()
    val agentBusy = chat?.status?.state?.takeIf { it == "working" || it == "blocked" }
    // On another machine the model may not be switchable from here: asked
    // first, and the chip shows only once the Mac says it can.
    val remote = (agent?.machine ?: machineOf(terminal)).isNotEmpty()
    var modelsSupported by remember(terminal) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(remote, chatAgent) {
        if (!remote || chatAgent == null || !switchesLive(chatAgent) || modelChoices?.agent == chatAgent) return@LaunchedEffect
        runCatching { api.models(chatAgent, terminal) }.onSuccess { modelChoices = it; modelsSupported = it.supported }
    }
    LaunchedEffect(modelSheet, chatAgent) {
        if (!modelSheet || chatAgent == null || modelChoices?.agent == chatAgent) return@LaunchedEffect
        modelLoadProblem = null
        runCatching { api.models(chatAgent, terminal) }
            .onSuccess { modelChoices = it; modelsSupported = it.supported; if (!it.supported) modelSheet = false }
            .onFailure { modelLoadProblem = it.advice(link) }
    }
    val showModels = switchesLive(chatAgent) && if (remote) modelsSupported == true else modelsSupported != false
    if (modelSheet && chatAgent != null) {
        val agentName = agent?.title ?: agentTitle(chatAgent)
        LiveModelSheet(
            agentName = agentName,
            choices = modelChoices?.takeIf { it.agent == chatAgent },
            loadProblem = modelLoadProblem,
            current = currentModel,
            busy = agentBusy,
            onApply = { m, t ->
                modelSheet = false
                val was = currentModel
                switchingTo = CurrentModel(
                    m ?: was.model,
                    m?.let { modelChoices?.model(it)?.label ?: it } ?: was.label,
                    t ?: was.thinking,
                )
                problem = null
                scope.launch {
                    runCatching { api.switchModel(terminal, chatAgent, m, t) }
                        .onSuccess { now -> chat = chat?.copy(current = now) }
                        .onFailure { if (it is ModelsUnsupported) modelsSupported = false else problem = it.advice() }
                    switchingTo = null
                }
            },
            onDismiss = { modelSheet = false },
        )
    }

    // The terminal sideways over the whole screen: a pane as wide as the Mac's is readable there.
    var wideAsked by rememberSaveable(terminal) { mutableStateOf(false) }
    val wide = wideAsked && mode == "terminal"
    if (wide) {
        BackHandler { wideAsked = false }
        Sideways()
    }

    AgentContent(
        mode = mode,
        wide = wide,
        onWide = { wideAsked = it },
        chatAvailable = chatAvailable,
        modelChip = if (showModels) {
            { ModelChip(currentModel, dim = agentBusy != null || switchingTo != null, switching = switchingTo != null) { if (switchingTo == null) modelSheet = true } }
        } else null,
        onMode = { userMode = it },
        suggestions = suggestions,
        onPickSuggestion = { i ->
            when (want) {
                is Wanted.Commands -> commandHits.getOrNull(i)?.let { setMessage(it.name + " ") }
                is Wanted.Files -> files.getOrNull(i)?.let { setMessage(withFile(message, it)) }
                null -> {}
            }
        },
        onEsc = { scope.launch { runCatching { api.keys(terminal, "esc") }.onFailure { problem = it.advice() } } },
        changesSlot = {
            ChangesView(
                changes, changedFiles,
                committed = committed, onDismissCommitted = { committed = null },
                onCommit = { commitError = null; commitSheet = true },
                onDiscard = { discardAsk = it },
            )
        },
        onSearch = { searchOpen = !searchOpen },
        chatSlot = { CompositionLocalProvider(LocalChatImages provides images) { Column(Modifier.fillMaxSize()) {
            if (searchOpen) ChatSearchBar(
                query = searchQuery,
                onQuery = { searchQuery = it; searchAt = null },
                count = searchHits.size,
                current = searchCurrent,
                loading = chatLoadingOlder || chat?.start == false,
                onOlder = { searchMove(-1) },
                onNewer = { searchMove(1) },
                onClose = { searchOpen = false },
            )
            ChatView(
                items = chatItems,
                status = chat?.status,
                agentName = agent?.title ?: chat?.agent?.ifBlank { null } ?: terminal,
                modifier = Modifier.weight(1f),
                prompt = prompt,
                pending = pending.map { it.text },
                loading = chat == null,
                list = chatList,
                hasOlder = chatHasOlder,
                loadingOlder = chatLoadingOlder,
                reachedStart = chat?.start == true && chatLimit > CHAT_PAGE,
                onLoadOlder = { if (!chatLoadingOlder) chatLimit = nextChatLimit(chatLimit) },
                // Matches of other items (just replaced) would point at the wrong ones.
                search = if (searchOpen && searchQuery.isNotBlank() && searchedIn?.first === chatItems && searchedIn?.second == searchQuery) ChatSearch(searchQuery, searchHits, searchCurrent) else null,
                onOption = { option ->
                    val st = chat?.status
                    prompt = null
                    scope.launch {
                        runCatching { api.answer(terminal, st?.seq ?: 0, "option", option = option) }
                            .onSuccess { answered() }
                            .onFailure { problem = it.advice(); if (macHolds) prompt = synced.page?.prompt }
                    }
                },
                onAnswer = { answer ->
                    val st = chat?.status
                    scope.launch {
                        runCatching { api.answer(terminal, st?.seq ?: 0, answer) }
                            .onSuccess { answered() }
                            .onFailure { problem = it.advice() }
                    }
                },
                onOpenTerminal = { userMode = "terminal" },
                // A picture or a frame marked in the viewer: attached, and the cursor after its line.
                onMarked = { m -> add(listOf(m.uri)); setMessage(withMarked(field.text, m.line)); refused = false; writing++ },
            )
            chat?.work?.shown(chat?.status?.state)?.let { w ->
                WorkBar(w, onOpen = { workOpen = true }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            }
        } } },
        link = link,
        onOpenTailscale = { Net.openTailscale(context); Unit }.takeIf { Net.hasTailscale(context) },
        terminal = terminal, agent = agent, status = status, ctrl = ctrl, problem = problem ?: chatProblem,
        message = message, onMessage = { setMessage(it); refused = false }, writing = writing,
        field = field, onField = { if (it.text != field.text) refused = false; field = it },
        attachments = attachments, sending = sending, refused = refused,
        onBack = onBack,
        onMore = { more = true },
        onAttach = { attachMenu = true },
        onRemove = { id -> attachments.removeAll { it.id == id } },
        onSend = ::send,
        onKey = { key ->
            when (key) {
                "ctrl" -> { ctrl = !ctrl; controller.ctrl = ctrl; controller.showKeyboard() }
                "keyboard" -> controller.showKeyboard()
                "paste" -> {
                    val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clip.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                        ?.takeIf { it.isNotEmpty() }?.let(controller::paste)
                }
                else -> controller.key(key)
            }
        },
    ) {
        // Keyed: another terminal (opened from a notification) brings its own WebView.
        key(controller) {
            AndroidView(
                factory = {
                    FrameLayout(it).apply {
                        (controller.web.parent as? ViewGroup)?.removeView(controller.web)
                        (controller.input.parent as? ViewGroup)?.removeView(controller.input)
                        addView(controller.web, FrameLayout.LayoutParams(-1, -1))
                        addView(controller.input, FrameLayout.LayoutParams(1, 1))
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * A message sent from the chat, shown until the transcript has it: [match]
 * is the text to find it by ("" for pictures alone), [lastMine] your last
 * message in the chat when it went.
 */
data class Pending(val text: String, val match: String, val lastMine: String?, val at: Long)

private fun update(list: MutableList<Attachment>, id: Long, change: (Attachment) -> Attachment) {
    val i = list.indexOfFirst { it.id == id }
    if (i >= 0) list[i] = change(list[i])
}

/** Name, size and type of a picked file. */
private fun describe(context: Context, uri: Uri): Attachment {
    if (uri.scheme == "file") return markedAttachment(uri)
    var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    var size = -1L
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            c.getString(0)?.let { name = it }
            if (!c.isNull(1)) size = c.getLong(1)
        }
    }
    val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
    return Attachment(System.nanoTime(), uri, name, size, mime)
}

private fun thumbnail(context: Context, a: Attachment): Bitmap? = runCatching {
    if (a.uri.scheme == "file") return markedThumb(a.uri)
    if (!a.mime.startsWith("image/") && !a.mime.startsWith("video/")) return null
    if (Build.VERSION.SDK_INT >= 29) return context.contentResolver.loadThumbnail(a.uri, Size(160, 160), null)
    if (!a.mime.startsWith("image/")) return null
    val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
    context.contentResolver.openInputStream(a.uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
}.getOrNull()

private fun humanSize(bytes: Long): String = when {
    bytes < 0 -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
    else -> "%.1f GB".format(bytes / 1073741824.0)
}

/** The agent screen around its terminal (the slot), without the network. */
@Composable
fun AgentContent(
    mode: String = "terminal",          // chat, terminal, loading (not known yet)
    chatAvailable: Boolean = false,
    onMode: (String) -> Unit = {},
    suggestions: List<Pair<String, String>> = emptyList(),
    onPickSuggestion: (Int) -> Unit = {},
    onEsc: () -> Unit = {},             // Stop, while it works
    wide: Boolean = false,              // the terminal alone, sideways over the whole screen
    onWide: (Boolean) -> Unit = {},
    onSearch: (() -> Unit)? = null,     // the chat's search, from the heading while Chat shows
    modelChip: (@Composable () -> Unit)? = null,  // the agent's model and thinking level, on the Chat tab (Models.kt)
    chatSlot: @Composable () -> Unit = {},
    changesSlot: @Composable () -> Unit = {},
    field: TextFieldValue? = null,                  // the box's text and cursor; null: message, cursor at its end
    onField: ((TextFieldValue) -> Unit)? = null,
    writing: Int = 0,                               // counts on: the cursor goes there and the keyboard comes up
    link: Link = Link.Up,
    onOpenTailscale: (() -> Unit)? = null,
    terminal: String,
    agent: Agent?,
    status: TermStatus,
    ctrl: Boolean,
    problem: String?,
    message: String,
    onMessage: (String) -> Unit,
    attachments: List<Attachment>,
    sending: Boolean,
    refused: Boolean,
    onBack: () -> Unit,
    onMore: () -> Unit,
    onAttach: () -> Unit,
    onRemove: (Long) -> Unit,
    onSend: (force: Boolean) -> Unit,
    onKey: (String) -> Unit,
    terminalSlot: @Composable () -> Unit,
) {
    val name = agent?.title ?: terminal
    Column(Modifier.fillMaxSize()) {
        if (!wide) {
            // Heading: back, what it works on, its state and place, and everything else under ⋮.
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconKey(onClick = onBack) { Icon(Glyph.Back, contentDescription = "Back to the herd", tint = Ink.text, modifier = Modifier.size(24.dp)) }
                if (agent != null) {
                    AgentMark(agent)
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(agent?.session ?: name, style = Type.title.copy(fontSize = 16.sp), color = Ink.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // "Working · tego · Tab 2 · t3"; another machine's terminal says where:
                    // "… · vps · Tab 2 · t3"; a herdr CLI pane its workspace: "api / Tab 2".
                    val machine = agent?.machine ?: machineOf(terminal)
                    Text(
                        buildAnnotatedString {
                            agent?.let { withStyle(SpanStyle(color = it.state.tagColor())) { append(it.state.word) } }
                            listOfNotNull(
                                agent?.session?.let { agent.name }, machine.ifEmpty { null },
                                agent?.let { if (it.cli) "${it.spaceName} / Tab ${it.tabName}" else "Tab ${it.tabName}" },
                                if (machine.isEmpty()) terminal else terminal.substringAfterLast('/'),
                            ).forEachIndexed { i, s -> if (i > 0 || agent != null) append("  ·  "); append(s) }
                        },
                        style = Type.small, color = Ink.dust, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (onSearch != null && mode == "chat") {
                    IconKey(onClick = onSearch) { Icon(Glyph.Search, contentDescription = "Search the chat", tint = Ink.text, modifier = Modifier.size(21.dp)) }
                }
                if (agent != null) {
                    IconKey(onClick = onMore) { Icon(Glyph.MoreDown, contentDescription = "Split, zoom, rename, close", tint = Ink.text, modifier = Modifier.size(21.dp)) }
                }
            }

            ViewTabs(mode, chatAvailable, onMode)
        }

        if (mode == "chat") {
            Box(Modifier.weight(1f).fillMaxWidth()) { chatSlot() }
        } else if (mode == "changes") {
            Box(Modifier.weight(1f).fillMaxWidth()) { changesSlot() }
        } else if (mode == "loading") {
            Box(Modifier.weight(1f).fillMaxWidth())
        } else
        // The terminal itself.
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = if (wide) 0.dp else 8.dp)
                .clip(RoundedCornerShape(if (wide) 0.dp else 14.dp))
                .background(TermBg)
                .then(if (wide) Modifier else Modifier.border(1.dp, Ink.rule, RoundedCornerShape(14.dp))),
        ) {
            terminalSlot()
            if (wide) Box(
                Modifier.align(Alignment.TopEnd).padding(8.dp).size(44.dp).clip(CircleShape).background(Ink.night.copy(alpha = 0.6f)).clickable(role = Role.Button) { onWide(false) },
                contentAlignment = Alignment.Center,
            ) { Icon(Glyph.Shrink, contentDescription = "Leave the full screen", tint = Ink.text, modifier = Modifier.size(18.dp)) }
            val lost = status.state == "reconnecting"
            val overlay = when {
                status.state == "ended" -> status.reason?.replaceFirstChar { it.uppercase() } ?: "The program has ended."
                status.state != "live" && link == Link.Offline -> "This phone is offline. It reconnects when it's back."
                status.state != "live" && link == Link.NoVpn -> "Tailscale is off on this phone. It reconnects once it's on."
                lost && status.attempt >= 3 -> "Your Mac isn't answering. It may be asleep. Still trying…"
                lost -> "Connection lost. Reconnecting…"
                status.state == "ready" || status.state == "connecting" -> "Connecting to $terminal…"
                else -> null
            }
            overlay?.let {
                Row(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp, start = 12.dp, end = 12.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Ink.pen)
                        .border(1.dp, Ink.rule, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(it, style = Type.small, color = Ink.text, modifier = Modifier.weight(1f, fill = false))
                    if (link == Link.NoVpn && status.state != "live" && onOpenTailscale != null) {
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "Open Tailscale", style = Type.label, color = Ink.text,
                            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onOpenTailscale).padding(4.dp),
                        )
                    }
                }
            }
        }

        // Whose size the terminal has: typing in it takes it over.
        val sizeLine = when {
            status.cols == 0 -> " "
            // herdr owns its panes' size: the phone shows it as it is.
            isHerdrPane(terminal) -> "${status.cols}×${status.rows}, as in herdr · pinch to zoom"
            status.driving -> "Sized for this phone · ${status.cols}×${status.rows}"
            else -> "The Mac's size, ${status.cols}×${status.rows} · type in it to fit it to this phone"
        }
        if (wide) return@Column
        if (mode == "terminal") Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(sizeLine, style = Type.small, color = Ink.dust, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Row(
                Modifier.clip(RoundedCornerShape(18.dp)).clickable(role = Role.Button) { onWide(true) }.heightIn(min = 36.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Glyph.Expand, contentDescription = null, tint = Ink.text, modifier = Modifier.size(15.dp))
                Text("Full screen", style = Type.label, color = Ink.text, modifier = Modifier.padding(start = 7.dp))
            }
        }

        problem?.let { Notice(it, Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) }

        // "/" commands and "@" files for the word being typed.
        if (suggestions.isNotEmpty()) {
            Suggestions(suggestions, onPickSuggestion, Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp))
        }

        // The message box: what goes with it, prose, then what it goes to and how.
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = if (mode == "terminal") 0.dp else 10.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.pen)
                .border(1.dp, Ink.rule, RoundedCornerShape(24.dp)),
        ) {
            if (attachments.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) { attachments.forEach { AttachmentChip(it, onRemove = { onRemove(it.id) }) } }
            }
            BasicTextField(
                value = field ?: TextFieldValue(message, TextRange(message.length)),
                onValueChange = { v -> onField?.invoke(v) ?: onMessage(v.text) },
                textStyle = Type.body.copy(color = Ink.text),
                cursorBrush = SolidColor(Ink.text),
                maxLines = 6,
                modifier = Modifier.fillMaxWidth().focusRequester(rememberWriting(writing)),
                decorationBox = { inner ->
                    Box(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 6.dp)) {
                        if (message.isEmpty()) Text("Message, @files, /commands", style = Type.body, color = Ink.dust, maxLines = 1)
                        inner()
                    }
                },
            )
            val uploading = attachments.any { !it.ready && it.error == null }
            val hasContent = message.isNotBlank() || attachments.any { it.ready }
            Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundKey(onAttach) { Icon(Glyph.Plus, contentDescription = "Attach photos, videos or files", tint = Ink.text, modifier = Modifier.size(22.dp)) }
                Box(Modifier.weight(1f)) { if (mode == "chat") modelChip?.invoke() }
                // Apart from Send, so a second tap on Send never stops the agent.
                if (mode == "chat" && agent?.state == State.Working) {
                    RoundKey(onEsc) { Icon(Glyph.Stop, contentDescription = "Stop ${agent.title}", tint = Ink.text, modifier = Modifier.size(20.dp)) }
                    Spacer(Modifier.width(4.dp))
                }
                if (refused) PrimaryButton("Send anyway", enabled = !sending) { onSend(true) }
                else {
                    val can = !sending && !uploading && hasContent
                    RoundKey({ onSend(false) }, enabled = can, fill = if (can) Ink.text else Ink.rule) {
                        Icon(
                            Glyph.Send, contentDescription = when { sending -> "Sending"; uploading -> "Uploading"; else -> "Send" },
                            tint = if (can) Ink.night else Ink.dust, modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        // The terminal's key bar.
        if (mode == "terminal") Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            KEYS.forEach { (label, key) ->
                val on = key == "ctrl" && ctrl
                Box(
                    Modifier
                        .heightIn(min = 42.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (on) Ink.text else Ink.pen)
                        .border(1.dp, if (on) Ink.text else Ink.rule, RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button) { onKey(key) }
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = Type.label.copy(fontFamily = JetBrains), color = if (on) Ink.night else Ink.text)
                }
            }
        }
    }
}

/** Chat, Changes, Terminal: under the heading, the one showing raised. */
@Composable
private fun ViewTabs(mode: String, chatAvailable: Boolean, onMode: (String) -> Unit) {
    val tabs = listOfNotNull("chat" to "Chat", "changes" to "Changes", "terminal" to "Terminal").filter { it.first != "chat" || chatAvailable }
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(14.dp)).background(Ink.well).padding(3.dp),
    ) {
        tabs.forEach { (key, label) ->
            val on = mode == key
            Box(
                Modifier
                    .weight(1f)
                    .height(38.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (on) Ink.rule else Color.Transparent)
                    .clickable(role = Role.Tab) { onMode(key) }
                    .semantics { selected = on },
                contentAlignment = Alignment.Center,
            ) { Text(label, style = Type.label, color = if (on) Ink.text else Ink.dust) }
        }
    }
}

@Composable
private fun IconKey(onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** A round key in the message box. */
@Composable
private fun RoundKey(onClick: () -> Unit, enabled: Boolean = true, fill: Color = Color.Transparent, content: @Composable () -> Unit) {
    Box(
        Modifier.size(42.dp).clip(CircleShape).background(fill).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** A picked file: its picture or type, name, and how its upload is going. */
@Composable
private fun AttachmentChip(a: Attachment, onRemove: () -> Unit) {
    Row(
        Modifier
            .height(52.dp)
            .widthIn(max = 220.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Ink.night)
            .border(1.dp, if (a.error != null) Ink.red else Ink.rule, RoundedCornerShape(14.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(52.dp).background(Ink.well), contentAlignment = Alignment.Center) {
            if (a.thumb != null) {
                Image(a.thumb.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Text(a.name.substringAfterLast('.', "file").take(4).uppercase(), style = Type.tagSmall, color = Ink.dust)
            }
            if (a.mime.startsWith("video/")) {
                Text("▶", style = Type.label, color = Ink.text, modifier = Modifier.align(Alignment.BottomStart).padding(4.dp))
            }
        }
        Column(Modifier.weight(1f, fill = false).padding(horizontal = 10.dp)) {
            Text(a.name, style = Type.label, color = Ink.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    a.error != null -> "Didn't upload"
                    a.ready -> "Ready · ${humanSize(a.size)}"
                    else -> "Uploading ${(a.progress * 100).toInt()}%"
                },
                style = Type.small, color = if (a.error != null) Ink.red else Ink.dust, maxLines = 1,
            )
        }
        Box(
            Modifier.fillMaxHeight().width(36.dp).clickable(role = Role.Button, onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) { Icon(Glyph.Close, contentDescription = "Remove ${a.name}", tint = Ink.dust, modifier = Modifier.size(16.dp)) }
    }
}

/** Turns the screen on its side and hides the system's bars, for as long as it is shown. */
@Composable
private fun Sideways() {
    val view = LocalView.current
    DisposableEffect(view) {
        var c = view.context
        while (c is ContextWrapper && c !is Activity) c = c.baseContext
        val activity = c as? Activity ?: return@DisposableEffect onDispose {}
        val bars = WindowCompat.getInsetsController(activity.window, view)
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}
