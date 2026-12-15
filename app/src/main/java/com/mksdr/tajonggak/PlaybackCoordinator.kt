package com.mksdr.tajonggak

import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PlaybackCoordinator {
    private val stateLock = Any()
    private val output = Mutex()
    private var scheduledRequests = 0
    private var preview: Job? = null

    fun registerPreview(job: Job): Boolean {
        val previous = synchronized(stateLock) {
            if (scheduledRequests > 0) return false
            preview.also { preview = job }
        }
        previous?.cancel()
        return true
    }

    fun unregisterPreview(job: Job) {
        synchronized(stateLock) {
            if (preview === job) preview = null
        }
    }

    suspend fun <T> playPreview(play: suspend () -> T): T = output.withLock { play() }

    suspend fun <T> playScheduled(play: suspend () -> T): T {
        val interruptedPreview = synchronized(stateLock) {
            scheduledRequests += 1
            preview
        }
        try {
            interruptedPreview?.cancel()
            // The running player keeps output until it has finished teardown.
            return output.withLock { play() }
        } finally {
            synchronized(stateLock) { scheduledRequests -= 1 }
        }
    }
}
