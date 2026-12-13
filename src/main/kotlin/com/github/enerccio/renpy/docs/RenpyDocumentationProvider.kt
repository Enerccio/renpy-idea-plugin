package com.github.enerccio.renpy.docs

import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyReferenceElementType
import com.intellij.lang.documentation.AbstractDocumentationProvider
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.python.psi.PyQualifiedExpression

/** Where a word in a Ren'Py script is: what its block is written in. */
enum class RenpyDocContext { SCRIPT, SCREEN, ATL, STYLE }

/**
 * Documentation for Ren'Py scripts, on hover and with Quick Documentation: statements and
 * properties from the SDK's own manual (so it matches the game's Ren'Py), and the game's labels,
 * screens, images, transforms and `define`s with the `##` comments written above them.
 */
class RenpyDocumentationProvider : AbstractDocumentationProvider() {
    override fun getCustomDocumentationElement(editor: Editor, file: PsiFile, contextElement: PsiElement?, targetOffset: Int): PsiElement? {
        if (file.fileType != RenpyFileType || contextElement == null) return null
        return contextElement.takeIf { manualEntry(it) != null }
    }

    override fun generateDoc(element: PsiElement?, originalElement: PsiElement?): String? {
        element ?: return null
        if (element is RenpyDeclaration) return declarationDoc(element)
        if (element.containingFile?.fileType != RenpyFileType || element.firstChild != null) return null
        val (manual, entry) = manualEntry(element) ?: return null
        return render(manual, entry)
    }

