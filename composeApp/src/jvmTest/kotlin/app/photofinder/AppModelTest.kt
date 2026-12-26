package app.photofinder

import app.cash.sqldelight.db.SqlDriver
import app.photofinder.core.camera.CameraFrame
import app.photofinder.core.camera.CameraUnavailableException
import app.photofinder.core.camera.FrameSource
import app.photofinder.core.db.IndexedPhoto
import app.photofinder.core.db.openInMemoryFaceIndexDriver
import app.photofinder.core.keys.FolderId
import app.photofinder.core.keys.InMemoryKeyBlobStore
import app.photofinder.core.keys.JavaSecureRandomBytes
import app.photofinder.core.keys.SoftwareKeyWrapper
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.DetectedFace
import app.photofinder.core.ml.EmbeddingSpace
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.FaceDetector
import app.photofinder.core.ml.FaceEmbedder
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.MatchThresholds
import app.photofinder.core.ml.PhotoDecoder
import app.photofinder.core.ml.Point
import app.photofinder.core.ml.RgbImage
import app.photofinder.core.storage.ContentFingerprint
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoNotFoundException
import app.photofinder.core.storage.PhotoRef
import app.photofinder.feature.folder.FolderController
import app.photofinder.feature.folder.FolderState
import app.photofinder.feature.folder.FolderStorage
import app.photofinder.feature.indexing.IndexingStatus
import app.photofinder.feature.session.ViewerSessionState
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A photo is one byte, the person on it; every image is solid in that value, with one large face. */
class AppModelTest {
    private val storage = FakeStorage(mutableMapOf("alice.jpg" to ALICE, "bob.jpg" to BOB))
    private val camera = FakeCamera()

    private fun TestScope.model() =
        AppModel(
            backgroundScope,
            FolderController(SPACE, SoftwareKeyWrapper(), JavaSecureRandomBytes(), backgroundScope),
            FacePipeline(
                FakeFaces,
                FaceAnalyzer(FakeFaces, FakeFaces, FakeFaces),
                SPACE,
                MatchThresholds(sure = 0.9f, maybe = 0.6f),
            ),
            camera,
        )

    private suspend fun AppModel.awaitIndexed(photos: Int) =
        state.first { it.indexing?.run { status == IndexingStatus.DONE && processed == photos } == true }

    private suspend fun AppModel.awaitResults() =
        assertIs<GuestState.Results>(state.first { it.guest is GuestState.Results }.guest)

    @Test
    fun guestFindsTheirPhotosAndIsForgotten() =
        runTest {
            val model = model()
            model.openFolder(storage)
            assertFalse(model.awaitIndexed(2).keepScreenOn)

            model.startGuest()
            val results = model.awaitResults()

            assertEquals(listOf(PhotoId("alice.jpg")), results.photos.sure.map { it.key })
            assertTrue(model.state.value.keepScreenOn)
            assertTrue(camera.released)

            model.finishGuest()
            assertNull(model.state.value.guest)
        }

    @Test
    fun photosAddedDuringASessionAreIndexedAfterIt() =
        runTest {
            val model = model()
            model.openFolder(storage)
            model.awaitIndexed(2)
            model.startGuest()
            model.awaitResults()

            storage.files["alice2.jpg"] = ALICE
            model.finishGuest()
            model.awaitIndexed(1)
            model.startGuest()

            assertEquals(
                2,
                model
                    .awaitResults()
                    .photos.sure.size,
            )
        }

    /** The click may come while the finished run is still returning; repeated, because that moment is short. */
    @Test
    fun clickRightAfterIndexingIsDoneIsNotLost() =
        runTest {
            repeat(100) {
                val storage = FakeStorage(mutableMapOf("alice.jpg" to ALICE))
                val model = model()
                model.openFolder(storage)
                model.awaitIndexed(1)

                model.indexNewPhotos()
                storage.listings.first { it == 2 }
            }
        }

    @Test
    fun ejectEndsTheSessionAndInsertIndexesAgain() =
        runTest {
            camera.person = null
            val model = model()
            model.openFolder(storage)
            model.awaitIndexed(2)
            model.startGuest()
            model.state.first { (it.guest as? GuestState.Recognizing)?.session is ViewerSessionState.Looking }

            storage.available.value = false
            val ejected = model.state.first { it.folder is FolderState.Unavailable }

            assertNull(ejected.guest)
            assertNull(ejected.indexing)

            storage.available.value = true
            model.awaitIndexed(2)
        }

    @Test
    fun brokenIndexIsReportedInsteadOfCrashing() =
        runTest {
            val model = model()
            model.openFolder(storage)
            model.awaitIndexed(2)

            storage.drivers.single().close()
            model.indexNewPhotos()
            assertFalse(model.state.first { it.indexingFailed }.keepScreenOn)

            model.startGuest()
            model.state.first { it.guest == GuestState.Failed }
        }

    @Test
    fun reportsUnavailableCameraAndTriesAgain() =
        runTest {
            camera.broken = true
            val model = model()
            model.openFolder(storage)
            model.awaitIndexed(2)

            model.startGuest()
            model.state.first { it.guest == GuestState.Recognizing(ViewerSessionState.CameraUnavailable) }

            camera.broken = false
            model.startGuest()
            model.awaitResults()
        }

