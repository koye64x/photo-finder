package app.photofinder

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.photofinder.feature.folder.FolderFailure
import app.photofinder.feature.folder.FolderState
import app.photofinder.feature.indexing.IndexingProgress
import app.photofinder.feature.indexing.IndexingStatus

/** No guest: the folder, its indexing progress and the button that starts a guest session. */
@Composable
internal fun OrganizerScreen(
    state: AppState,
    model: AppModel,
    onPickFolder: () -> Unit,
    onFindMyPhotos: () -> Unit,
) {
    when (val folder = state.folder) {
        FolderState.Closed -> {
            PickFolderScreen("Выберите папку с фото на карте памяти", state.folderRejected, onPickFolder)
        }

        is FolderState.Opening -> {
            BusyScreen("Открываем папку…")
        }

        is FolderState.Unavailable -> {
            PickFolderScreen("Вставьте карту памяти с фото", state.folderRejected, onPickFolder)
        }

        is FolderState.Failed -> {
            PickFolderScreen(folder.reason.message(), state.folderRejected, onPickFolder)
        }

        is FolderState.Open -> {
            StartScreen(state, model::indexNewPhotos, onPickFolder, onFindMyPhotos)
        }
    }
}

@Composable
private fun PickFolderScreen(
    message: String,
    rejected: Boolean,
    onPickFolder: () -> Unit,
) {
    CenteredScreen {
        Title(message)
        if (rejected) RejectedFolderMessage()
        Button(onClick = onPickFolder) { Text("Выбрать папку") }
    }
}

@Composable
private fun StartScreen(
    state: AppState,
    onIndexNewPhotos: () -> Unit,
    onPickFolder: () -> Unit,
    onFindMyPhotos: () -> Unit,
) {
    val running = state.keepScreenOn
    CenteredScreen {
        Title("Фото по лицу")
        Button(onClick = onFindMyPhotos) {
            Text("Найти мои фото", style = MaterialTheme.typography.headlineSmall)
        }
        state.indexing?.let { IndexingStatusView(it, state.indexingFailed) }
        if (state.folderRejected) RejectedFolderMessage()
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            OutlinedButton(onClick = onIndexNewPhotos, enabled = !running) { Text("Проверить новые фото") }
            OutlinedButton(onClick = onPickFolder) { Text("Другая папка") }
        }
    }
}

@Composable
private fun IndexingStatusView(
    progress: IndexingProgress,
    failed: Boolean,
) {
    val remaining = progress.remaining
    val running = progress.status == IndexingStatus.RUNNING && !failed
    if (running && remaining != null && progress.processed + remaining > 0) {
        LinearProgressIndicator(
            progress = { progress.processed.toFloat() / (progress.processed + remaining) },
            modifier = Modifier.widthIn(max = 480.dp),
        )
    }
    Text(progress.message(failed), textAlign = TextAlign.Center)
    if (progress.failed > 0) Text("Не удалось обработать фото: ${progress.failed}")
}

private fun IndexingProgress.message(failed: Boolean): String =
    when {
        failed -> "Обработка фото остановилась из-за ошибки. Попробуйте ещё раз"
        status == IndexingStatus.DONE -> "Все фото обработаны"
        status == IndexingStatus.STORAGE_UNAVAILABLE -> "Нет доступа к карте памяти"
        status == IndexingStatus.RUNNING && remaining != null -> "Обработано фото: $processed, осталось: $remaining"
        else -> "Ищем и обрабатываем новые фото…"
    }

@Composable
private fun RejectedFolderMessage() {
    Text(
        "Эта папка не на карте памяти. Выберите папку на карте microSD",
        color = MaterialTheme.colorScheme.error,
        textAlign = TextAlign.Center,
    )
}

private fun FolderFailure.message(): String =
    when (this) {
        FolderFailure.UNSUPPORTED_STORAGE -> {
            "USB-накопители не поддерживаются. Выберите папку на карте microSD"
        }

        FolderFailure.KEY_LOST -> {
            "Данные о лицах в этой папке созданы на другом устройстве или до переустановки приложения " +
                "и не читаются. Выберите другую папку"
        }

        FolderFailure.INDEX_UNREADABLE -> {
            "Данные о лицах в этой папке повреждены или созданы новой версией приложения. Выберите другую папку"
        }
    }
