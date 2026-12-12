package com.maxrave.simpmusic.viewModel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch

/** Own the entire selection, including metadata and queue insertion, until replaced. */
internal class MediaSelection {
    private val current = MutableStateFlow<Job?>(null)

    fun replace(scope: CoroutineScope, action: suspend CoroutineScope.() -> Unit) {
        val next = scope.launch(start = CoroutineStart.LAZY, block = action)
        current.getAndUpdate { next }?.cancel()
        next.invokeOnCompletion { current.compareAndSet(next, null) }
        next.start()
    }

    fun cancel() {
        current.getAndUpdate { null }?.cancel()
    }
}
