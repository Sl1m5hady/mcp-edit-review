package dev.mcpeditreview

import com.intellij.mcpserver.McpToolset
import com.intellij.openapi.application.ModernApplicationStarter
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.command.WriteCommandAction
import javax.swing.UIManager
import java.nio.file.Files
import kotlin.io.path.*
import kotlin.system.exitProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Compiled into an isolated test installation only, never into the distribution ZIP.
class Smoke : ModernApplicationStarter() {
    override suspend fun start(args: List<String>) {
        try {
            check(McpToolset.EP.extensionList.any { it is EditToolset })
            val project = ProjectManager.getInstance().defaultProject
            val root = Files.createTempDirectory("mcp-smoke")
            val file = root.resolve("sample.txt")
            file.writeText("alpha\r\n")
            suspend fun run(change: Proposal, answer: String?): String {
                val target = loadTarget(change)
                return withContext(Dispatchers.EDT) {
                    change.decide(answer) { target.apply(project, change, it) }
                }
            }
            val edit = Proposal(root, "sample.txt", "alpha", "beta", false)
            val type = loadTarget(edit).type
            withContext(Dispatchers.EDT) {
                // No IDE look and feel is installed on a headless application starter.
                if (UIManager.get("Diff.HeaderToolbarPanelUI") == null) {
                    UIManager.put("Diff.HeaderToolbarPanelUI", "com.intellij.diff.impl.ui.DiffToolbarPlainPanelUI")
                }
                val rejected = ReviewTab(project, edit, type)
                rejected.reject.doClick()
                check(rejected.awaitDecision() == null)
                rejected.close()
                val accepted = ReviewTab(project, edit, type)
                accepted.accept.doClick()
                check(accepted.awaitDecision() == edit.proposed)
                accepted.close()
                val closed = ReviewTab(project, edit, type)
                closed.close()
                check(closed.awaitDecision() == null)
                println("PASS: headless review decisions Accept, Reject and close")
            }
            check(run(edit, null) == "rejected" && file.readText() == "alpha\r\n")
            check(run(edit, edit.proposed) == "applied" && file.readText() == "beta\r\n")
            val create = Proposal(root, "added.txt", "", "hello", true)
            check(run(create, "hello!") == "applied_with_user_changes" && create.path.readText() == "hello!")
            val stale = Proposal(root, "sample.txt", "beta", "gamma", false)
            val target = loadTarget(stale)
            withContext(Dispatchers.EDT) {
                val doc = checkNotNull(target.document)
                WriteCommandAction.runWriteCommandAction(project, Runnable { doc.setText("local edit") })
                check(stale.decide("gamma") { target.apply(project, stale, it) } == "conflict")
                check(doc.text == "local edit")
            }
            println("PASS: plugin registration, VFS, rejection, CRLF save, creation and unsaved edits")
            exitProcess(0)
        } catch (e: Throwable) {
            e.printStackTrace()
            exitProcess(1)
        }
    }
}
