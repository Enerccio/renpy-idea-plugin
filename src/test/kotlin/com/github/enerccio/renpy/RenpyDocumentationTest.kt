package com.github.enerccio.renpy

import com.github.enerccio.renpy.docs.RenpyDocumentationProvider
import com.github.enerccio.renpy.docs.RenpyManual
import com.github.enerccio.renpy.docs.RenpyPythonDocumentationProvider
import com.github.enerccio.renpy.project.RenpyProjectSettings
import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.github.enerccio.renpy.sdk.RenpySdk
import com.github.enerccio.renpy.sdk.RenpySdkRegistry
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Path

/** Docs on hover from the SDK's own manual. Skipped unless RENPY_SDK_HOME points at an SDK. */
class RenpyDocumentationTest : BasePlatformTestCase() {
    private val sdkHome: Path? = System.getenv("RENPY_SDK_HOME")?.let { Path.of(it) }
    private var sdk: RenpySdk? = null

    override fun setUp() {
        super.setUp()
        if (sdkHome != null) {
            VfsRootAccess.allowRootAccess(testRootDisposable, sdkHome.toRealPath().toString(), sdkHome.toString())
            sdk = RenpySdkRegistry.getInstance().add(sdkHome, managed = false)
            RenpyProjectSettings.getInstance(project).sdkName = sdk!!.name
        }
    }

    override fun tearDown() {
        try {
            sdk?.let { RenpySdkRegistry.getInstance().remove(it.name) }
            RenpyProjectSettings.getInstance(project).sdkName = null
        } finally {
            super.tearDown()
        }
    }

    fun testTheManualIsRead() {
        val manual = sdk?.let { RenpyManual.of(it.home.resolve("doc"), it.version) } ?: return
        assertTrue(manual.api("renpy.pause")!!.definition!!.contains("pause"))
        assertTrue(manual.api("config.name")!!.html.isNotBlank())
        assertEquals("style_properties.html", manual.property("style", "xalign")!!.page)
        assertEquals("transform_properties.html", manual.property("transform", "zoom")!!.page)
        assertEquals("displaying_images.html", manual.statement("show")!!.page)
        assertEquals("conditional.html", manual.statement("pass")!!.page) // not ATL's pass
        assertEquals("transforms.html", manual.atlStatement("repeat")!!.page)
        assertEquals("screens.html", manual.screenStatement("vbox")!!.page)
        // Links point at the SDK's pages, which the popup opens.
        assertTrue(manual.api("renpy.pause")!!.html.contains("href=\"file:"))
    }

    /** The word under the mouse: what each one is documented as, by where it is. */
    fun testWordsInScripts() {
        sdk ?: return
        myFixture.configureByText(
            "script.rpy",
            """
            transform slide:
                xalign 0.0
                linear 1.0 xalign 1.0
                repeat
            screen hud():
                modal True
                vbox:
                    text "Hi" size 20
            style big:
                size 40
            label start:
                show eileen happy
                ${'$'} x = 1
                return
            """.trimIndent() + "\n",
        )
        fun docAt(marker: String, inMarker: Int = 0): String? {
            val offset = myFixture.file.text.indexOf(marker) + inMarker
            val leaf = myFixture.file.findElementAt(offset)
            val provider = RenpyDocumentationProvider()
            val target = provider.getCustomDocumentationElement(myFixture.editor, myFixture.file, leaf, offset) ?: return null
            return provider.generateDoc(target, leaf)
        }
        fun page(doc: String?) = doc?.let { Regex("""manual: (\w+)""").find(it)?.groupValues?.get(1) }
        assertEquals("transform_properties", page(docAt("xalign 0.0")))
        assertEquals("transforms", page(docAt("linear")))
        assertEquals("transforms", page(docAt("repeat")))
        assertEquals("screens", page(docAt("modal")))
        assertEquals("screens", page(docAt("vbox")))
        assertEquals("style_properties", page(docAt("size 20")))
        assertEquals("style_properties", page(docAt("size 40")))
        assertEquals("displaying_images", page(docAt("show eileen")))
        assertEquals("python", page(docAt("${'$'} x")))
        assertEquals("label", page(docAt("return")))
        // A label's name is the label itself, not the manual.
        assertNull(docAt("start:", 1))
    }

    /** `renpy.pause` and `config.name` in Python: the manual's entry, ahead of PyCharm's docstring. */
    fun testRenpyApiInPython() {
        sdk ?: return
        myFixture.configureByText("script.rpy", "define config.name = \"Game\"\nlabel start:\n    \$ renpy.pause(1.0)\n    \$ e = Character(\"Eileen\")\n")
        fun docAt(marker: String): String? {
            val offset = myFixture.file.text.indexOf(marker)
            val leaf = InjectedLanguageManager.getInstance(project).findInjectedElementAt(myFixture.file, offset) ?: return null
            return RenpyPythonDocumentationProvider().generateDoc(null, leaf)
        }
        assertTrue(docAt("pause(")!!.contains("manual:"))
        assertTrue(docAt("Character(")!!.contains("manual: dialogue"))
        // `define config.name`: the statement's own name, which the Ren'Py side documents.
        val offset = myFixture.file.text.indexOf("name =")
        val leaf = myFixture.file.findElementAt(offset)
        val provider = RenpyDocumentationProvider()
        val target = provider.getCustomDocumentationElement(myFixture.editor, myFixture.file, leaf, offset)
        assertTrue(target?.let { provider.generateDoc(it, leaf) }.orEmpty().contains("manual: config"))
    }

    /** A label (or screen, define...): its line, the comment above it, and where it is. */
    fun testDeclarationDoc() {
        val file = myFixture.configureByText("script.rpy", "## The game starts here.\n## It greets the player.\nlabel start:\n    return\n")
        val decl = PsiTreeUtil.findChildOfType(file, RenpyDeclaration::class.java)!!
        val doc = RenpyDocumentationProvider.declarationDoc(decl)!!
        assertTrue(doc, doc.contains("label start:") && doc.contains("The game starts here. It greets the player.") && doc.contains("script.rpy:3"))
    }
}
