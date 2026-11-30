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
 * Uses the people named in the photo's source caption ([hints]) as weak evidence: a proposal that agrees with the
 * caption is upgraded from "check" to reliable, a reliable proposal for someone the caption does not name is
 * flagged for checking. Without hints the proposals are unchanged.
 */
fun applyCaptionHints(
    proposed: List<Assignment>,
    hints: Set<String>,
): List<Assignment> {
    if (hints.isEmpty()) return proposed
    return proposed.map { assignment ->
        val person = assignment.person
        when {
            person == null -> {
                assignment
            }

            person in hints && assignment.confidence == Confidence.CHECK -> {
                assignment.copy(
                    confidence = Confidence.SURE,
                )
            }

            person !in hints && assignment.confidence == Confidence.SURE -> {
                assignment.copy(
                    confidence = Confidence.CHECK,
                )
            }

            else -> {
                assignment
            }
        }
    }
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

/** Automatic labels per photo: [confirmed] are scored by the accuracy test, [unverified] are excluded from scoring. */
class AutoLabels(
    val confirmed: Map<String, Set<String>>,
    val unverified: Map<String, Set<String>>,
)

/**
 * Labels without manual review, from two independent sources: a face is confirmed only when it is a reliable match
 * that its photo's caption also names. Every other possible appearance (a proposed person that is not confirmed,
 * a person named in the caption but matched to no face) is unverified: it is neither a hit nor a false positive.
 * Faces with no proposal stay out of both, so real strangers still count as false positives when found.
 */
fun autoLabels(photos: List<EventPhoto>): AutoLabels {
    val confirmed = mutableMapOf<String, Set<String>>()
    val unverified = mutableMapOf<String, Set<String>>()
    for (photo in photos) {
        val sure =
            photo.faces
                .map { it.assignment }
                .filter { it.confidence == Confidence.SURE && it.person in photo.hints }
                .mapNotNull { it.person }
                .toSet()
        val possible = photo.faces.mapNotNull { it.assignment.person }.toSet() + photo.hints
        if (sure.isNotEmpty()) confirmed[photo.file] = sure
        (possible - sure).takeIf { it.isNotEmpty() }?.let { unverified[photo.file] = it }
    }
    return AutoLabels(confirmed, unverified)
}

private const val SHOWN_CANDIDATES = 3
