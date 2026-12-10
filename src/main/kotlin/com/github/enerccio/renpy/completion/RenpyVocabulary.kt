package com.github.enerccio.renpy.completion

import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.sdk.RenpySdk
import com.google.gson.Gson
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** One screen language statement: its keywords, its style properties and whether it takes children. */
class RenpyScreenStatement {
    var keywords: List<String> = emptyList()
    var styles: List<String> = emptyList()
    var children: Any? = "many"

    val takesChildren: Boolean get() = children != 0 && children != 0.0
}

/**
 * Ren'Py's language vocabulary for completion, as `renpy_vocabulary.py` lists it from an SDK's own
 * registries (see that script). Field names match its JSON.
 */
class RenpyVocabulary {
    var version: String = ""
    var statements: List<String> = emptyList()
    var screen: Map<String, RenpyScreenStatement> = emptyMap()
    var style_prefixes: List<String> = emptyList()
    var atl_properties: List<String> = emptyList()
    var atl_warpers: List<String> = emptyList()
    var atl_keywords: List<String> = emptyList()
    var text_tags: Map<String, Boolean> = emptyMap()

    /** Every style property any screen statement takes (for `style` blocks). */
    val allStyleProperties: Set<String> by lazy { screen.values.flatMapTo(sortedSetOf()) { it.styles } }

    companion object {
        fun parse(json: String): RenpyVocabulary = Gson().fromJson(json, RenpyVocabulary::class.java)
    }
}

/**
 * The vocabulary for a project: generated once per SDK with that SDK's Python and cached in the
 * IDE's system folder. Until that is done (or without an SDK) the copy bundled for 8.6.2 is used.
 */
@Service(Service.Level.APP)
class RenpyVocabularyService {
    private val bundled: RenpyVocabulary by lazy {
        val json = javaClass.getResourceAsStream(BUNDLED)?.use { String(it.readBytes(), Charsets.UTF_8) }
            ?: throw IllegalStateException("missing $BUNDLED")
        RenpyVocabulary.parse(json)
    }
    private val loaded = ConcurrentHashMap<String, RenpyVocabulary>()
    private val generating = ConcurrentHashMap.newKeySet<String>()

    fun forProject(project: Project): RenpyVocabulary {
        val sdk = RenpyProjectSettings.getInstance(project).sdk ?: return bundled
        return forSdk(sdk) ?: bundled
    }

    /** The SDK's own vocabulary if it is ready; otherwise starts making it and returns null. */
    fun forSdk(sdk: RenpySdk): RenpyVocabulary? {
        val key = cacheKey(sdk)
        loaded[key]?.let { return it }
        val file = cacheDir.resolve("$key.json")
        if (Files.isRegularFile(file)) {
            try {
                return RenpyVocabulary.parse(Files.readString(file)).also { loaded[key] = it }
            } catch (e: Exception) {
                logger<RenpyVocabularyService>().warn("Unreadable vocabulary $file; making it again", e)
            }
        }
        if (sdk.isValid && generating.add(key)) {
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    generate(sdk, file)?.let { loaded[key] = it }
                } finally {
                    generating.remove(key)
                }
            }
        }
        return null
    }

    private fun generate(sdk: RenpySdk, target: Path): RenpyVocabulary? = try {
        val script = cacheDir.resolve("renpy_vocabulary.py")
        Files.createDirectories(cacheDir)
        javaClass.getResourceAsStream(SCRIPT)?.use { Files.write(script, it.readBytes()) }
        val output = CapturingProcessHandler(
            GeneralCommandLine(sdk.python.toString(), "-I", script.toString(), sdk.home.toString()).withCharset(Charsets.UTF_8),
        ).runProcess(120_000)
        if (output.exitCode != 0 || output.isTimeout) {
            logger<RenpyVocabularyService>().warn("Could not list ${sdk.name}'s vocabulary (exit ${output.exitCode}): ${output.stderr.takeLast(2000)}")
            null
        } else {
            val vocabulary = RenpyVocabulary.parse(output.stdout)
            Files.writeString(target, output.stdout)
            vocabulary
        }
    } catch (e: IOException) {
        logger<RenpyVocabularyService>().warn("Could not list ${sdk.name}'s vocabulary", e)
        null
    }

    private fun cacheKey(sdk: RenpySdk): String =
        "${sdk.version}-${Integer.toHexString(sdk.homePath.hashCode())}-v$FORMAT"

    private val cacheDir: Path get() = Path.of(PathManager.getSystemPath(), "renpy-support", "vocabulary")

    companion object {
        private const val BUNDLED = "/renpy/vocabulary/renpy-8.6.2.json"
        private const val SCRIPT = "/renpy/vocabulary/renpy_vocabulary.py"

        /** Bump when the script's output changes, so cached files are made again. */
        private const val FORMAT = 1

        fun getInstance(): RenpyVocabularyService = service()
    }
}
