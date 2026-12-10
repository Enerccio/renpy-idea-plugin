package com.github.enerccio.renpy.translation

import com.github.enerccio.renpy.lang.RenpyFileType
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.DefaultFileTypeSpecificInputFilter
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.DataExternalizer
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor

/**
 * `translate <language> <identifier>:` blocks, read from the text of every Ren'Py file (they
 * usually live in `game/tl/<language>/`). Key: the identifier; value: `language:offset` entries,
 * separated by `;`. The key [LANGUAGES] lists the languages a file translates into.
 */
class RenpyTranslationIndex : FileBasedIndexExtension<String, String>() {
    override fun getName(): ID<String, String> = NAME
    override fun getVersion(): Int = 1
    override fun dependsOnFileContent(): Boolean = true
    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE
    override fun getValueExternalizer(): DataExternalizer<String> = EnumeratorStringDescriptor.INSTANCE
    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(RenpyFileType)

    override fun getIndexer(): DataIndexer<String, String, FileContent> = DataIndexer { input ->
        val result = HashMap<String, String>()
        val languages = LinkedHashSet<String>()
        for (m in BLOCK.findAll(input.contentAsText)) {
            val language = m.groupValues[1]
            val id = m.groupValues[2]
            if (language == "None" || id in NOT_DIALOGUE) continue
            languages += language
            val entry = "$language:${m.range.first + m.value.indexOf("translate")}"
            result.merge(id, entry) { a, b -> "$a;$b" }
        }
        if (languages.isNotEmpty()) result[LANGUAGES] = languages.joinToString(";")
        result
    }

    companion object {
        val NAME: ID<String, String> = ID.create("renpy.translations")
        const val LANGUAGES = "\u0000languages"
        private val BLOCK = Regex("""(?m)^[ \t]*translate[ \t]+([A-Za-z_][A-Za-z_0-9]*)[ \t]+([A-Za-z_0-9][A-Za-z_0-9]*)[ \t]*:""")
        private val NOT_DIALOGUE = setOf("strings", "python", "style")
    }
}
