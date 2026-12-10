package com.github.enerccio.renpy.debug

import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyPythonCode
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointTypeBase
import com.jetbrains.python.debugger.AbstractLineBreakpointHandler
import com.jetbrains.python.debugger.PyBreakpointHandlerFactory
import com.jetbrains.python.debugger.PyDebugProcess
import com.jetbrains.python.debugger.PyDebuggerEditorsProvider

/** What a line of a `.rpy` file can hold a breakpoint for. */
enum class RenpyBreakpointLine { NONE, PYTHON, STATEMENT }

object RenpyBreakpointLines {
    /** Python inside `python:` blocks and `$` lines, or the start of any other statement. */
    fun kind(project: Project, file: VirtualFile, line: Int): RenpyBreakpointLine {
        if (file.fileType != RenpyFileType) return RenpyBreakpointLine.NONE
        val psi = PsiManager.getInstance(project).findFile(file) ?: return RenpyBreakpointLine.NONE
        val document = FileDocumentManager.getInstance().getDocument(file)
            ?: PsiDocumentManager.getInstance(project).getDocument(psi) ?: return RenpyBreakpointLine.NONE
        if (line < 0 || line >= document.lineCount) return RenpyBreakpointLine.NONE
        val text = document.charsSequence
        var offset = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        while (offset < end && (text[offset] == ' ' || text[offset] == '\t')) offset++
        if (offset >= end) return RenpyBreakpointLine.NONE
        val leaf = psi.findElementAt(offset) ?: return RenpyBreakpointLine.NONE
        if (leaf is PsiWhiteSpace || leaf.node.elementType == RenpyTokenTypes.COMMENT) return RenpyBreakpointLine.NONE
        if (isPython(leaf)) return RenpyBreakpointLine.PYTHON
        // A line that only continues a string or bracket begun on an earlier line starts no statement.
        if (leaf.textRange.startOffset != offset) return RenpyBreakpointLine.NONE
        return RenpyBreakpointLine.STATEMENT
    }

    private fun isPython(leaf: PsiElement): Boolean =
        PsiTreeUtil.getParentOfType(leaf, RenpyPythonCode::class.java) != null ||
            leaf.parent?.node?.elementType == RenpyElementTypes.PYTHON_LINE
}

/** A breakpoint on Python code in a `.rpy` file; pydevd sees it as an ordinary line breakpoint. */
class RenpyPythonBreakpointType :
    XLineBreakpointTypeBase(ID, "Ren'Py Python breakpoints", PyDebuggerEditorsProvider()) {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean =
        RenpyBreakpointLines.kind(project, file, line) == RenpyBreakpointLine.PYTHON

    companion object {
        const val ID = "renpy-python-line"
    }
}

/**
 * A breakpoint on a Ren'Py statement (`say`, `show`, `jump`, …). The game stops before running
 * the statement, with the store's variables in view. Conditions are not supported.
 */
class RenpyStatementBreakpointType :
    XLineBreakpointTypeBase(ID, "Ren'Py statement breakpoints", PyDebuggerEditorsProvider()) {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean =
        RenpyBreakpointLines.kind(project, file, line) == RenpyBreakpointLine.STATEMENT

    companion object {
        const val ID = "renpy-statement"
    }
}

@Suppress("UNCHECKED_CAST")
private fun lineType(type: Class<out XBreakpointType<*, *>>) =
    type as Class<out XBreakpointType<XLineBreakpoint<XBreakpointProperties<*>>, *>>

/** Sends Ren'Py Python breakpoints to pydevd (as `renpy-python-line`; the game side renames them). */
class RenpyPythonBreakpointHandlerFactory : PyBreakpointHandlerFactory() {
    override fun createBreakpointHandler(process: PyDebugProcess): XBreakpointHandler<*> =
        AbstractLineBreakpointHandler(lineType(RenpyPythonBreakpointType::class.java), process)
}

/** Sends Ren'Py statement breakpoints to the game, which keeps them itself. */
class RenpyStatementBreakpointHandlerFactory : PyBreakpointHandlerFactory() {
    override fun createBreakpointHandler(process: PyDebugProcess): XBreakpointHandler<*> =
        AbstractLineBreakpointHandler(lineType(RenpyStatementBreakpointType::class.java), process)
}
