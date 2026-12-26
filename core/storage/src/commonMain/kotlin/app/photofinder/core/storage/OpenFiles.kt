package app.photofinder.core.storage

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * Files of one photo folder that are open right now, so that an eject can close them: Android kills a process that
 * still holds files on a volume being unmounted. Thread-safe.
 */
internal class OpenFiles {
    private class State(
        val ejects: Int,
        val files: Set<AutoCloseable>,
    )

    private val state = MutableStateFlow(State(0, emptySet()))

    /**
     * Opens a file, reads it and closes it. Returns null if [open] does. If [closeAll] is called in the meantime, the
     * file is closed at once, even if it has only just been opened, and this throws [StorageUnavailableException].
     */
    fun <F : AutoCloseable, T : Any> read(
        open: () -> F?,
        read: (F) -> T,
    ): T? {
        val ejects = state.value.ejects
        val content =
            try {
                open()?.use { file -> if (add(file, ejects)) readAdded(file, read) else null }
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                // Reading a file closed by closeAll fails with an I/O error of the platform.
                throw if (state.value.ejects == ejects) e else ejected(e)
            }
        if (content == null && state.value.ejects != ejects) throw ejected(null)
        return content
    }

    private fun <F : AutoCloseable, T> readAdded(
        file: F,
        read: (F) -> T,
    ): T =
        try {
            read(file)
        } finally {
            remove(file)
        }

    /** Closes every open file; reads in progress fail. Files opened by later [read] calls are not affected. */
    fun closeAll() {
        val before = state.getAndUpdate { State(it.ejects + 1, emptySet()) }
        // One file that fails to close must not keep the others open.
        before.files.forEach { runCatching { it.close() } }
    }

    /** False if there was an eject since [ejects] was read: the file must not stay open. */
    private fun add(
        file: AutoCloseable,
        ejects: Int,
    ): Boolean {
        val before = state.getAndUpdate { if (it.ejects == ejects) State(ejects, it.files + file) else it }
        return before.ejects == ejects
    }

    private fun remove(file: AutoCloseable) = state.update { State(it.ejects, it.files - file) }

    private fun ejected(cause: Throwable?) = StorageUnavailableException("Storage was ejected while reading", cause)
}
