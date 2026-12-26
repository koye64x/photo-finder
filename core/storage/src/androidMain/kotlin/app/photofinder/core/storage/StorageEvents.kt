package app.photofinder.core.storage

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow

/** Media broadcasts of the volume [volumeUuid]. [onEject] is called right in the receiver, before the event is sent. */
internal fun Context.storageEvents(
    volumeUuid: String,
    onEject: () -> Unit,
): Flow<StorageEvent> =
    callbackFlow {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    if (intent.data?.lastPathSegment != volumeUuid) return
                    if (intent.action == Intent.ACTION_MEDIA_MOUNTED) {
                        trySend(StorageEvent.INSERTED)
                    } else {
                        // Eject comes before the unmount, while the folder is still readable. The system kills
                        // processes that still hold files on the volume when it unmounts.
                        onEject()
                        trySend(StorageEvent.GONE)
                    }
                }
            }
        registerMediaReceiver(receiver)
        trySend(StorageEvent.WATCHING)
        awaitClose { unregisterReceiver(receiver) }
    }.buffer(Channel.UNLIMITED)

private val MEDIA_ACTIONS =
    listOf(
        Intent.ACTION_MEDIA_MOUNTED,
        Intent.ACTION_MEDIA_EJECT,
        Intent.ACTION_MEDIA_UNMOUNTED,
        Intent.ACTION_MEDIA_REMOVED,
        Intent.ACTION_MEDIA_BAD_REMOVAL,
    )

private fun Context.registerMediaReceiver(receiver: BroadcastReceiver) {
    val filter =
        IntentFilter().apply {
            MEDIA_ACTIONS.forEach(::addAction)
            addDataScheme("file")
        }
    // System broadcasts still reach a not-exported receiver.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        registerReceiver(receiver, filter)
    }
}