    @Test
    fun backClosesThePhotoThenTheSession() =
        runTest {
            val model = model()
            model.openFolder(storage)
            model.awaitIndexed(2)
            model.startGuest()
            model.awaitResults()

            model.openPhoto(PhotoId("alice.jpg"))
            assertEquals(PhotoId("alice.jpg"), model.awaitResults().opened)
            model.back()
            assertNull(model.awaitResults().opened)
            model.back()
            assertNull(model.state.value.guest)
        }

    @Test
    fun rejectedFolderKeepsTheCurrentOne() =
        runTest {
            val model = model()
            model.openFolder(storage)
            model.awaitIndexed(2)

            model.rejectFolder()

            assertTrue(model.state.value.folderRejected)
            assertIs<FolderState.Open>(model.state.value.folder)
        }

    /** Another picture under the same name must reach the guest neither from the results nor from a new search. */
    @Test
    fun replacedPhotoIsNotShown() =
        runTest {
            val model = model()
            model.openFolder(storage)
            model.awaitIndexed(2)
            model.startGuest()
            val images = model.awaitResults().images
            assertNotNull(images.fullScreen(PhotoId("alice.jpg")))

            storage.files["alice.jpg"] = BOB
            assertNull(images.fullScreen(PhotoId("alice.jpg")))
            assertNull(images.thumbnail(PhotoId("alice.jpg")))

            storage.modified["alice.jpg"] = 2
            model.startGuest()
            assertEquals(emptyList(), model.awaitResults().photos.sure)
        }

    @Test
    fun imagesAreNullForMissingPhotos() =
        runTest {
            val indexed =
                listOf("alice.jpg", "missing.jpg").map(::PhotoId).associateWith {
                    IndexedPhoto(PhotoRef(it, 1, 1), ContentFingerprint.of(byteArrayOf(ALICE)))
                }
            val images = PhotoImages(storage.photos, indexed, FakeFaces)

            val image = assertNotNull(images.thumbnail(PhotoId("alice.jpg")))
            assertEquals(SIDE to SIDE, image.width to image.height)
            assertNull(images.fullScreen(PhotoId("missing.jpg")))
        }

    private class FakeCamera : FrameSource {
        var person: Byte? = ALICE
        var broken = false
        var released = false

        override fun frames(): Flow<CameraFrame> =
            flow {
                if (broken) throw CameraUnavailableException("No camera")
                val shown = person ?: awaitCancellation()
                while (true) emit(CameraFrame(SIDE, SIDE, 0, solid(shown).pixels))
            }.onCompletion { released = true }
    }

    private class FakeStorage(
        val files: MutableMap<String, Byte>,
    ) : FolderStorage {
        val available = MutableStateFlow(true)
        val drivers = mutableListOf<SqlDriver>()
        val listings = MutableStateFlow(0)
        val modified = mutableMapOf<String, Long>()

        override val photos =
            object : PhotoFolder {
                override val availability = available

                override suspend fun isAvailable() = available.value

                override suspend fun listPhotos() =
                    files.map { (name, _) -> PhotoRef(PhotoId(name), modified[name] ?: 1, 1) }.also { listings.value++ }

                override suspend fun readPhoto(id: PhotoId) =
                    byteArrayOf(files[id.value] ?: throw PhotoNotFoundException(id))
            }
        override val folderId = FolderId("fake")
        override val keyBlobs = InMemoryKeyBlobStore()

        override suspend fun openIndexDriver(
            fileName: String,
            key: ByteArray,
        ) = openInMemoryFaceIndexDriver().also { drivers += it }
    }

    private object FakeFaces : PhotoDecoder, FaceDetector, FaceEmbedder {
        override suspend fun decode(
            bytes: ByteArray,
            maxSide: Int,
        ) = solid(bytes.single())

        override suspend fun detect(image: RgbImage): List<DetectedFace> {
            val size = image.width.toFloat()
            val landmarks = LANDMARKS.map { (x, y) -> Point(x * size, y * size) }
            return listOf(DetectedFace(BoundingBox(0f, 0f, size, size), landmarks, 1f))
        }

        override suspend fun embed(alignedFace: RgbImage): FaceEmbedding {
            val center = (alignedFace.height / 2 * alignedFace.width + alignedFace.width / 2) * RgbImage.CHANNELS
            return FaceEmbedding.of(
                FloatArray(SPACE.dimension) {
                    if (it ==
                        alignedFace.pixels[center].toInt()
                    ) {
                        1f
                    } else {
                        0f
                    }
                },
            )
        }
    }

    private companion object {
        const val SIDE = 100
        const val ALICE: Byte = 1
        const val BOB: Byte = 2
        val SPACE = EmbeddingSpace("fake", preprocessing = 1, dimension = 3)

        /** Eyes, nose and mouth corners as fractions of the face box. */
        val LANDMARKS = listOf(0.3f to 0.4f, 0.7f to 0.4f, 0.5f to 0.6f, 0.35f to 0.8f, 0.65f to 0.8f)

        fun solid(value: Byte) = RgbImage(SIDE, SIDE, ByteArray(SIDE * SIDE * RgbImage.CHANNELS) { value })
    }
}
