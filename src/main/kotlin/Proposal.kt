package dev.mcpeditreview

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal const val LIMIT = 1024 * 1024

internal fun checkedText(text: String): String {
    require('\u0000' !in text && text.length <= LIMIT && text.encodeToByteArray(throwOnInvalidSequence = true).size <= LIMIT) {
        "Expected a text file up to 1 MiB"
    }
    return text.replace("\r\n", "\n").replace('\r', '\n')
}

internal fun checkOutputSize(text: String, lineSeparator: String, bomSize: Int = 0) {
    require(text.replace("\n", lineSeparator).encodeToByteArray(throwOnInvalidSequence = true).size + bomSize <= LIMIT) {
        "Saved file would exceed 1 MiB"
    }
}

internal fun resolveTarget(root: Path, relative: String): Path {
    require(relative.isNotBlank() && relative.none { it.isISOControl() || it.category == CharCategory.FORMAT })
    val path = Path.of(relative)
    require(!path.isAbsolute && path.none { it.toString() in setOf(".", "..", ".git") }) {
        "Use a project-relative path without traversal or Git metadata"
    }
    var current = root.toRealPath()
    for (part in path) {
        current = current.resolve(part)
        require(!Files.isSymbolicLink(current)) { "Symlinks are not supported" }
    }
    require(Files.isDirectory(current.parent, NOFOLLOW_LINKS)) { "Parent directory must exist" }
    return current
}

internal fun readDisk(path: Path): ByteArray? {
    if (Files.notExists(path, NOFOLLOW_LINKS)) return null
    require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Not a regular file" }
    // A hard link can alias a file outside the project even though it is not a symlink.
    if ("unix" in path.fileSystem.supportedFileAttributeViews()) {
        require((Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) as Number).toLong() == 1L) {
            "Hard links are not supported"
        }
    }
    return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }
        .also { require(it.size <= LIMIT) { "File exceeds 1 MiB" } }
}

internal class Proposal(
    private val root: Path,
    val relative: String,
    oldText: String,
    newText: String,
    val create: Boolean
) {
    val path = resolveTarget(root, relative)
    private val bytes = readDisk(path)
    val original: String
    val proposed: String

    init {
        require(create == (bytes == null)) { if (create) "File already exists" else "File does not exist" }
        val raw = bytes?.decodeToString(throwOnInvalidSequence = true)?.removePrefix("\uFEFF").orEmpty()
        original = checkedText(raw)
        val old = checkedText(oldText)
        val replacement = checkedText(newText)
        if (original.isEmpty()) {
            require(old.isEmpty()) { "Expected empty old_text" }
            proposed = replacement
        } else {
            require(old.isNotEmpty()) { "Specify a unique non-empty old_text" }
            val index = original.indexOf(old)
            require(index >= 0 && original.lastIndexOf(old) == index) { "old_text must match exactly once" }
            proposed = checkedText(original.replaceRange(index, index + old.length, replacement))
        }
        require(create || proposed != original) { "No changes" }
    }

    fun current(): Boolean = try {
        resolveTarget(root, relative) == path && bytes.contentEquals(readDisk(path))
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: IOException) {
        false
    }

    inline fun decide(approved: String?, apply: (String) -> Boolean): String {
        if (approved == null) return "rejected"
        val result = checkedText(approved)
        if (!create && result == original) return "unchanged"
        if (!current() || !apply(result)) return "conflict"
        return if (result == proposed) "applied" else "applied_with_user_changes"
    }
}
