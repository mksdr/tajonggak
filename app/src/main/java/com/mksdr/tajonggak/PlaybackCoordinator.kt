package com.mksdr.tajonggak

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PlaybackCoordinator {
    private val stateLock = Any()
    private val output = Mutex()
    private var scheduledRequests = 0
    private var scheduledFinished: CompletableDeferred<Unit>? = null
    private var preview: Job? = null

    /** Returns the scheduled playback completion signal if the preview is rejected. */
    fun registerPreview(job: Job): Deferred<Unit>? {
        val previous = synchronized(stateLock) {
            scheduledFinished?.let { return it }
            preview.also { preview = job }
        }
        previous?.cancel()
        return null
    }

    fun unregisterPreview(job: Job) {
        synchronized(stateLock) {
            if (preview === job) preview = null
        }
    }

    suspend fun <T> playPreview(play: suspend () -> T): T = output.withLock { play() }

    suspend fun <T> playScheduled(play: suspend () -> T): T {
        val interruptedPreview = synchronized(stateLock) {
            if (scheduledRequests == 0) scheduledFinished = CompletableDeferred()
            scheduledRequests += 1
            preview
        }
        try {
            interruptedPreview?.cancel()
            // The running player keeps output until it has finished teardown.
            return output.withLock { play() }
        } finally {
            val finished = synchronized(stateLock) {
                scheduledRequests -= 1
                if (scheduledRequests == 0) {
                    scheduledFinished.also { scheduledFinished = null }
                } else {
                    null
                }
            }
            finished?.complete(Unit)
        }
    }
}
