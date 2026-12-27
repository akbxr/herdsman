package dev.akbxr.herdsman

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.HttpURLConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// What a screen shows is followed, not polled: the phone says which version
// it has, and the Mac holds the request until there is another (server/follow.go).
// Nothing travels while nothing happens, and what does is here a trip later.

/** How long the Mac may hold a request of a screen, in seconds. */
const val HOLD_S = 25

/** What an answer says of the next request. */
enum class Heard {
    /** Something new: ask again in a moment, so that a burst comes as one. */
    News,
    /** The Mac held it and nothing happened: ask again now. */
    Nothing,
    /** A Mac from before holds nothing: ask again later. */
    AtOnce,
    /** That was all there was to ask. */
    Enough,
}

private const val GAP_MS = 400L
private const val RETRY_MAX_MS = 8_000L

/**
 * Asks again and again, as the answers say, until cancelled (or [Heard.Enough]).
 * [every]: the pause for a Mac that doesn't hold requests. Failures are told
 * and tried again, less and less often; one of a request that was being held
 * says little of the Mac (the connection died on the way), so that is only
 * told when the next one fails too.
 */
suspend fun follow(every: () -> Long, onFailure: (Exception) -> Unit, ask: suspend () -> Heard) {
    var failures = 0
    var held = false  // the last answer came from a Mac that holds requests
    while (true) {
        val began = System.nanoTime()
        fun took() = (System.nanoTime() - began) / 1_000_000
        val heard = try {
            ask()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures++
            if (failures == 1 && held && took() > 3000) continue
            onFailure(e)
            delay((1000L shl (failures - 1).coerceAtMost(4)).coerceAtMost(RETRY_MAX_MS))
            continue
        }
        failures = 0
        held = heard != Heard.AtOnce
        when (heard) {
            Heard.News -> delay(GAP_MS)
            Heard.Nothing -> if (took() < 1000) delay(GAP_MS)  // not held after all: never in a tight loop
            Heard.AtOnce -> delay(every())
            Heard.Enough -> return
        }
    }
}

/**
 * Runs [block] while the app is on screen, from the start again each time it
 * comes back or a key changes. Straight from the lifecycle: it stops with the
 * screen, not at the next composition (a stopped app may not compose).
 */
@Composable
fun WhileOnScreen(vararg keys: Any?, block: suspend CoroutineScope.() -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, *keys) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED, block) }
}

/**
 * Runs a request ([block], which blocks) off the main thread, and closes its
 * connection when the coroutine is cancelled: a read can't be interrupted, and
 * a held one would go on for half a minute, on the phone and on the Mac.
 */
internal suspend fun <T> abortable(c: HttpURLConnection, block: () -> T): T = suspendCancellableCoroutine { cont ->
    val io = Dispatchers.IO.asExecutor()
    cont.invokeOnCancellation { io.execute { runCatching { c.disconnect() } } }  // from any thread, but not the main one
    io.execute {
        val result = runCatching {
            if (!cont.isActive) throw CancellationException()
            c.connect()
            // Cancelled while it connected: there was nothing to close yet.
            if (!cont.isActive) throw CancellationException()
            block()
        }
        runCatching { c.disconnect() }
        result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
    }
}
