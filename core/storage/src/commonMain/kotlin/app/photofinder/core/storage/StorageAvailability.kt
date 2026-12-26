package app.photofinder.core.storage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** What the platform reports about the storage of a photo folder, in the order it happened. */
internal enum class StorageEvent {
    /** Events are being delivered from now on: time for the first check. */
    WATCHING,

    /** The storage was mounted. The folder may still take a moment to become readable. */
    INSERTED,

    /** The storage is being ejected or is already gone. */
    GONE,
}

/** How often and how many times to check a storage that was just inserted but is not readable yet. */
internal class ProbeRetry(
    val attempts: Int = 40,
    val interval: Duration = 250.milliseconds,
)

/**
 * [PhotoFolder.availability] from platform [events] (which must not drop any) and [probe], a check whether the folder
 * is readable now.
 *
 * - An eject is reported at once, even while a slow [probe] is running. The result of that probe is dropped: it is
 *   about the storage before the eject.
 * - After an insert the check is repeated ([retry]) until the folder is readable.
 * - A slow collector never misses an eject, even if the storage is already back: it gets `false`, then `true`. An
 *   insert that is already outdated by a later eject is not delivered.
 *
 * Events are handled and [probe] is called in [context], not in the collector's one.
 */
internal fun storageAvailability(
    events: Flow<StorageEvent>,
    context: CoroutineContext,
    retry: ProbeRetry = ProbeRetry(),
    probe: suspend () -> Boolean,
): Flow<Boolean> =
    flow {
        coroutineScope {
            val changes = Channel<Boolean>(Channel.UNLIMITED)
            launch(context) {
                AvailabilityTracker(this, retry, probe, changes).follow(events)
            }
            emitWithoutLosingEjects(changes)
        }
    }.distinctUntilChanged()

/** One coroutine handles events and check results in turn, so an outdated result cannot slip in after an eject. */
private class AvailabilityTracker(
    private val scope: CoroutineScope,
    private val retry: ProbeRetry,
    private val probe: suspend () -> Boolean,
    private val changes: Channel<Boolean>,
) {
    private sealed interface Signal {
        class Event(
            val event: StorageEvent,
        ) : Signal

        class Probed(
            val check: Job,
            val available: Boolean,
        ) : Signal
    }

    private val signals = Channel<Signal>(Channel.UNLIMITED)
    private var check: Job? = null
    private var sawEvent = false

    suspend fun follow(events: Flow<StorageEvent>) {
        scope.launch { events.collect { signals.send(Signal.Event(it)) } }
        for (signal in signals) {
            when (signal) {
                is Signal.Event -> onEvent(signal.event)
                is Signal.Probed -> if (signal.check === check) changes.send(signal.available)
            }
        }
    }

    private suspend fun onEvent(event: StorageEvent) {
        // An eject reported before the first check started is newer than the request for that check.
        if (event == StorageEvent.WATCHING && sawEvent) return
        sawEvent = true
        // Not joined: a probe blocked on the storage must not hold up the eject.
        check?.cancel()
        check = null
        if (event == StorageEvent.GONE) changes.send(false) else check = startCheck()
    }

    private fun startCheck(): Job =
        scope.launch {
            val self = checkNotNull(coroutineContext[Job])
            repeat(retry.attempts) {
                val available = probe()
                signals.send(Signal.Probed(self, available))
                if (available) return@launch
                delay(retry.interval)
            }
        }
}

/** Emits [changes], merging those that piled up while the collector was busy: a pending `false` always goes first. */
private suspend fun FlowCollector<Boolean>.emitWithoutLosingEjects(changes: ReceiveChannel<Boolean>) {
    var gone = false
    var back = false

    fun add(available: Boolean) {
        if (!available) gone = true
        back = available
    }
    while (true) {
        if (!gone && !back) add(changes.receive())
        while (true) add(changes.tryReceive().getOrNull() ?: break)
        if (gone) {
            gone = false
            emit(false)
        } else {
            back = false
            emit(true)
        }
    }
}
