package app.photofinder.tools.labeling

import app.photofinder.core.ml.BoundingBox
import app.photofinder.core.ml.FaceEmbedding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LabelingLogicTest {
    private fun vec(vararg values: Float) = FaceEmbedding.of(values)

    // Two tight groups along x and y, plus an outlier along z.
    private val a1 = vec(1f, 0.1f, 0f)
    private val a2 = vec(1f, -0.1f, 0f)
    private val a3 = vec(1f, 0f, 0.1f)
    private val b1 = vec(0.1f, 1f, 0f)
    private val b2 = vec(-0.1f, 1f, 0f)
    private val z = vec(0f, 0f, 1f)

    private val thresholds = AssignThresholds(sure = 0.8f, maybe = 0.5f, margin = 0.05f)

    @Test
    fun clustersGroupSimilarFacesLargestFirst() {
        val clusters = clusterFaces(listOf(b1, a1, z, a2, b2, a3), threshold = 0.9f)

        assertEquals(listOf(listOf(1, 3, 5), listOf(0, 4), listOf(2)), clusters)
    }

    @Test
    fun lowThresholdMergesEverythingAndHighKeepsSingletons() {
        assertEquals(1, clusterFaces(listOf(a1, b1, z), threshold = -1f).size)
        assertEquals(3, clusterFaces(listOf(a1, a2, a3), threshold = 1.01f).size)
        assertEquals(emptyList(), clusterFaces(emptyList(), threshold = 0.5f))
    }

    @Test
    fun assignsReliableMatchUncertainMatchAndStranger() {
        val people = mapOf("p01" to a1, "p02" to b1)
        val partial = vec(0.75f, 0.66f, 0f) // close to both: above maybe, no clear margin

        val result = assignFaces(listOf(a2, partial, z), people, thresholds)

        assertEquals("p01", result[0].person)
        assertEquals(Confidence.SURE, result[0].confidence)
        assertEquals("p02", result[1].person)
        assertEquals(Confidence.CHECK, result[1].confidence)
        assertNull(result[2].person)
        assertEquals(Confidence.NONE, result[2].confidence)
        assertEquals(listOf("p01", "p02"), result[0].candidates.map { it.person })
    }

    @Test
    fun personIsAssignedAtMostOncePerPhoto() {
        val people = mapOf("p01" to a1, "p02" to vec(0.7f, 0.7f, 0f))

        val result = assignFaces(listOf(a2, a1), people, thresholds)

        // a1 matches p01 exactly, so it wins p01; a2 falls back to p02 and must be checked.
        assertEquals("p01", result[1].person)
        assertEquals(Confidence.SURE, result[1].confidence)
        assertEquals("p02", result[0].person)
        assertEquals(Confidence.CHECK, result[0].confidence)
    }

    @Test
    fun existingLabelsOverrideProposals() {
        val proposed =
            listOf(
                Assignment("p01", Confidence.CHECK, emptyList()),
                Assignment("p02", Confidence.SURE, emptyList()),
                Assignment(null, Confidence.NONE, emptyList()),
            )

        val result = reconcileWithLabels(proposed, labeled = setOf("p01", "p03"))

        assertEquals(listOf("p01", null, null), result.map { it.person })
        assertEquals(listOf(Confidence.SURE, Confidence.NONE, Confidence.NONE), result.map { it.confidence })
    }

    @Test
    fun personCodesSkipExistingFolders() {
        val codes = PersonCodes(existing = listOf("p01", "p03"))

        assertEquals(listOf("p02", "p04", "p05"), List(3) { codes.next() })
        assertEquals("p001", PersonCodes(existing = emptyList(), width = 3).next())
    }

    @Test
    fun reviewPagesEmbedEscapedDataAndNoEmbeddings() {
        val box = BoundingBox(0.1f, 0.2f, 0.3f, 0.4f)
        val page =
            ReviewPages.events(
                people = listOf(PersonInfo("p01", "Name", "p01/a.jpg", box)),
                photos =
                    listOf(
                        EventPhoto(
                            file = "a\"</script>.jpg",
                            faces = listOf(EventFace(box, Assignment("p01", Confidence.SURE, emptyList()))),
                            extra = emptyList(),
                            reviewed = false,
                        ),
                    ),
                photoPrefix = "../event-photos/",
                selfiePrefix = "../guest-camera/",
            )

        assertTrue("\"file\":\"a\\\"<\\/script>.jpg\"" in page)
        assertTrue("[0.1000,0.2000,0.3000,0.4000]" in page)
        assertFalse("/*DATA*/" in page)
        assertFalse("/*COMMON_JS*/" in page)
        assertFalse("FaceEmbedding" in page)
    }
}
