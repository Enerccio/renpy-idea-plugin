package com.github.enerccio.renpy.stats

import com.github.enerccio.renpy.index.RenpyIndex
import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.lang.RenpyFileType
import com.github.enerccio.renpy.psi.RenpyDeclKind
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.psi.RenpyElementTypes
import com.github.enerccio.renpy.psi.RenpyPsiUtil
import com.github.enerccio.renpy.translation.RenpyTranslationIds
import com.github.enerccio.renpy.translation.RenpyTranslations
import com.github.enerccio.renpy.translation.SayCode
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil

/**
 * Blocks (say statements), words and characters of dialogue, counted as Ren'Py's `lint` counts
 * them (`renpy.lint.Count`): words are the whitespace-separated parts of the text as Ren'Py reads
 * it, text tags included; characters are its code points.
 */
class RenpyCount {
    var blocks = 0
        private set
    var words = 0
        private set
    var characters = 0
        private set

    fun add(what: String) {
        blocks++
        words += pythonSplitCount(what)
        characters += what.codePointCount(0, what.length)
    }

    /** `len(s.split())`: Python's whitespace is Unicode spaces too (NBSP, the ideographic space). */
    private fun pythonSplitCount(s: String): Int {
        var count = 0
        var inWord = false
        var i = 0
        while (i < s.length) {
            val c = s.codePointAt(i)
            val space = Character.isWhitespace(c) || Character.isSpaceChar(c) || c in 0x1c..0x1f || c == 0x85
            if (space) inWord = false else if (!inWord) { inWord = true; count++ }
            i += Character.charCount(c)
        }
        return count
    }

    operator fun plusAssign(other: RenpyCount) {
        blocks += other.blocks
        words += other.words
        characters += other.characters
    }
}

class RenpySpeakerStats(
    /** The name in the script (`s`), or `narrator`. */
    val who: String,
    /** The name the player sees (`Character("Sylvie")`), when it is a plain string. */
    val displayName: String?,
    val count: RenpyCount,
    /** The `define`, for navigation. */
    val declaration: PsiElement?,
)

class RenpyLabelStats(val name: String, val file: VirtualFile, val offset: Int, val count: RenpyCount)

class RenpyFileStats(val file: VirtualFile, val path: String, val count: RenpyCount)

class RenpyLanguageStats(
    val language: String,
    val count: RenpyCount,
    /** Translation blocks whose identifier current dialogue has. */
    val translatedLines: Int,
    /** Translation blocks whose identifier no dialogue has. */
    val unusedBlocks: Int,
)

