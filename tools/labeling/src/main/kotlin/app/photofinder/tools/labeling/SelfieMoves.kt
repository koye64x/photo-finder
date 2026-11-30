package app.photofinder.tools.labeling

import java.io.File

private val PERSON_CODE = Regex("[A-Za-z0-9_-]+")

/**
 * Moves selfies lying directly in [guestCamera] into `<person>/` folders. [moves] are (file name, person code).
 * Everything is validated before the first file moves; files that are no longer there (already moved) are skipped.
 * Returns the number of moved files.
 */
fun moveSelfies(
    guestCamera: File,
    moves: List<Pair<String, String>>,
): Int {
    for ((name, person) in moves) {
        check(PERSON_CODE.matches(person)) { "Invalid person code '$person' for $name" }
        check(!name.contains('/') && !name.contains('\\')) { "Unexpected path '$name'" }
    }
    val (present, missing) = moves.partition { (name, _) -> guestCamera.resolve(name).isFile }
    missing.forEach { (name, _) -> println("Skipped $name: not in ${guestCamera.path} (already moved?)") }
    for ((name, person) in present) {
        check(!guestCamera.resolve(person).resolve(name).exists()) { "Already exists: $person/$name" }
    }
    for ((name, person) in present) {
        val target = guestCamera.resolve(person).apply { mkdirs() }.resolve(name)
        check(guestCamera.resolve(name).renameTo(target)) { "Could not move $name" }
    }
    return present.size
}
