package app.photofinder.feature.session

import app.photofinder.core.camera.CameraFrame
import app.photofinder.core.camera.CameraUnavailableException
import app.photofinder.core.camera.FrameSource
import app.photofinder.core.camera.ListFrameSource
import app.photofinder.core.db.InMemoryFaceIndex
import app.photofinder.core.db.IndexedFace
import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.DetectedFace
import app.photofinder.core.ml.FaceAnalyzer
import app.photofinder.core.ml.FaceDetector
import app.photofinder.core.ml.FaceEmbedder
import app.photofinder.core.ml.FaceEmbedding
import app.photofinder.core.ml.MatchThresholds
import app.photofinder.core.ml.PhotoDecoder
import app.photofinder.core.ml.Point
import app.photofinder.core.ml.RgbImage
import app.photofinder.core.storage.PhotoFolder
import app.photofinder.core.storage.PhotoId
import app.photofinder.core.storage.PhotoRef
import app.photofinder.feature.session.ViewerSessionState.CameraUnavailable
import app.photofinder.feature.session.ViewerSessionState.Found
import app.photofinder.feature.session.ViewerSessionState.Looking
import app.photofinder.feature.session.ViewerSessionState.Searching
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Frames are solid images: the red channel is the person (0 = nobody), the green one the face size in pixels. */
class ViewerSessionTest {
    private val config = ViewerSessionConfig(requiredFrames = 3, minFaceFraction = 0.25f, samePersonSimilarity = 0.4f)

    private val decoder =
        object : PhotoDecoder {
            override suspend fun decode(
                bytes: ByteArray,
                maxSide: Int,
            ) = error("Camera frames are not decoded")
        }

    private val detector =
        object : FaceDetector {
            override suspend fun detect(image: RgbImage): List<DetectedFace> {
                if (image.pixels[0].toInt() == NOBODY) return emptyList()
                val size = image.pixels[1].toFloat()
                val landmarks = LANDMARKS.map { (x, y) -> Point(x * size, y * size) }
                return listOf(DetectedFace(BoundingBox(0f, 0f, size, size), landmarks, 1f))
            }
        }

    private val embedder =
        object : FaceEmbedder {
            override suspend fun embed(alignedFace: RgbImage): FaceEmbedding {
                val center = (alignedFace.height / 2 * alignedFace.width + alignedFace.width / 2) * RgbImage.CHANNELS
                return embeddingOf(alignedFace.pixels[center].toInt())
            }
        }

    private fun embeddingOf(person: Int) = FaceEmbedding.of(FloatArray(3) { if (it == person) 1f else 0f })

    private fun frame(
        person: Int,
        faceSize: Int = 80,
    ): CameraFrame {
        val color = byteArrayOf(person.toByte(), faceSize.toByte(), 0)
        return CameraFrame(SIDE, SIDE, 0, ByteArray(SIDE * SIDE * RgbImage.CHANNELS) { color[it % color.size] })
    }

    private class FakeFolder(
        private val photos: List<PhotoRef>,
    ) : PhotoFolder {
        override val availability = flowOf(true)

        override suspend fun isAvailable() = true

        override suspend fun listPhotos() = photos

        override suspend fun readPhoto(id: PhotoId) = error("A session does not read photos")
    }

    private suspend fun TestScope.session(camera: FrameSource): ViewerSession {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val index = InMemoryFaceIndex()
        for (person in listOf(ALICE, BOB)) {
            val photo = PhotoRef(PhotoId("$person.jpg"), 1, 1)
            index.put(photo, listOf(IndexedFace(photo.id, BoundingBox(0f, 0f, 1f, 1f), embeddingOf(person))))
        }
        return ViewerSession(
            camera,
            FaceAnalyzer(decoder, detector, embedder, dispatcher = dispatcher),
            FindMyPhotos(index, MatchThresholds(sure = 0.9f, maybe = 0.6f), dispatcher),
            FakeFolder(index.indexedPhotos().values.map { it.photo }),
            config,
        )
    }

    private fun Found.names() = photos.sure.map { it.key.value }

    @Test
    fun recognizesViewerWithHintsAndFindsPhotos() =
        runTest {
            val frames =
                listOf(frame(NOBODY), frame(ALICE, faceSize = 45), frame(ALICE), frame(NOBODY)) +
                    List(2) { frame(ALICE) }

            val states = session(ListFrameSource(frames)).run().toList()

            assertEquals(
                listOf(
                    Looking(ViewerHint.LOOK_AT_CAMERA, 0, 3),
                    Looking(ViewerHint.LOOK_AT_CAMERA, 0, 3),
                    Looking(ViewerHint.COME_CLOSER, 0, 3),
                    Looking(null, 1, 3),
                    Looking(ViewerHint.LOOK_AT_CAMERA, 1, 3),
                    Looking(null, 2, 3),
                    Looking(null, 3, 3),
                    Searching,
                ),
                states.dropLast(1),
            )
            assertEquals(listOf("$ALICE.jpg"), assertIs<Found>(states.last()).names())
        }

    @Test
    fun startsOverWhenAnotherPersonTakesThePlace() =
        runTest {
            val frames = List(2) { frame(ALICE) } + List(3) { frame(BOB) }

            val states = session(ListFrameSource(frames)).run().toList()

            assertEquals(listOf(0, 1, 2, 1, 2, 3), states.filterIsInstance<Looking>().map { it.collected })
            assertEquals(listOf("$BOB.jpg"), assertIs<Found>(states.last()).names())
        }

    @Test
    fun cameraIsReleasedBeforeSearch() =
        runTest {
            var released = false
            val endless =
                object : FrameSource {
                    override fun frames(): Flow<CameraFrame> =
                        flow { while (true) emit(frame(ALICE)) }.onCompletion { released = true }
                }

            session(endless).run().first {
                if (it is Looking) assertEquals(false, released)
                it is Searching
            }

            assertTrue(released)
        }

    @Test
    fun reportsUnavailableCamera() =
        runTest {
            val broken =
                object : FrameSource {
                    override fun frames(): Flow<CameraFrame> = flow { throw CameraUnavailableException("No camera") }
                }

            assertEquals(CameraUnavailable, session(broken).run().toList().last())
            assertEquals(CameraUnavailable, session(ListFrameSource(listOf(frame(ALICE)))).run().toList().last())
        }

    private companion object {
        const val SIDE = 200
        const val NOBODY = 0
        const val ALICE = 1
        const val BOB = 2

        /** Eyes, nose and mouth corners as fractions of the face box. */
        val LANDMARKS = listOf(0.3f to 0.4f, 0.7f to 0.4f, 0.5f to 0.6f, 0.35f to 0.8f, 0.65f to 0.8f)
    }
}
