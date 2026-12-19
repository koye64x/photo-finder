package app.photofinder.core.camera

import android.Manifest
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real frames from the front camera (on the emulator: the virtual scene or a webcam). */
@RunWith(AndroidJUnit4::class)
class CameraXFrameSourceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var owner: TestLifecycleOwner

    @Before
    fun setUp() =
        runBlocking {
            // The feature flag is not enough: an emulator whose webcam is missing declares it but has no front camera
            // (start it with `-camera-front emulated` then).
            val cameras = context.getSystemService(CameraManager::class.java)
            assumeTrue(
                "No front camera",
                cameras.cameraIdList.any {
                    cameras.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] ==
                        CameraCharacteristics.LENS_FACING_FRONT
                },
            )
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
            owner = withContext(Dispatchers.Main) { TestLifecycleOwner() }
        }

    @After
    fun tearDown() =
        runBlocking {
            if (::owner.isInitialized) withContext(Dispatchers.Main) { owner.destroy() }
        }

    // Real camera callbacks arrive in real time: runBlocking, not runTest.
    @Test
    fun deliversUprightRgbFramesAndReleasesTheCamera() =
        runBlocking<Unit> {
            val source = CameraXFrameSource(context, owner)

            val frames = withTimeout(TIMEOUT_MS) { source.frames().take(3).toList() }

            for (frame in frames) {
                assertEquals(frame.width * frame.height * 3, frame.pixels.size)
                assertTrue(frame.width in 160..1920 && frame.height in 160..1920, frame.toString())
            }
            assertTrue(frames.zipWithNext().all { (a, b) -> b.timestampMillis > a.timestampMillis })
            // Collection ended and unbound the camera: a second collection opens it again.
            withTimeout(TIMEOUT_MS) { source.frames().take(1).toList() }
        }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }

        override val lifecycle: Lifecycle get() = registry

        fun destroy() {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}
