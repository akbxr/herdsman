package dev.akbxr.herdsman

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** What a new tab or pane runs. null argv: the machine's shell. */
data class Program(val label: String, val argv: List<String>?)

val PROGRAMS = listOf(
    Program("Shell", null),
    Program("tego", listOf("tego")),
    Program("Claude Code", listOf("claude")),
    Program("Codex", listOf("codex")),
    Program("omp", listOf("omp")),
    Program("Pi", listOf("pi")),
)

/** One row of a sheet: an action, said as what it does. [on]: a setting that is on or off, and [run] turns it. */
data class SheetAction(val label: String, val detail: String? = null, val danger: Boolean = false, val on: Boolean? = null, val run: () -> Unit)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionSheet(title: String, subtitle: String? = null, actions: List<SheetAction>, onDismiss: () -> Unit, extra: @Composable () -> Unit = {}) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Ink.pen,
        contentColor = Ink.text,
        dragHandle = { Box(Modifier.padding(top = 10.dp, bottom = 6.dp).width(36.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Ink.rule)) },
    ) {
        ActionSheetContent(title, subtitle, actions, Modifier.navigationBarsPadding(), extra)
    }
}

/** What [ActionSheet] shows, without its window (also for snapshots). */
@Composable
fun ActionSheetContent(title: String, subtitle: String?, actions: List<SheetAction>, modifier: Modifier = Modifier, extra: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).then(modifier).padding(bottom = 12.dp)) {
        Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
            Text(title, style = Type.title, color = Ink.text)
            subtitle?.let { Text(it, style = Type.small, color = Ink.dust) }
        }
        actions.forEach { a ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .then(
                        if (a.on == null) Modifier.clickable(role = Role.Button) { a.run() }
                        else Modifier.toggleable(a.on, role = Role.Switch) { a.run() },
                    )
                    .padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(a.label, style = Type.body.copy(fontWeight = Type.label.fontWeight), color = if (a.danger) Ink.red else Ink.text)
                    a.detail?.let { Text(it, style = Type.small, color = Ink.dust) }
                }
                if (a.on != null) {
                    Spacer(Modifier.width(16.dp))
                    Switch(
                        a.on, onCheckedChange = null,  // the whole row turns it
                        colors = SwitchDefaults.colors(
                            uncheckedThumbColor = Ink.dust, uncheckedTrackColor = Ink.night, uncheckedBorderColor = Ink.dust,
                        ),
                    )
                }
            }
        }
        extra()
    }
}

/** Picks what to run: a known program, or a command of your own. */
@Composable
fun ProgramSheet(title: String, subtitle: String, onPick: (Program) -> Unit, onDismiss: () -> Unit) {
    var custom by remember { mutableStateOf("") }
    ActionSheet(
        title = title,
        subtitle = subtitle,
        actions = PROGRAMS.map { p -> SheetAction(p.label, p.argv?.joinToString(" ") ?: "The Mac's shell") { onPick(p) } },
        onDismiss = onDismiss,
    ) {
        Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
            Field("Or a command", custom, { custom = it }, "npm run dev", style = Type.body.copy(fontFamily = JetBrains), onDone = {
                custom.trim().takeIf { it.isNotEmpty() }?.let { onPick(Program(it, it.split(Regex("\\s+")))) }
            })
            Spacer(Modifier.height(10.dp))
            PrimaryButton("Run it", enabled = custom.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                onPick(Program(custom.trim(), custom.trim().split(Regex("\\s+"))))
            }
        }
    }
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ink.pen,
        title = { Text(title, style = Type.title, color = Ink.text) },
        text = { Text(text, style = Type.body, color = Ink.dust) },
        confirmButton = { QuietButton(confirm, color = Ink.red, onClick = onConfirm) },
        dismissButton = { QuietButton("Keep it", color = Ink.text, onClick = onDismiss) },
    )
}

@Composable
fun RenameDialog(current: String, onRename: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ink.pen,
        title = { Text("Rename the tab", style = Type.title, color = Ink.text) },
        text = { Field("Name", name, { name = it }, "Empty: its number again", onDone = { onRename(name.trim()) }) },
        confirmButton = { QuietButton("Rename", color = Ink.text) { onRename(name.trim()) } },
        dismissButton = { QuietButton("Cancel", onClick = onDismiss) },
    )
}

/**
 * Everything you can do to an agent's pane and tab, from a sheet. Steps that
 * need more (what to run in a split, confirming a close, a new name) open
 * their own sheet or dialog. [onClosed] runs after its pane or tab is gone.
 */
