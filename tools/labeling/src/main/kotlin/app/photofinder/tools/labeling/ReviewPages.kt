package app.photofinder.tools.labeling

import app.photofinder.core.ml.BoundingBox
import java.util.Locale

/** A selfie on the review page; [box] is the largest face, null when no face was detected. */
class SelfieItem(
    val file: String,
    val box: BoundingBox?,
)

class SelfieGroup(
    val person: String,
    val items: List<SelfieItem>,
)

class EventFace(
    val box: BoundingBox,
    val assignment: Assignment,
)

/**
 * An event photo on the review page: [extra] are people already labeled on it but not matched to any face,
 * [reviewed] means it already has rows in labels.csv, [hints] are people named in its source caption.
 */
class EventPhoto(
    val file: String,
    val faces: List<EventFace>,
    val extra: List<String>,
    val reviewed: Boolean,
    val hints: List<String> = emptyList(),
)

/** A person on the events page: [name] may be empty, [selfie] is relative to the guest-camera folder. */
class PersonInfo(
    val code: String,
    val name: String,
    val selfie: String,
    val box: BoundingBox,
)

/**
 * Self-contained HTML review pages. They reference the original photos by relative path ([photoPrefix]) and crop
 * faces in the browser, so no face crops are written to disk. Embeddings never leave the process.
 */
object ReviewPages {
    fun selfies(
        groups: List<SelfieGroup>,
        noFace: List<SelfieItem>,
        photoPrefix: String,
    ): String {
        val data =
            obj(
                "prefix" to str(photoPrefix),
                "groups" to
                    arr(
                        groups.map { group ->
                            obj("person" to str(group.person), "items" to arr(group.items.map(::selfieItem)))
                        },
                    ),
                "noFace" to arr(noFace.map(::selfieItem)),
            )
        return render("selfies.html", data)
    }

    fun events(
        people: List<PersonInfo>,
        photos: List<EventPhoto>,
        photoPrefix: String,
        selfiePrefix: String,
    ): String {
        val data =
            obj(
                "prefix" to str(photoPrefix),
                "selfiePrefix" to str(selfiePrefix),
                "people" to
                    arr(
                        people.map {
                            obj(
                                "code" to str(it.code),
                                "name" to str(it.name),
                                "selfie" to str(it.selfie),
                                "box" to box(it.box),
                            )
                        },
                    ),
                "photos" to
                    arr(
                        photos.map { photo ->
                            obj(
                                "file" to str(photo.file),
                                "faces" to arr(photo.faces.map(::eventFace)),
                                "extra" to arr(photo.extra.map(::str)),
                                "reviewed" to photo.reviewed.toString(),
                                "hints" to arr(photo.hints.map(::str)),
                            )
                        },
                    ),
            )
        return render("events.html", data)
    }

    private fun selfieItem(item: SelfieItem) = obj("file" to str(item.file), "box" to (item.box?.let(::box) ?: "null"))

    private fun eventFace(face: EventFace) =
        obj(
            "box" to box(face.box),
            "person" to (face.assignment.person?.let(::str) ?: "null"),
            "conf" to str(face.assignment.confidence.name),
            "cand" to arr(face.assignment.candidates.map { arr(listOf(str(it.person), num(it.score))) }),
        )

    private fun render(
        template: String,
        data: String,
    ): String {
        fun resource(name: String) =
            checkNotNull(ReviewPages::class.java.getResource("/review/$name")) { "Missing resource $name" }.readText()
        // Keep "</script>" inside strings from closing the data script block.
        val safeData = data.replace("</", "<\\/")
        return resource(template)
            .replace("/*COMMON_CSS*/", resource("common.css"))
            .replace("/*COMMON_JS*/", resource("common.js"))
            .replace("/*DATA*/null", safeData)
    }

    private fun box(b: BoundingBox) = arr(listOf(b.left, b.top, b.right, b.bottom).map(::num))

    private fun num(value: Float) = String.format(Locale.ROOT, "%.4f", value)

    private fun arr(items: List<String>) = items.joinToString(",", "[", "]")

    private fun obj(vararg fields: Pair<String, String>) =
        fields.joinToString(",", "{", "}") { (key, value) -> "${str(key)}:$value" }

    private fun str(value: String): String =
        buildString {
            append('"')
            for (c in value) {
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c < ' ' -> append(String.format(Locale.ROOT, "\\u%04x", c.code))
                    else -> append(c)
                }
            }
            append('"')
        }
}
