package com.github.enerccio.renpy.index

import com.github.enerccio.renpy.psi.RenpyDeclaration
import com.intellij.openapi.project.Project
import com.github.enerccio.renpy.decompile.RenpyDecompiledScripts
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.psi.stubs.StringStubIndexExtension
import com.intellij.psi.stubs.StubIndex
import com.intellij.psi.stubs.StubIndexKey

object RenpyIndexKeys {
    @JvmField val LABELS: StubIndexKey<String, RenpyDeclaration> = StubIndexKey.createIndexKey("renpy.labels")
    @JvmField val SCREENS: StubIndexKey<String, RenpyDeclaration> = StubIndexKey.createIndexKey("renpy.screens")

    /** Keyed by image tag (the first word of the image name). */
    @JvmField val IMAGES: StubIndexKey<String, RenpyDeclaration> = StubIndexKey.createIndexKey("renpy.images")
    @JvmField val TRANSFORMS: StubIndexKey<String, RenpyDeclaration> = StubIndexKey.createIndexKey("renpy.transforms")
    @JvmField val STYLES: StubIndexKey<String, RenpyDeclaration> = StubIndexKey.createIndexKey("renpy.styles")

    /** Every store name: define, default, transform, and top-level python assignments/defs. */
    @JvmField val STORE: StubIndexKey<String, RenpyDeclaration> = StubIndexKey.createIndexKey("renpy.store")

    /** Store names bound to a Character(...) in a define/default/python assignment. */
    @JvmField val CHARACTERS: StubIndexKey<String, RenpyDeclaration> = StubIndexKey.createIndexKey("renpy.characters")
}

abstract class RenpyStubIndex(private val key: StubIndexKey<String, RenpyDeclaration>) :
    StringStubIndexExtension<RenpyDeclaration>() {
    override fun getKey(): StubIndexKey<String, RenpyDeclaration> = key
    override fun getVersion(): Int = super.getVersion() + 3
}

class RenpyLabelIndex : RenpyStubIndex(RenpyIndexKeys.LABELS)
class RenpyScreenIndex : RenpyStubIndex(RenpyIndexKeys.SCREENS)
class RenpyImageIndex : RenpyStubIndex(RenpyIndexKeys.IMAGES)
class RenpyTransformIndex : RenpyStubIndex(RenpyIndexKeys.TRANSFORMS)
class RenpyStyleIndex : RenpyStubIndex(RenpyIndexKeys.STYLES)
class RenpyStoreIndex : RenpyStubIndex(RenpyIndexKeys.STORE)
class RenpyCharacterIndex : RenpyStubIndex(RenpyIndexKeys.CHARACTERS)

object RenpyIndex {
    /**
     * The game (project files) plus the SDK's `renpy/common`. Not all libraries: the bundled
     * Python's library root is the whole SDK, whose launcher and sample games define labels too.
     */
    fun scope(project: Project): GlobalSearchScope {
        val game = gameScope(project)
        val common = RenpySdkCommon.dir(project) ?: return game
        return game.union(GlobalSearchScopesCore.directoryScope(project, common, true))
    }

    /**
     * Only the game's own files (for duplicate checks): the project's, and the scripts the game
     * has only compiled, decompiled.
     */
    fun gameScope(project: Project): GlobalSearchScope {
        val project0 = GlobalSearchScope.projectScope(project)
        val decompiled = RenpyDecompiledScripts.getInstance(project).roots()
        if (decompiled.isEmpty()) return project0
        return project0.union(GlobalSearchScopesCore.directoriesScope(project, true, *decompiled.toTypedArray()))
    }

    fun find(key: StubIndexKey<String, RenpyDeclaration>, name: String, project: Project,
             scope: GlobalSearchScope = scope(project)): Collection<RenpyDeclaration> =
        StubIndex.getElements(key, name, project, scope, RenpyDeclaration::class.java)

    /** Keys that have at least one declaration in [scope]. */
    fun allKeys(key: StubIndexKey<String, RenpyDeclaration>, project: Project, scope: GlobalSearchScope = scope(project)): Collection<String> {
        val candidates = mutableListOf<String>()
        StubIndex.getInstance().processAllKeys(key, { candidates += it; true }, scope)
        // The key list may still hold keys of files that are gone or out of scope.
        val index = StubIndex.getInstance()
        return candidates.filter { index.getContainingFilesIterator(key, it, project, scope).hasNext() }
    }
}