    companion object {
        /** The manual's entry for the statement keyword or property at [leaf], with the manual it is from. */
        fun manualEntry(leaf: PsiElement): Pair<RenpyManual, RenpyManual.Entry>? {
            val type = leaf.node?.elementType ?: return null
            if (type != RenpyTokenTypes.KEYWORD && type != RenpyTokenTypes.IDENTIFIER && type != RenpyTokenTypes.DOLLAR) return null
            val parentType = leaf.parent?.node?.elementType
            // Names of labels, screens, images...: their own declaration is the documentation.
            if (parentType is RenpyReferenceElementType) return null
            if (parentType == RenpyElementTypes.NAME) {
                // But `define config.name = ...` sets one of Ren'Py's own variables, which the manual has.
                val decl = leaf.parent.parent as? RenpyDeclaration ?: return null
                if (decl.kind != RenpyDeclKind.DEFINE && decl.kind != RenpyDeclKind.DEFAULT) return null
                val manual = RenpyManual.of(leaf.project) ?: return null
                return manual.api(leaf.parent.text.trim())?.let { manual to it }
            }
            val manual = RenpyManual.of(leaf.project) ?: return null
            val word = leaf.text
            val context = contextOf(leaf)
            val entry = if (startsLine(leaf)) {
                when (context) {
                    RenpyDocContext.SCRIPT -> scriptStatement(manual, leaf, word)
                    RenpyDocContext.SCREEN -> manual.screenStatement(word) ?: manual.property("screen", word)
                        ?: manual.property("style", word) ?: manual.property("transform", word)
                    RenpyDocContext.ATL -> manual.atlStatement(word) ?: manual.property("transform", word)
                    RenpyDocContext.STYLE -> manual.property("style", word)
                }
            } else {
                when (context) {
                    RenpyDocContext.SCRIPT -> null
                    RenpyDocContext.SCREEN -> manual.property("style", word) ?: manual.property("transform", word)
                    RenpyDocContext.ATL -> manual.property("transform", word) ?: manual.atlStatement(word) ?: manual.property("style", word)
                    RenpyDocContext.STYLE -> manual.property("style", word)
                }
            }
            return entry?.let { manual to it }
        }

        private fun scriptStatement(manual: RenpyManual, leaf: PsiElement, word: String): RenpyManual.Entry? {
            if (word == "init" || word == "python") {
                val rest = leaf.containingFile.text.substring(leaf.textRange.endOffset).substringBefore('\n').trim()
                when {
                    word == "init" && rest.startsWith("offset") -> return manual.section("init-offset-statement")
                    word == "init" && Regex("""^(-?\d+\s+)?python\b""").containsMatchIn(rest) -> return manual.section("init-python-statement")
                    word == "python" -> return manual.section("python-statement")
                }
            }
            return manual.statement(word)
        }

        /** Whether [leaf] is the first thing on its line: a statement's keyword. */
        private fun startsLine(leaf: PsiElement): Boolean {
            val text = leaf.containingFile.text
            var i = leaf.textRange.startOffset - 1
            while (i >= 0 && text[i] != '\n') {
                if (!text[i].isWhitespace()) return false
                i--
            }
            return true
        }

        /** What [leaf]'s block is written in, from the statement that owns the nearest block. */
        fun contextOf(leaf: PsiElement): RenpyDocContext {
            var e: PsiElement? = leaf.parent
            while (e != null && e !is PsiFile) {
                if (e.node.elementType == RenpyElementTypes.BLOCK) {
                    val owner = e.parent
                    val ownerType = owner?.node?.elementType
                    when {
                        owner is RenpyDeclaration && owner.kind == RenpyDeclKind.SCREEN -> return RenpyDocContext.SCREEN
                        owner is RenpyDeclaration && (owner.kind == RenpyDeclKind.TRANSFORM || owner.kind == RenpyDeclKind.IMAGE) -> return RenpyDocContext.ATL
                        owner is RenpyDeclaration && owner.kind == RenpyDeclKind.STYLE -> return RenpyDocContext.STYLE
                        ownerType == RenpyElementTypes.SHOW || ownerType == RenpyElementTypes.SCENE -> return RenpyDocContext.ATL
                        owner is RenpyDeclaration && owner.kind == RenpyDeclKind.LABEL -> return RenpyDocContext.SCRIPT
                        ownerType == RenpyElementTypes.MENU || ownerType == RenpyElementTypes.INIT -> return RenpyDocContext.SCRIPT
                    }
                }
                e = e.parent
            }
            return RenpyDocContext.SCRIPT
        }

        fun render(manual: RenpyManual, entry: RenpyManual.Entry): String {
            val sb = StringBuilder()
            entry.definition?.let { sb.append(DocumentationMarkup.DEFINITION_START).append(it).append(DocumentationMarkup.DEFINITION_END) }
            sb.append(DocumentationMarkup.CONTENT_START).append(entry.html).append(DocumentationMarkup.CONTENT_END)
            sb.append(DocumentationMarkup.CONTENT_START)
                .append("<p><a href=\"").append(manual.url(entry)).append("\">Ren'Py ").append(StringUtil.escapeXmlEntities(manual.version))
                .append(" manual: ").append(entry.page.removeSuffix(".html")).append("</a></p>")
                .append(DocumentationMarkup.CONTENT_END)
            return sb.toString()
        }

        /** A label, screen, image, transform or `define`: its first line, the `##` comment above it, and where it is. */
        fun declarationDoc(decl: RenpyDeclaration): String? {
            if (decl.kind == RenpyDeclKind.PYTHON) return null
            val file = decl.containingFile ?: return null
            val text = file.text
            val start = decl.textRange.startOffset
            val lineStart = text.lastIndexOf('\n', start - 1) + 1
            val header = text.substring(lineStart).substringBefore('\n').trimEnd()
            val comment = commentAbove(text, lineStart)
            val line = StringUtil.offsetToLineNumber(text, start) + 1
            val sb = StringBuilder()
            sb.append(DocumentationMarkup.DEFINITION_START).append(StringUtil.escapeXmlEntities(header.trim())).append(DocumentationMarkup.DEFINITION_END)
            if (comment.isNotEmpty()) {
                sb.append(DocumentationMarkup.CONTENT_START)
                comment.split(Regex("\n\\s*\n")).forEach { sb.append("<p>").append(StringUtil.escapeXmlEntities(it.trim()).replace("\n", " ")).append("</p>") }
                sb.append(DocumentationMarkup.CONTENT_END)
            }
            sb.append(DocumentationMarkup.SECTIONS_START)
                .append(DocumentationMarkup.SECTION_HEADER_START).append(StringUtil.capitalize(decl.kind.title)).append(DocumentationMarkup.SECTION_SEPARATOR)
                .append(StringUtil.escapeXmlEntities(file.name)).append(":").append(line).append(DocumentationMarkup.SECTION_END)
                .append(DocumentationMarkup.SECTIONS_END)
            return sb.toString()
        }

        /** The comment lines right above the line at [lineStart], without their `#`s. */
        private fun commentAbove(text: String, lineStart: Int): String {
            val lines = ArrayList<String>()
            var end = lineStart - 1
            while (end > 0) {
                val start = text.lastIndexOf('\n', end - 1) + 1
                val l = text.substring(start, end).trim()
                if (!l.startsWith("#")) break
                lines += l.trimStart('#').trim()
                end = start - 1
            }
            return lines.reversed().joinToString("\n").trim()
        }
    }
}

/**
 * Ren'Py's API in Python written in Ren'Py files: `renpy.pause`, `config.name`, `Character`,
 * `gui.text_size` get the manual's text (most of the API has no docstring, and `config` none).
 * Ahead of PyCharm's own documentation; anything the manual lacks falls through to it.
 */
class RenpyPythonDocumentationProvider : AbstractDocumentationProvider() {
    override fun generateDoc(element: PsiElement?, originalElement: PsiElement?): String? {
        val leaf = originalElement ?: return null
        if (!inRenpyFile(leaf)) return null
        val expression = PsiTreeUtil.getParentOfType(leaf, PyQualifiedExpression::class.java, false) ?: return null
        val name = expression.asQualifiedName()?.toString() ?: return null
        val manual = RenpyManual.of(leaf.project) ?: return null
        val entry = manual.api(name) ?: return null
        return RenpyDocumentationProvider.render(manual, entry)
    }

    private fun inRenpyFile(element: PsiElement): Boolean {
        val file = InjectedLanguageManager.getInstance(element.project).getTopLevelFile(element) ?: return false
        return file.fileType == RenpyFileType || file.name.endsWith("_ren.py")
    }
}
