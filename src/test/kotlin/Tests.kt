package dev.mcpeditreview

import com.intellij.mcpserver.impl.util.asTools
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingUtilities
import com.intellij.mock.MockApplication
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.extensions.ExtensionPoint
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*

private fun expectBlocked(operation: () -> Unit) {
    check(runCatching(operation).exceptionOrNull() is IllegalArgumentException)
}

private fun proposals(root: Path) {
    val source = root.resolve("hello.kt")
    val initial = "val greeting = \"hello\"\r\n"
    source.writeText(initial)
    fun edit() = Proposal(root, "hello.kt", "hello", "world", false)
    val change = edit()
    check(change.proposed == "val greeting = \"world\"\n")
    check(change.decide(null) { error("Wrote on rejection") } == "rejected")
    check(change.decide(change.original) { error("Wrote unchanged file") } == "unchanged")
    check(source.readText() == initial)
    check(change.decide(change.proposed) { false } == "conflict")
    val modified = "val greeting = \"edited\"\n"
    check(change.decide(modified) { source.writeText(it); true } == "applied_with_user_changes")
    check(source.readText() == modified)
    check(change.decide(change.proposed) { error("Stale write") } == "conflict")

    val new = Proposal(root, "new.txt", "", "abc", true)
    check(new.decide(null) { error("Created on rejection") } == "rejected" && new.path.notExists())
    check(new.decide(new.proposed) { new.path.writeText(it); true } == "applied")
    check(new.path.readText() == "abc")
    check(new.decide("xyz") { error("Overwrote new file") } == "conflict")
    expectBlocked { Proposal(root, "new.txt", "", "overwrite", true) }
    expectBlocked { Proposal(root, "missing.txt", "", "new", false) }
    expectBlocked { edit() }
    source.writeText("aaa")
    expectBlocked { Proposal(root, "hello.kt", "aa", "x", false) }
    expectBlocked { Proposal(root, "hello.kt", "", "x", false) }
    expectBlocked { checkedText("a\u0000b") }
    expectBlocked { checkedText("ы".repeat(LIMIT)) }
    for (name in listOf("../escape", "/absolute", "bad\nname", ".git/config", "missing/sub")) {
        expectBlocked { resolveTarget(root, name) }
    }
    Files.createSymbolicLink(root.resolve("linked"), source)
    expectBlocked { resolveTarget(root, "linked") }
    Files.createSymbolicLink(root.resolve("dir"), root)
    expectBlocked { resolveTarget(root, "dir/new.txt") }
    // A target replaced with an unusable path must return conflict, not throw or apply.
    val dir = Files.createDirectory(root.resolve("vanishing"))
    val nested = dir.resolve("sample.txt").apply { writeText("alpha") }
    val stale = Proposal(root, "vanishing/sample.txt", "alpha", "beta", false)
    Files.delete(nested)
    Files.delete(dir)
    check(stale.decide(stale.proposed) { error("Wrote after parent deletion") } == "conflict")
    val regular = root.resolve("hardlink-source").apply { writeText("alpha") }
    val link = root.resolve("hardlink")
    if ("unix" in root.fileSystem.supportedFileAttributeViews()) {
        val beforeLink = Proposal(root, "hardlink-source", "alpha", "beta", false)
        Files.createLink(link, regular)
        expectBlocked { Proposal(root, "hardlink", "alpha", "beta", false) }
        check(beforeLink.decide(beforeLink.proposed) { error("Wrote newly linked file") } == "conflict")
    }
    checkOutputSize("x\n".repeat(349525), "\r\n")
    expectBlocked { checkOutputSize("x\n".repeat(349526), "\r\n") }
    checkOutputSize("x".repeat(LIMIT - 3), "\n", 3)
    expectBlocked { checkOutputSize("x".repeat(LIMIT - 2), "\n", 3) }
    println("PASS: hardlink, deleted parent, CRLF and BOM regression checks")
    println("PASS: proposals, decisions, conflicts, path and size checks")
}

fun main() {
    val root = Files.createTempDirectory("edit-review-test")
    try {
        proposals(root)
    } finally {
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
    val parent = Disposer.newDisposable()
    val app = MockApplication.setUp(parent)
    app.extensionArea.registerExtensionPoint("com.intellij.mcpServer.mcpProjectPathCustomizer",
        "com.intellij.mcpserver.McpProjectPathCustomizer", ExtensionPoint.Kind.INTERFACE, false)
    SwingUtilities.invokeAndWait {
        val accept = JButton("Accept")
        val reject = JButton("Reject")
        val footer = reviewFooter(accept, reject)
        val buttons = (footer.layout as BorderLayout).getLayoutComponent(BorderLayout.CENTER) as JPanel
        check(buttons.components.toList() == listOf(accept, reject))
        check((buttons.layout as FlowLayout).alignment == FlowLayout.CENTER)
        footer.setSize(900, footer.preferredSize.height)
        footer.doLayout()
        buttons.doLayout()
        val center = buttons.x + (accept.x + reject.x + reject.width) / 2
        check(kotlin.math.abs(center - footer.width / 2) <= 1)
        check(DarculaButtonUI.isDefaultButton(reject))
        check(!DarculaButtonUI.isDefaultButton(accept))
        check(!accept.isDefaultCapable && !reject.isDefaultCapable)
        println("PASS: footer centered layout and order and primary Reject styling without global default button")
    }
    val tool = EditToolset().asTools().single().descriptor
    check(tool.name == "propose_edit")
    check(tool.inputSchema.requiredProperties == setOf("path", "old_text", "new_text"))
    check("create_file" in tool.inputSchema.propertiesSchema)
    println("PASS: JetBrains MCP descriptor ${tool.name} ${tool.inputSchema.propertiesSchema.keys}")
    Disposer.dispose(parent)
}
