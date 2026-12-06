package idv.markkuo.cscblebridge.service.ant

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Keeps one ANT+ search/connection alive. Android-free, so it can be unit tested.
 *
 * - [start] opens a wildcard search (device number 0);
 * - [onConnected] remembers the device, so a later retry reconnects to the same sensor;
 * - [onLost] (search timeout, signal lost) closes the old handle and reopens it after
 *   [retryDelayMs]; at most one retry is pending at a time;
 * - after [stop] nothing is reopened.
 *
 * Locking: handle work ([open], close) runs under this object's monitor; [onLost] and
 * [onConnected] never wait for it, because the ANT+ plugin may deliver them while a
 * close() is in progress.
 */
class SearchKeeper(
        private val executor: ScheduledExecutorService,
        private val retryDelayMs: Long,
        private val open: (deviceNumber: Int) -> AutoCloseable
) {
    private val pendingLock = Any()
    private var pending: ScheduledFuture<*>? = null
    private var handle: AutoCloseable? = null

    @Volatile
    var active = false
        private set

    @Volatile
    var deviceNumber = 0
        private set

    @Synchronized
    fun start() {
        stop()
        deviceNumber = 0
        active = true
        handle = open(0)
    }

    fun stop() {
        active = false
        synchronized(pendingLock) {
            pending?.cancel(false)
            pending = null
        }
        synchronized(this) {
            closeQuietly(handle)
            handle = null
        }
    }

    fun onConnected(deviceNumber: Int) {
        if (active && deviceNumber > 0) this.deviceNumber = deviceNumber
    }

    fun onLost() {
        synchronized(pendingLock) {
            if (!active || pending != null) return
            pending = executor.schedule({ retry() }, retryDelayMs, TimeUnit.MILLISECONDS)
        }
    }

    // While the retry runs, [pending] stays set: a "lost" event delivered by closing the old
    // handle must not schedule yet another retry.
    @Synchronized
    private fun retry() {
        try {
            if (!active) return
            closeQuietly(handle)
            handle = null
            if (!active) return
            handle = open(deviceNumber)
        } finally {
            synchronized(pendingLock) { pending = null }
        }
    }

    private fun closeQuietly(h: AutoCloseable?) {
        try {
            h?.close()
        } catch (e: Exception) {
            // A failing close must not stop the reconnect logic.
        }
    }
}
