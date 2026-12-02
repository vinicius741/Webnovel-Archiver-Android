package com.vinicius741.webnovelarchiver.ui

import android.content.Context
import android.content.ContextWrapper
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Binds one render to a screen model's state: collects [flow] in [scope] and stops for good when
 * this view leaves the window (tab switch, fold, Back), so a replaced render is never updated.
 *
 * Views stay attached while the activity is in the background or the screen is off, so collection
 * also pauses whenever the activity is below STARTED and restarts on return. That stops one-second
 * tickers and per-sentence renders from waking the CPU while nobody can see them; a `StateFlow`
 * replays its latest value on return, and queued channel messages arrive then.
 *
 * [dispatcher] defaults to `Main` rather than `Main.immediate`, so a state change made while a new
 * render is being built is applied after that build finishes.
 */
internal fun <T> View.bindWhileAttached(
    scope: CoroutineScope,
    flow: Flow<T>,
    dispatcher: CoroutineDispatcher = Dispatchers.Main,
    onEach: suspend (T) -> Unit,
): Job {
    val job = scope.launchWhileVisible(context, dispatcher) { flow.collect { onEach(it) } }
    addOnAttachStateChangeListener(
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(v: View) {
                job.cancel()
                v.removeOnAttachStateChangeListener(this)
            }
        },
    )
    return job
}

/**
 * Runs [block] while the activity behind [context] is at least STARTED, cancelling it when the app
 * goes to the background and running it again on return. Without a lifecycle it simply runs.
 */
internal fun CoroutineScope.launchWhileVisible(
    context: Context,
    dispatcher: CoroutineDispatcher = Dispatchers.Main,
    block: suspend CoroutineScope.() -> Unit,
): Job {
    val lifecycle = context.lifecycleOrNull()
    return launch(dispatcher) {
        if (lifecycle == null) block() else lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED, block)
    }
}

private fun Context.lifecycleOrNull(): Lifecycle? {
    var current: Context? = this
    while (current != null) {
        if (current is LifecycleOwner) return current.lifecycle
        current = (current as? ContextWrapper)?.baseContext
    }
    return null
}