@Composable
fun PaneActions(
    api: Api,
    agent: Agent,
    scope: CoroutineScope,  // the caller's: the sheet is gone by the time the Mac answers
    onDismiss: () -> Unit,
    onProblem: (String) -> Unit,
    onClosed: () -> Unit = {},
    pins: Pins? = null,  // pin it or its tab on top of the herd
) {
    var step by remember { mutableStateOf("menu") }  // menu, split-right, split-down, close-pane, close-tab, rename
    fun act(done: () -> Unit = {}, block: suspend () -> Unit) {
        onDismiss()
        scope.launch { runCatching { block() }.onSuccess { done() }.onFailure { onProblem(it.advice()) } }
    }
    // A herdr CLI pane: herdr's own methods; a split there opens a shell.
    val cli = agent.cli
    when (step) {
        "menu" -> ActionSheet(
            title = agent.title, subtitle = paneWhere(agent), onDismiss = onDismiss,
            actions = paneMenu(agent, pins?.agentPinned(agent), pins?.tabPinned(agent)) { pick ->
                when (pick) {
                    "pin" -> { pins?.toggleAgent(agent); onDismiss() }
                    "pin-tab" -> { pins?.toggleTab(agent); onDismiss() }
                    "show" -> act { if (cli) api.herdrShow(agent.tabId, agent.spaceId) else api.showTab(agent.tabId, agent.spaceId) }
                    "zoom" -> act { api.zoom(agent.pane) }
                    "split-right", "split-down" -> if (cli) act { api.herdrSplit(agent.pane, pick.removePrefix("split-")) } else step = pick
                    else -> step = pick
                }
            },
        )
        "split-right", "split-down" -> ProgramSheet(
            title = if (step == "split-right") "Split right" else "Split down",
            subtitle = "In the folder ${agent.title} is in.",
            onPick = { p -> act { api.split(agent.pane, if (step == "split-right") "right" else "down", p.argv) } },
            onDismiss = onDismiss,
        )
        "rename" -> RenameDialog(agent.tabName.takeUnless { it.matches(Regex("\\d+")) } ?: "", { name ->
            act { if (cli) api.herdrRenameTab(agent.tabId, name) else api.renameTab(agent.tabId, name) }
        }, onDismiss)
        "close-pane" -> ConfirmDialog(
            "Close this pane?", "${agent.title} (${agent.terminal}) ends, and its pane leaves Tab ${agent.tabName}.", "Close pane",
            onConfirm = { act(onClosed) { if (cli) api.herdrClosePane(agent.pane) else api.closePane(agent.pane) } }, onDismiss = onDismiss,
        )
        "close-tab" -> ConfirmDialog(
            "Close Tab ${agent.tabName}?", "Every terminal in it ends, ${agent.title} included.", "Close tab",
            onConfirm = { act(onClosed) { if (cli) api.herdrCloseTab(agent.tabId) else api.closeTab(agent.tabId) } }, onDismiss = onDismiss,
        )
    }
}

/** Where a pane is, under its name in the sheet: "tego · Tab 1 · t12", or "api / Tab 2 · herdr:wF:p2". */
fun paneWhere(agent: Agent): String =
    if (agent.cli) "${agent.spaceName} / Tab ${agent.tabName} · ${agent.terminal}"
    else "${agent.title} · Tab ${agent.tabName} · ${agent.terminal}"

/**
 * The pane sheet's actions; [onPick] gets which: pin, pin-tab, show,
 * split-right, split-down, zoom, rename, close-pane, close-tab. A herdr CLI
 * pane has no zoom, and its splits open a shell at once. Pin and pin-tab
 * when [pinned] and [tabPinned] are known (true: they unpin).
 */
fun paneMenu(agent: Agent, pinned: Boolean? = null, tabPinned: Boolean? = null, onPick: (String) -> Unit): List<SheetAction> =
    pinActions(agent, pinned, tabPinned, onPick) + paneActions(agent, onPick)

private fun pinActions(agent: Agent, pinned: Boolean?, tabPinned: Boolean?, onPick: (String) -> Unit): List<SheetAction> {
    val tab = if (agent.tabName.all(Char::isDigit)) "Tab ${agent.tabName}" else agent.tabName
    return listOfNotNull(
        pinned?.let {
            if (it) SheetAction("Unpin", "Back among the rest of the herd") { onPick("pin") }
            else SheetAction("Pin to top", "Keep it at the top of the herd") { onPick("pin") }
        },
        tabPinned?.let {
            if (it) SheetAction("Unpin $tab", "Its terminals go back among the rest") { onPick("pin-tab") }
            else SheetAction("Pin $tab", "Every terminal in it at the top, new ones too") { onPick("pin-tab") }
        },
    )
}

private fun paneActions(agent: Agent, onPick: (String) -> Unit): List<SheetAction> = if (agent.cli) listOf(
    SheetAction("Show in herdr", "Bring this tab up in herdr on the Mac") { onPick("show") },
    SheetAction("Split right", "A new shell beside this pane") { onPick("split-right") },
    SheetAction("Split down", "A new shell under this pane") { onPick("split-down") },
    SheetAction("Rename tab") { onPick("rename") },
    // Its name is its terminal's title (often what it works on): the program says it better.
    SheetAction("Close pane", "Ends ${if (agent.app == "shell") "the shell" else agent.app} in it", danger = true) { onPick("close-pane") },
    SheetAction("Close tab", "Ends every pane in Tab ${agent.tabName}", danger = true) { onPick("close-tab") },
) else listOf(
    SheetAction("Show on Mac", "Bring this tab up in the Herdr window") { onPick("show") },
    SheetAction("Split right", "A new pane beside this one") { onPick("split-right") },
    SheetAction("Split down", "A new pane under this one") { onPick("split-down") },
    SheetAction("Zoom", "Show only this pane in its tab, or all again") { onPick("zoom") },
    SheetAction("Rename tab") { onPick("rename") },
    SheetAction("Close pane", "Ends ${agent.title} in it", danger = true) { onPick("close-pane") },
    SheetAction("Close tab", "Ends every terminal in Tab ${agent.tabName}", danger = true) { onPick("close-tab") },
)

/** Starts a new tab running the program you pick. */
@Composable
fun NewTabSheet(api: Api, scope: CoroutineScope, onDismiss: () -> Unit, onProblem: (String) -> Unit) {
    ProgramSheet(
        title = "New tab",
        subtitle = "In the folder of the terminal focused on the Mac.",
        onPick = { p ->
            onDismiss()
            scope.launch { runCatching { api.newTab(p.argv) }.onFailure { onProblem(it.advice()) } }
        },
        onDismiss = onDismiss,
    )
}

