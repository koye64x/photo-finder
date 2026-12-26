package app.photofinder

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import app.photofinder.core.ml.Match
import app.photofinder.core.storage.PhotoId
import app.photofinder.feature.session.ViewerHint
import app.photofinder.feature.session.ViewerSessionState

/** One guest: camera, search, found photos. */
@Composable
internal fun GuestScreen(
    guest: GuestState,
    model: AppModel,
    onRetry: () -> Unit,
) {
    when (guest) {
        GuestState.Preparing -> BusyScreen("Готовим камеру…") { CancelButton(model) }
        is GuestState.Recognizing -> RecognizingScreen(guest.session, model, onRetry)
        is GuestState.Results -> ResultsScreen(guest, model)
        GuestState.Failed -> RetryScreen("Не получилось найти фото", model, onRetry)
    }
}

@Composable
private fun RecognizingScreen(
    session: ViewerSessionState,
    model: AppModel,
    onRetry: () -> Unit,
) {
    when (session) {
        is ViewerSessionState.Looking -> {
            CenteredScreen {
                Title(session.hint.message())
                LinearProgressIndicator(progress = { session.collected.toFloat() / session.required })
                CancelButton(model)
            }
        }

        ViewerSessionState.CameraUnavailable -> {
            RetryScreen("Камера недоступна. Проверьте, что приложению разрешён доступ к камере", model, onRetry)
        }

        else -> {
            BusyScreen("Ищем ваши фото…") { CancelButton(model) }
        }
    }
}

private fun ViewerHint?.message(): String =
    when (this) {
        ViewerHint.LOOK_AT_CAMERA -> "Посмотрите в камеру"
        ViewerHint.COME_CLOSER -> "Подойдите ближе"
        ViewerHint.HOLD_STILL -> "Не двигайтесь"
        null -> "Отлично, смотрите в камеру"
    }

@Composable
private fun CancelButton(model: AppModel) {
    OutlinedButton(onClick = model::finishGuest) { Text("Отмена") }
}

@Composable
private fun RetryScreen(
    message: String,
    model: AppModel,
    onRetry: () -> Unit,
) {
    CenteredScreen {
        Title(message)
        Button(onClick = onRetry) { Text("Попробовать ещё раз") }
        CancelButton(model)
    }
}

@Composable
private fun ResultsScreen(
    results: GuestState.Results,
    model: AppModel,
) {
    val photos = results.photos
    Box {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Title(if (photos.sure.isEmpty() && photos.maybe.isEmpty()) "Фото с вами не нашлись" else "Ваши фото")
                Button(onClick = model::finishGuest) { Text("Готово") }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 180.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                photoGroup("Точно вы", photos.sure, results.images, model::openPhoto)
                photoGroup("Возможно, это вы", photos.maybe, results.images, model::openPhoto)
            }
        }
        results.opened?.let { PhotoViewer((photos.sure + photos.maybe).map(Match<PhotoId>::key), it, results, model) }
    }
}

private fun LazyGridScope.photoGroup(
    title: String,
    photos: List<Match<PhotoId>>,
    images: PhotoImages,
    onOpen: (PhotoId) -> Unit,
) {
    if (photos.isEmpty()) return
    item(span = { GridItemSpan(maxLineSpan) }) {
        Text("$title: ${photos.size}", style = MaterialTheme.typography.titleLarge)
    }
    items(photos, key = { it.key.value }) { match ->
        Photo(
            id = match.key,
            load = images::thumbnail,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { onOpen(match.key) },
        )
    }
}

/** One photo on the whole screen; swiping goes through all found photos. */
@Composable
private fun PhotoViewer(
    photos: List<PhotoId>,
    opened: PhotoId,
    results: GuestState.Results,
    model: AppModel,
) {
    val pager = rememberPagerState(initialPage = photos.indexOf(opened).coerceAtLeast(0)) { photos.size }
    // Clickable without a ripple target of its own: taps must not reach the grid below.
    Box(modifier = Modifier.fillMaxSize().background(Color.Black).clickable(onClick = model::closePhoto)) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
            Photo(photos[page], results.images::fullScreen, ContentScale.Fit, Modifier.fillMaxSize())
        }
        Button(onClick = model::closePhoto, modifier = Modifier.align(Alignment.TopEnd).padding(16.dp)) {
            Text("Закрыть")
        }
    }
}

private sealed interface PhotoLoad {
    data object Loading : PhotoLoad

    data class Ready(
        val image: ImageBitmap?,
    ) : PhotoLoad
}

@Composable
private fun Photo(
    id: PhotoId,
    load: suspend (PhotoId) -> ImageBitmap?,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
) {
    val state by produceState<PhotoLoad>(PhotoLoad.Loading, id) { value = PhotoLoad.Ready(load(id)) }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when (val current = state) {
            PhotoLoad.Loading -> {
                CircularProgressIndicator()
            }

            is PhotoLoad.Ready -> {
                if (current.image == null) {
                    Text("Фото не открывается", color = Color.Gray)
                } else {
                    Image(current.image, contentDescription = null, Modifier.fillMaxSize(), contentScale = contentScale)
                }
            }
        }
    }
}