/** The game's dialogue statistics: totals, and by speaker, label, file and translation. */
class RenpyDialogueStats(
    val total: RenpyCount,
    val speakers: List<RenpySpeakerStats>,
    val labels: List<RenpyLabelStats>,
    val files: List<RenpyFileStats>,
    val languages: List<RenpyLanguageStats>,
    val menus: Int,
) {
    companion object {
        /** Ren'Py's default reading speed is not defined; 200 words a minute is a common estimate. */
        const val WORDS_PER_MINUTE = 200

        fun of(project: Project): RenpyDialogueStats = CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(compute(project), PsiModificationTracker.MODIFICATION_COUNT)
        }

        fun compute(project: Project): RenpyDialogueStats {
            val psiManager = PsiManager.getInstance(project)
            val files = FileTypeIndex.getFiles(RenpyFileType, GlobalSearchScope.projectScope(project))
                .sortedBy { it.path }
                .mapNotNull { psiManager.findFile(it) }
            val base = project.basePath
            val total = RenpyCount()
            val speakers = LinkedHashMap<String, RenpyCount>()
            val labels = LinkedHashMap<RenpyDeclaration, RenpyCount>()
            val fileCounts = ArrayList<RenpyFileStats>()
            val languages = sortedMapOf<String, RenpyCount>()
            val translatedIds = HashMap<String, HashSet<String>>()
            val unused = HashMap<String, Int>()
            val dialogueIds = HashSet<String>()
            var menus = 0

            for (file in files) {
                val fileCount = RenpyCount()
                RenpyTranslationIds.ids(file).values.forEach { dialogueIds += it }
                for (say in PsiTreeUtil.collectElements(file) { it.node.elementType == RenpyElementTypes.SAY }) {
                    val translate = PsiTreeUtil.findFirstParent(say) { it.node?.elementType == RenpyElementTypes.TRANSLATE }
                    val texts = texts(say) ?: continue
                    if (translate != null) {
                        val language = RenpyTranslations.languageOf(translate) ?: continue
                        if (language == "None" || RenpyTranslations.identifierOf(translate) == null) continue
                        val count = languages.getOrPut(language) { RenpyCount() }
                        texts.forEach { count.add(it) }
                        continue
                    }
                    val parsedWho = SayCode.parseAll(say.text)?.firstOrNull()?.who ?: whoOfMonologue(say)
                    // A menu's line without a speaker is its caption, not dialogue.
                    if (parsedWho == null && say.parent?.parent?.node?.elementType == RenpyElementTypes.MENU) continue
                    val who = parsedWho ?: "narrator"
                    val speaker = speakers.getOrPut(who) { RenpyCount() }
                    val label = ownerLabel(say)
                    for (what in texts) {
                        total.add(what)
                        speaker.add(what)
                        fileCount.add(what)
                        label?.let { labels.getOrPut(it) { RenpyCount() }.add(what) }
                    }
                }
                for (translate in PsiTreeUtil.collectElements(file) { it.node.elementType == RenpyElementTypes.TRANSLATE }) {
                    val language = RenpyTranslations.languageOf(translate) ?: continue
                    val id = RenpyTranslations.identifierOf(translate) ?: continue
                    translatedIds.getOrPut(language) { HashSet() } += id
                    languages.getOrPut(language) { RenpyCount() }
                }
                menus += PsiTreeUtil.collectElements(file) { it.node.elementType == RenpyElementTypes.MENU }
                    .count { PsiTreeUtil.findFirstParent(it) { p -> p.node?.elementType == RenpyElementTypes.TRANSLATE } == null }
                if (fileCount.blocks > 0) {
                    val vf = file.virtualFile
                    val path = base?.let { vf.path.removePrefix(it).removePrefix("/") } ?: vf.name
                    fileCounts += RenpyFileStats(vf, path, fileCount)
                }
            }
            for ((language, ids) in translatedIds) unused[language] = ids.count { it !in dialogueIds }

            val speakerStats = speakers.map { (who, count) ->
                val decl = if (who == "narrator") null else RenpyIndex.find(RenpyIndexKeys.STORE, who, project).firstOrNull()
                RenpySpeakerStats(who, decl?.let { displayName(it) }, count, decl)
            }.sortedWith(compareByDescending<RenpySpeakerStats> { it.count.blocks }.thenByDescending { it.count.words }.thenByDescending { it.count.characters })
            val labelStats = labels.mapNotNull { (decl, count) ->
                val name = decl.name?.let { RenpyPsiUtil.fullLabelName(decl, it) } ?: return@mapNotNull null
                RenpyLabelStats(name, decl.containingFile.virtualFile, decl.textRange.startOffset, count)
            }.sortedByDescending { it.count.words }
            val languageStats = languages.map { (language, count) ->
                val ids = translatedIds[language].orEmpty()
                RenpyLanguageStats(language, count, ids.count { it in dialogueIds }, unused[language] ?: 0)
            }
            return RenpyDialogueStats(total, speakerStats, labelStats, fileCounts.sortedByDescending { it.count.words }, languageStats, menus)
        }

        /** What a say statement shows: one text, or one per paragraph of a monologue string. */
        fun texts(say: PsiElement): List<String>? {
            SayCode.parseAll(say.text)?.let { all -> return all.filter { !it.isClear }.map { it.what } }
            val literal = Regex("""(?s)r?("""+"\"\"\"|'''"+""")(.*?)\1""").find(say.text) ?: return null
            // Monologue mode: a paragraph per run of blank lines, whitespace collapsed inside one.
            return literal.groupValues[2].split(Regex("""[ \t]*\n[ \t]*\n\s*"""))
                .map { p -> SayCode.dialogueString("\"" + p.trim().replace("\"", "\\\"") + "\"") ?: p }
                .filter { it.isNotBlank() }
        }

        private fun whoOfMonologue(say: PsiElement): String? =
            Regex("""^\s*([A-Za-z_][A-Za-z_0-9.]*)\s""").find(say.text)?.groupValues?.get(1)?.takeIf { say.text.contains("\"\"\"") || say.text.contains("'''") }

        /** The label a statement is in: not `call x from y` or `menu name:`, which only mark a statement. */
        private fun ownerLabel(element: PsiElement): RenpyDeclaration? {
            var e: PsiElement? = element.parent
            while (e != null && e !is PsiFile) {
                if (e is RenpyDeclaration && e.kind == RenpyDeclKind.LABEL &&
                    e.parent?.node?.elementType.let { it != RenpyElementTypes.CALL && it != RenpyElementTypes.MENU }
                ) return e
                e = e.parent
            }
            return null
        }

        /** `define s = Character("Sylvie", ...)` → `Sylvie`; `Character(_("Sylvie"))` too. */
        fun displayName(decl: RenpyDeclaration): String? {
            val value = decl.text.substringAfter('=', "")
            return Regex("""Character\(\s*(?:_\(\s*)?[rRuU]?(["'])((?:\\.|(?!\1).)*)\1""").find(value)?.groupValues?.get(2)
        }
    }
}
