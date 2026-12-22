package dev.mcpeditreview

import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.annotations.McpToolHintValue.FALSE
import com.intellij.mcpserver.annotations.McpToolHintValue.TRUE
import com.intellij.mcpserver.annotations.McpToolHints
import com.intellij.mcpserver.mcpFail
import com.intellij.mcpserver.project
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.transformer.TextPresentationTransformers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path
import kotlin.coroutines.coroutineContext

class EditToolset : McpToolset {
    override fun displayName() = "MCP Edit Review"
    override fun alwaysIncluded() = true

    @McpTool
    @McpToolHints(readOnlyHint = FALSE, destructiveHint = TRUE, idempotentHint = FALSE, openWorldHint = FALSE)
    @McpDescription("Show a native diff for one UTF-8 edit. Wait for the user. Only Accept saves. " +
        "Stop on rejected, unchanged or conflict. Re-read after applied_with_user_changes. Never retry by another tool.")
    suspend fun propose_edit(
        @McpDescription("Path relative to the open project, with an existing parent.") path: String,
        @McpDescription("Exact unique fragment including whitespace. Empty for a new or empty file.") old_text: String,
        @McpDescription("Replacement text, or full contents for a new file.") new_text: String,
        @McpDescription("True only for a new file. Never overwrites an existing path.") create_file: Boolean = false
    ): String {
        val project = coroutineContext.project
        val root = project.basePath ?: mcpFail("Local project required")
        if (!gate.tryLock()) mcpFail("Another edit is awaiting review")
        try {
            val change = withContext(Dispatchers.IO) {
                Proposal(Path.of(root), path, old_text, new_text, create_file)
            }
            val target = loadTarget(change)
            val answer = withContext(Dispatchers.EDT) {
                if (project.isDisposed) null else review(project, change, target.type)
            }
            return withContext(Dispatchers.IO) {
                if (answer == null) return@withContext "rejected"
                change.decide(answer) { text ->
                    withContext(Dispatchers.EDT) {
                        ensureActive()
                        !project.isDisposed && target.apply(project, change, text)
                    }
                }
            }
        } catch (e: IllegalArgumentException) {
            mcpFail(e.message ?: "Invalid proposal")
        } catch (e: IOException) {
            mcpFail("I/O error. Check the file before continuing: ${e.message}")
        } finally {
            gate.unlock()
        }
    }

    private companion object {
        val gate = Mutex()
    }
}

internal suspend fun loadTarget(change: Proposal): Target {
    val path = if (change.create) change.path.parent else change.path
    val file = withContext(Dispatchers.IO) {
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
    } ?: mcpFail("Target unavailable in IDE")
    return readAction {
        val type = if (change.create) FileTypeManager.getInstance()
            .getFileTypeByFileName(change.path.fileName.toString()) else file.fileType
        require(!type.isBinary && file.isWritable && file.isDirectory == change.create) {
            "Expected a writable text file or parent directory"
        }
        val manager = FileDocumentManager.getInstance()
        val document = if (change.create) null else {
            val doc = manager.getDocument(file) ?: mcpFail("No text document")
            require(file.charset == Charsets.UTF_8 && doc.isWritable &&
                !manager.isDocumentUnsaved(doc) && doc.text == change.original) {
                "Save or reload the file first. Only UTF-8 is supported."
            }
            doc
        }
        Target(file, type, document, document?.modificationStamp)
    }
}

internal class Target(
    val file: VirtualFile, val type: FileType,
    val document: Document?, val stamp: Long?
) {
    fun apply(project: Project, change: Proposal, text: String): Boolean {
        val manager = FileDocumentManager.getInstance()
        var written = false
        WriteCommandAction.runWriteCommandAction(project, "MCP Edit Review: ${change.relative}", null, Runnable {
            if (!file.isValid || !file.isWritable || !change.current()) return@Runnable
            if (document == null) {
                val name = change.path.fileName.toString()
                if (file.toNioPath() != change.path.parent || file.findChild(name) != null) return@Runnable
                file.createChildData(this, name).setBinaryContent(text.toByteArray())
            } else {
                if (file.toNioPath() != change.path || manager.getFile(document) != file ||
                    !document.isWritable || manager.isDocumentUnsaved(document) ||
                    document.modificationStamp != stamp || document.text != change.original ||
                    file.charset != Charsets.UTF_8) return@Runnable
                val separator = FileDocumentManagerImpl.getLineSeparator(document, file)
                val bomSize = file.bom?.size ?: 0
                checkOutputSize(text, separator, bomSize)
                // Use the same content transformation and charset selection as the IDE save.
                val persistent = TextPresentationTransformers.toPersistent(text.replace("\n", separator), file).toString()
                val encoded = LoadTextUtil.charsetForWriting(project, file, persistent, Charsets.UTF_8)
                require(encoded.first == Charsets.UTF_8) { "The edit would change the file encoding" }
                require(encoded.second.size + bomSize <= LIMIT) { "Saved file would exceed 1 MiB" }
                document.setText(text)
            }
            written = true
        })
        if (written && document != null) {
            manager.saveDocumentAsIs(document)
            if (manager.isDocumentUnsaved(document)) throw IOException("Accepted in editor, save failed")
        }
        return written
    }
}
