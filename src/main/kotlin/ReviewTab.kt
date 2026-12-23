package dev.mcpeditreview

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.editor.SimpleDiffVirtualFile
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingConstants

// The diff uses detached documents; changing either side never writes a project file.
internal class ReviewTab(
    private val project: Project,
    change: Proposal,
    type: FileType
) {
    private val decision = CompletableDeferred<String?>()
    private var openingAttempted = false
    private val factory = DiffContentFactory.getInstance()
    private val right = factory.createEditable(project, change.proposed, type)
    private val request = SimpleDiffRequest(
        "MCP Review: ${change.relative}",
        factory.create(project, change.original, type), right,
        if (change.create) "New file" else "Original", "Proposed · editable"
    ).apply {
        putUserData(DiffUserDataKeys.FORCE_READ_ONLY_CONTENTS, booleanArrayOf(true, false))
    }
    internal val file = SimpleDiffVirtualFile(request)
    internal val accept = JButton(if (change.create) "Create file" else "Accept")
    internal val reject = JButton("Reject")

    init {
        accept.addActionListener { decision.complete(right.document.text) }
        reject.addActionListener { decision.complete(null) }
    }

    fun open() {
        // Third parameter explicitly requests an editor tab, not a separate window.
        openingAttempted = true
        val editors = DiffEditorTabFilesManager.getInstance(project).showDiffFile(file, true, true)
        val editor = editors.singleOrNull() ?: error("Could not open a single MCP review tab")
        val manager = FileEditorManager.getInstance(project)
        val footer = reviewFooter(accept, reject)
        // Disposal (including closing the tab or project) constitutes rejection.
        Disposer.register(editor) { decision.complete(null) }
        manager.addBottomComponent(editor, footer)
    }

    suspend fun awaitDecision(): String? = decision.await()

    fun close() {
        decision.complete(null)
        if (openingAttempted && !project.isDisposed) {
            val manager = FileEditorManager.getInstance(project)
            if (manager.isFileOpen(file)) manager.closeFile(file)
        }
    }
}

// Style Reject as a primary button without binding Enter for the entire IDE window.
internal fun reviewFooter(accept: JButton, reject: JButton): JPanel {
    accept.isDefaultCapable = false
    reject.isDefaultCapable = false
    reject.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
    val buttons = JPanel(FlowLayout(FlowLayout.CENTER, JBUI.scale(8), JBUI.scale(4))).apply {
        add(accept)
        add(reject)
    }
    return JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(4, 8)
        add(JBLabel("Review proposed edit; closing this tab rejects it.", SwingConstants.CENTER), BorderLayout.NORTH)
        add(buttons, BorderLayout.CENTER)
    }
}

internal suspend fun review(project: Project, change: Proposal, type: FileType): String? {
    val tab = ReviewTab(project, change, type)
    try {
        tab.open()
        return tab.awaitDecision()
    } finally {
        // Keep the gate held until the cancelled/completed tab is closed on the EDT.
        withContext(NonCancellable + Dispatchers.EDT) { tab.close() }
    }
}
