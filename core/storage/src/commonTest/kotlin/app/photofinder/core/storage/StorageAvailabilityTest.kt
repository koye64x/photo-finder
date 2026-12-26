package app.photofinder.core.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class StorageAvailabilityTest {
    private val events = Channel<StorageEvent>(Channel.UNLIMITED)
    private val seen = mutableListOf<Boolean>()
    private var probes = 0

    @Test
    fun followsEjectAndInsert() =
        runTest {
            watch { true }

            send(StorageEvent.WATCHING)
            send(StorageEvent.GONE)
            send(StorageEvent.GONE)
            send(StorageEvent.INSERTED)

            assertEquals(listOf(true, false, true), seen)
        }

    @Test
    fun ejectIsReportedWhileProbeIsStuckAndItsResultIsDropped() =
        runTest {
            val stuck = CompletableDeferred<Boolean>()
            // Not cancellable, like a blocking call to the storage provider.
            watch { withContext(NonCancellable) { stuck.await() } }
            send(StorageEvent.WATCHING)

            send(StorageEvent.GONE)
            assertEquals(listOf(false), seen)

            stuck.complete(true)
            runCurrent()
            assertEquals(listOf(false), seen)
        }

    @Test
    fun resultOfProbeBeforeQuickReinsertIsDropped() =
        runTest {
            val answers = List(2) { CompletableDeferred<Boolean>() }
            watch { withContext(NonCancellable) { answers[probes - 1].await() } }
            send(StorageEvent.WATCHING)
            send(StorageEvent.GONE)
            send(StorageEvent.INSERTED)

            answers[0].complete(true)
            runCurrent()
            assertEquals(listOf(false), seen)

            answers[1].complete(true)
            runCurrent()
            assertEquals(listOf(false, true), seen)
        }

    @Test
    fun ejectBeforeTheFirstCheckWins() =
        runTest {
            watch { true }

            send(StorageEvent.GONE)
            send(StorageEvent.WATCHING)

            assertEquals(listOf(false), seen)
        }

    @Test
    fun retriesAfterInsertUntilReadable() =
        runTest {
            watch { probes >= 4 }
            send(StorageEvent.INSERTED)
            assertEquals(listOf(false), seen)

            advanceTimeBy(10.seconds)

            assertEquals(listOf(false, true), seen)
            assertEquals(4, probes)
        }

    @Test
    fun givesUpRetryingUntilTheNextInsert() =
        runTest {
            var readable = false
            watch(ProbeRetry(attempts = 3, interval = 1.seconds)) { readable }
            send(StorageEvent.INSERTED)
            advanceTimeBy(60.seconds)
            assertEquals(3, probes)

            readable = true
            send(StorageEvent.INSERTED)

            assertEquals(listOf(false, true), seen)
        }

    @Test
    fun ejectStopsRetrying() =
        runTest {
            watch { false }
            send(StorageEvent.INSERTED)
            send(StorageEvent.GONE)

            advanceTimeBy(60.seconds)

            assertEquals(1, probes)
        }

    @Test
    fun busyCollectorStillSeesEjectBeforeReinsert() =
        runTest {
            val busy = CompletableDeferred<Unit>()
            watch(onValue = { busy.await() }) { true }
            send(StorageEvent.WATCHING)

            send(StorageEvent.GONE)
            send(StorageEvent.INSERTED)
            busy.complete(Unit)
            runCurrent()

            assertEquals(listOf(true, false, true), seen)
        }

    @Test
    fun busyCollectorDoesNotSeeAnOutdatedInsert() =
        runTest {
            val busy = CompletableDeferred<Unit>()
            watch(onValue = { busy.await() }) { true }
            send(StorageEvent.WATCHING)

            send(StorageEvent.GONE)
            send(StorageEvent.INSERTED)
            send(StorageEvent.GONE)
            busy.complete(Unit)
            runCurrent()

            assertEquals(listOf(true, false), seen)
        }

    private fun TestScope.watch(
        retry: ProbeRetry = ProbeRetry(),
        onValue: suspend () -> Unit = {},
        probe: suspend () -> Boolean,
    ) {
        val counted: suspend () -> Boolean = {
            probes++
            probe()
        }
        backgroundScope.launch {
            storageAvailability(events.receiveAsFlow(), StandardTestDispatcher(testScheduler), retry, counted)
                .collect {
                    seen += it
                    onValue()
                }
        }
    }

    private fun TestScope.send(event: StorageEvent) {
        events.trySend(event)
        runCurrent()
    }
}
