package app.photofinder.tools.labeling

import app.photofinder.core.ml.FaceEmbedding

/**
 * Cosine thresholds for proposing a person for a face: at least [sure] with a lead of [margin] over the runner-up
 * is pre-filled as reliable, at least [maybe] is pre-filled but flagged for checking, below that nobody is proposed.
 */
data class AssignThresholds(
    val sure: Float,
    val maybe: Float,
    val margin: Float = DEFAULT_MARGIN,
) {
    init {
        require(maybe <= sure) { "maybe ($maybe) must not exceed sure ($sure)" }
    }

    private companion object {
        const val DEFAULT_MARGIN = 0.05f
    }
}

enum class Confidence { SURE, CHECK, NONE }

data class Candidate(
    val person: String,
    val score: Float,
)

/** Proposal for one face: [person] is null for [Confidence.NONE]; [candidates] are the best matches for review. */
data class Assignment(
    val person: String?,
    val confidence: Confidence,
    val candidates: List<Candidate>,
)

/**
 * Proposes a person for every face of one photo by cosine similarity to each person's query embedding. A person
 * appears at most once per photo: faces are served best score first, and a face whose best match is already taken
 * falls back to its next candidate, flagged for checking.
 */
fun assignFaces(
    faces: List<FaceEmbedding>,
    people: Map<String, FaceEmbedding>,
    thresholds: AssignThresholds,
    shownCandidates: Int = SHOWN_CANDIDATES,
): List<Assignment> {
    val ranked =
        faces.map { face ->
            people
                .map { (person, query) -> Candidate(person, face cosine query) }
                .sortedByDescending { it.score }
        }
    val result = arrayOfNulls<Assignment>(faces.size)
    val taken = mutableSetOf<String>()
    val order = faces.indices.sortedByDescending { ranked[it].firstOrNull()?.score ?: Float.NEGATIVE_INFINITY }
    for (i in order) {
        val candidates = ranked[i]
        val shown = candidates.take(shownCandidates)
        val best = candidates.firstOrNull { it.person !in taken && it.score >= thresholds.maybe }
        result[i] =
            if (best == null) {
                Assignment(null, Confidence.NONE, shown)
            } else {
                taken += best.person
                val isTop = best == candidates.first()
                val runnerUp = candidates.getOrNull(1)?.score ?: Float.NEGATIVE_INFINITY
                val reliable = isTop && best.score >= thresholds.sure && best.score - runnerUp >= thresholds.margin
                Assignment(best.person, if (reliable) Confidence.SURE else Confidence.CHECK, shown)
            }
    }
    return result.map { checkNotNull(it) }
}

/**
 * Keeps a photo's existing manual labels authoritative: a proposal is kept only for people already [labeled] on the
 * photo (and marked as reviewed), any other face is left unassigned. Candidates stay for reference.
 */
fun reconcileWithLabels(
    proposed: List<Assignment>,
    labeled: Set<String>,
): List<Assignment> =
    proposed.map { assignment ->
        if (assignment.person != null && assignment.person in labeled) {
            assignment.copy(confidence = Confidence.SURE)
        } else {
            assignment.copy(person = null, confidence = Confidence.NONE)
        }
    }

private const val SHOWN_CANDIDATES = 3
