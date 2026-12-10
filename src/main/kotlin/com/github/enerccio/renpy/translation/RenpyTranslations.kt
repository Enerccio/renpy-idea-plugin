package com.github.enerccio.renpy.translation

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.indexing.FileBasedIndex

/** One `translate <language> <id>:` block. */
class RenpyTranslation(val language: String, val file: VirtualFile, val offset: Int) {
    /** The `translate` statement. */
    fun element(project: Project): PsiElement? {
        val psi = PsiManager.getInstance(project).findFile(file) ?: return null
        val leaf = psi.findElementAt(offset) ?: return null
        return PsiTreeUtil.findFirstParent(leaf) { it.node?.elementType == RenpyElementTypes.TRANSLATE } ?: leaf
    }
}

/** Lookups between dialogue and its translations. */
object RenpyTranslations {
    private fun scope(project: Project) = GlobalSearchScope.projectScope(project)

    /** The languages the project has translations for. */
    fun languages(project: Project): Set<String> {
        val result = sortedSetOf<String>()
        FileBasedIndex.getInstance().getValues(RenpyTranslationIndex.NAME, RenpyTranslationIndex.LANGUAGES, scope(project))
            .forEach { it.split(';').filterTo(result) { l -> l.isNotEmpty() } }
        return result
    }

    /** The translations of the dialogue with [id]. */
    fun translations(project: Project, id: String): List<RenpyTranslation> {
        val result = ArrayList<RenpyTranslation>()
        FileBasedIndex.getInstance().processValues(RenpyTranslationIndex.NAME, id, null, { file, value ->
            for (entry in value.split(';')) {
                val language = entry.substringBefore(':')
                val offset = entry.substringAfter(':').toIntOrNull() ?: continue
                result += RenpyTranslation(language, file, offset)
            }
            true
        }, scope(project))
        return result.sortedBy { it.language }
    }

    /** `translate french start_915cb944:` → `start_915cb944`. */
    fun identifierOf(translate: PsiElement): String? =
        Regex("""^\s*translate\s+([A-Za-z_][A-Za-z_0-9]*)\s+([A-Za-z_0-9]+)\s*:""").find(translate.text)
            ?.takeIf { it.groupValues[2] !in setOf("strings", "python", "style") && it.groupValues[1] != "None" }
            ?.groupValues?.get(2)

    fun languageOf(translate: PsiElement): String? =
        Regex("""^\s*translate\s+([A-Za-z_][A-Za-z_0-9]*)""").find(translate.text)?.groupValues?.get(1)

    private val GENERATED = Regex("""^(.*?)_?([0-9a-f]{8})(?:_\d+)?$""")

    /** Whether [id] looks like one Ren'Py made, with a label: `start_915cb944`. */
    fun hasLabel(id: String): Boolean = GENERATED.find(id)?.groupValues?.get(1)?.isNotEmpty() == true

    /** Whether [id] is one Ren'Py made (rather than set with an `id` clause). */
    fun isGenerated(id: String): Boolean = GENERATED.matches(id)

    /**
     * The dialogue with [id]: looked for in the files of the label the identifier names, and in
     * files that contain the identifier as a word (an `id` clause). Null when there is none.
     */
    fun source(project: Project, id: String): PsiElement? {
        val files = LinkedHashSet<VirtualFile>()
        GENERATED.find(id)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }?.let { labelPart ->
            for (key in RenpyIndex.allKeys(RenpyIndexKeys.LABELS, project, scope(project))) {
                if (key.replace('.', '_') != labelPart) continue
                RenpyIndex.find(RenpyIndexKeys.LABELS, key, project, scope(project)).mapNotNullTo(files) { it.containingFile?.virtualFile }
            }
        }
        if (!isGenerated(id)) {
            PsiSearchHelper.getInstance(project).processAllFilesWithWord(id, scope(project), { f ->
                f.virtualFile?.let { files += it }
                true
            }, true)
        }
        val psiManager = PsiManager.getInstance(project)
        for (file in files) {
            val psi = psiManager.findFile(file) ?: continue
            RenpyTranslationIds.sayWithId(psi, id)?.let { return it }
        }
        return null
    }
}
