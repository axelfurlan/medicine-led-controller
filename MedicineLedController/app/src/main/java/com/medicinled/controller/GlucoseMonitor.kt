package com.medicinled.controller

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors

/**
 * Reads the glucose from LibreLinkUp once a minute while at least one glucose card is on screen.
 * All state changes and listener calls happen on the main thread.
 */
object GlucoseMonitor {
    data class State(
        val configured: Boolean = false,
        val loading: Boolean = false,
        val reading: LibreLinkUp.Reading? = null,
        /** Current reading plus the 12-hour graph, with the per-minute values seen while the card was open. */
        val points: List<LibreLinkUp.Point> = emptyList(),
        val error: String? = null,
    )

    private const val POLL_MS = 60_000L
    private const val WINDOW_MS = 12 * 60 * 60_000L

    var state = State()
        private set

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = mutableListOf<(State) -> Unit>()
    private lateinit var appContext: Context
    private val client by lazy { LibreLinkUp(appContext) }
    private var running = false
    /** Bumped when the credentials change, so a reading still in flight for the old account is dropped. */
    private var generation = 0
    private var lastFetch = 0L
    /** False after an error that must not be retried by itself (e.g. wrong password). */
    private var autoRetry = true
    private val seen = mutableMapOf<Long, Int>()
    private val poll = Runnable { refresh() }

    fun addListener(context: Context, listener: (State) -> Unit) {
        appContext = context.applicationContext
        listeners += listener
        listener(state)
        if (listeners.size == 1) {
            val wait = (lastFetch + POLL_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            main.removeCallbacks(poll)
            if (autoRetry || !state.configured) main.postDelayed(poll, if (state.reading == null) 0 else wait)
        }
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners -= listener
        if (listeners.isEmpty()) main.removeCallbacks(poll)
    }

    /** New credentials: forget the old session and data, and read again now. */
    fun settingsChanged(context: Context) {
        appContext = context.applicationContext
        generation++
        worker.execute { client.clearSession() }
        seen.clear()
        autoRetry = true
        update(State())
        running = false
        refreshNow()
    }

    /** Shows the current data again (e.g. after the sensor duration changed). */
    fun redraw() = update(state)

    fun refreshNow() {
        autoRetry = true
        main.removeCallbacks(poll)
        refresh()
    }

    private fun refresh() {
        if (running || !::appContext.isInitialized) return
        val libre = AppSettings.loadLibre(appContext)
        if (!libre.isComplete) {
            update(State(configured = false))
            return
        }
        running = true
        update(state.copy(configured = true, loading = true))
        val gen = generation
        worker.execute {
            val result = runCatching { client.fetch(libre.email, libre.password) }
            main.post { if (gen == generation) onResult(result) }
        }
    }

    private fun onResult(result: Result<LibreLinkUp.Reading>) {
        running = false
        lastFetch = SystemClock.elapsedRealtime()
        var next: Long? = POLL_MS
        result.onSuccess { reading ->
            val now = System.currentTimeMillis()
            reading.current?.let { seen[it.time] = it.mgdl }
            seen.keys.removeAll { it < now - WINDOW_MS }
            val merged = (reading.history.associate { it.time to it.mgdl } + seen)
                .filterKeys { it >= now - WINDOW_MS }
                .map { LibreLinkUp.Point(it.key, it.value) }
                .sortedBy { it.time }
            update(State(configured = true, reading = reading, points = merged))
        }.onFailure { e ->
            val message = (e as? LibreLinkUp.LibreException)?.message ?: "Errore LibreLinkUp: ${e.javaClass.simpleName}"
            next = if (e is LibreLinkUp.LibreException) e.retryAfterMs else 5 * 60_000L
            // Keep showing the last values (with their age) under the error.
            update(state.copy(configured = true, loading = false, error = message))
        }
        autoRetry = next != null
        next?.let { if (listeners.isNotEmpty()) main.postDelayed(poll, it) }
    }

    private fun update(newState: State) {
        state = newState
        listeners.toList().forEach { it(state) }
    }
}
