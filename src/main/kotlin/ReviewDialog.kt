package dev.mcpeditreview

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import kotlinx.coroutines.suspendCancellableCoroutine
import java.awt.Dimension
import javax.swing.JComponent
import kotlin.coroutines.resume

// Both sides are detached documents. Even the diff gutter actions cannot write the project.
internal class ReviewDialog(
    private val project: Project,
    private val change: Proposal,
    private val type: FileType,
    private val complete: (String?) -> Unit
) : DialogWrapper(project, false, IdeModalityType.MODELESS) {
    private val factory = DiffContentFactory.getInstance()
    private val right = factory.createEditable(project, change.proposed, type)
    private var result: String? = null

    init {
        title = "MCP Edit Review — ${project.name} — ${change.relative}"
        setOKButtonText(if (change.create) "Create file" else "Accept")
        setCancelButtonText("Reject")
        okAction.putValue(DEFAULT_ACTION, null)
        cancelAction.putValue(DEFAULT_ACTION, true)
        init()
    }

    override fun createCenterPanel(): JComponent {
        val panel = DiffManager.getInstance().createRequestPanel(project, disposable, window)
        val left = factory.create(project, change.original, type)
        val diff = SimpleDiffRequest(
            change.relative, left, right,
            if (change.create) "New file" else "Original", "Proposed · editable"
        )
        diff.putUserData(DiffUserDataKeys.FORCE_READ_ONLY_CONTENTS, booleanArrayOf(true, false))
        panel.setRequest(diff)
        return panel.component.apply { preferredSize = Dimension(1080, 680) }
    }

    override fun doOKAction() {
        result = right.document.text
        super.doOKAction()
    }

    override fun dispose() {
        super.dispose()
        complete(if (isOK) result else null)
    }

    override fun getDimensionServiceKey() = "dev.mcpeditreview.ReviewDialog"
}

internal suspend fun review(project: Project, change: Proposal, type: FileType): String? =
    suspendCancellableCoroutine { pending ->
        val dialog = ReviewDialog(project, change, type) { pending.resume(it) }
        pending.invokeOnCancellation {
            ApplicationManager.getApplication().invokeLater({
                if (!dialog.isDisposed) dialog.doCancelAction()
            }, ModalityState.any())
        }
        if (pending.isActive) dialog.show()
    }
