package app.photofinder

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Root composable shared by Android, iOS and desktop. [model] is null while the shell loads the ML models.
 * [onPickFolder] opens the system folder picker; [onFindMyPhotos] asks for the camera permission if needed and calls
 * [AppModel.startGuest].
 */
@Composable
fun App(
    model: AppModel?,
    onPickFolder: () -> Unit,
    onFindMyPhotos: () -> Unit,
) {
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.safeDrawingPadding()) {
                if (model == null) {
                    BusyScreen("Загрузка…")
                } else {
                    val state by model.state.collectAsState()
                    when (val guest = state.guest) {
                        null -> OrganizerScreen(state, model, onPickFolder, onFindMyPhotos)
                        else -> GuestScreen(guest, model, onFindMyPhotos)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CenteredScreen(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

@Composable
internal fun BusyScreen(
    text: String,
    content: @Composable ColumnScope.() -> Unit = {},
) {
    CenteredScreen {
        CircularProgressIndicator()
        Title(text)
        content()
    }
}

@Composable
internal fun Title(text: String) {
    Text(text, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
}
