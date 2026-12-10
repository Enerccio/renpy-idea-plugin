package com.github.enerccio.renpy.lang

import com.github.enerccio.renpy.RenpyIcons
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.vfs.VirtualFile
import javax.swing.Icon

/** `.rpy` scripts and `.rpym` modules. */
object RenpyFileType : LanguageFileType(RenpyLanguage) {
    override fun getName(): String = "Ren'Py"
    override fun getDescription(): String = "Ren'Py script"
    override fun getDefaultExtension(): String = "rpy"
    override fun getIcon(): Icon = RenpyIcons.RENPY
}

/** Compiled Ren'Py files (`.rpyc`, `.rpymc`): binary, never opened as text or indexed. */
object RenpyCompiledFileType : FileType {
    override fun getName(): String = "Ren'Py compiled"
    override fun getDescription(): String = "Compiled Ren'Py script"
    override fun getDefaultExtension(): String = "rpyc"
    override fun getIcon(): Icon = RenpyIcons.RENPY
    override fun isBinary(): Boolean = true
    override fun isReadOnly(): Boolean = true
    override fun getCharset(file: VirtualFile, content: ByteArray): String? = null
}
