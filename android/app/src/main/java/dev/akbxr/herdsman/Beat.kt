package dev.akbxr.herdsman

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/**
 * The one clock of all that moves by itself (a working agent's dot, the light
 * over what runs): a short move, then a rest, over and over.
 *
 * An endless Compose animation draws the whole window on every frame of the
 * screen, 90 times a second, for one small dot, for as long as an agent works.
 * This draws a few pictures per beat, and everything moves in the same ones:
 * ten dots cost what one does. It stands still while nothing that moves shows.
 */
internal object Beat {
    const val ROUND = 2400L  // ms from one beat to the next
    const val MOVE = 1000L   // the part of it that moves; the rest is rest
    const val STEP = 100L    // ms between two pictures of the move

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var shown = 0    // how many things move on it now
    private val now = mutableFloatStateOf(0f)

    /** How far the move is now. To be read only in a layer's block or while drawing, so that nothing recomposes. */
    val place: FloatState get() = now

    /** How far the move is at [ms]: 0 at rest, up to 1 through the move. */
    fun at(ms: Long): Float = (ms % ROUND).let { if (it < MOVE) it / STEP * STEP / MOVE.toFloat() else 0f }

    /** When the picture after the one at [ms] is due: the next step, or after a rest the next beat's first. */
    fun next(ms: Long): Long {
        val t = ms % ROUND
        return ms - t + if (t < MOVE) (t / STEP + 1) * STEP else ROUND + STEP
    }

    private val step = object : Runnable {
        override fun run() {
            val ms = SystemClock.uptimeMillis()
            now.floatValue = at(ms)
            main.postAtTime(this, next(ms))
        }
    }

    /** Something that moves shows, or is gone ([leave]): it runs while any does. */
    fun join() { if (shown++ == 0) main.postAtTime(step, next(SystemClock.uptimeMillis())) }
    fun leave() { if (--shown == 0) { main.removeCallbacks(step); now.floatValue = 0f } }
}

/** [Beat.place], for something that moves on it while it shows. Null when nothing may move ([LocalShimmer]). */
@Composable
internal fun rememberBeat(): FloatState? {
    if (!LocalShimmer.current) return null
    DisposableEffect(Unit) { Beat.join(); onDispose { Beat.leave() } }
    return Beat.place
}

/**
 * Whether things may move by themselves now: the app is on screen, Android's
 * animations are on, and it isn't saving battery.
 */
@Composable
fun rememberMayMove(): Boolean {
    val context = LocalContext.current
    val onScreen = rememberOnScreen()
    var may by remember { mutableStateOf(mayMove(context)) }
    DisposableEffect(context, onScreen) {
        may = mayMove(context)  // back on screen: the settings may be others now
        val saver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { may = mayMove(c) }
        }
        if (onScreen) ContextCompat.registerReceiver(context, saver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { if (onScreen) context.unregisterReceiver(saver) }
    }
    return onScreen && may
}

private fun mayMove(context: Context): Boolean =
    animationsOn(context) && context.getSystemService(PowerManager::class.java)?.isPowerSaveMode != true

/** Whether animations are on in Android's settings. */
fun animationsOn(context: Context): Boolean =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
