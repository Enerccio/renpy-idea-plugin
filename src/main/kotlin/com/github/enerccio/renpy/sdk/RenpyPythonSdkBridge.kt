package com.github.enerccio.renpy.sdk

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.projectRoots.impl.SdkConfigurationUtil
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.jetbrains.python.sdk.PythonSdkAdditionalData
import com.jetbrains.python.sdk.PythonSdkType
import java.io.IOException
import java.nio.file.Path

/**
 * Turns a Ren'Py SDK's bundled interpreter into a PyCharm Python SDK, so `renpy.*` and the exact
 * Python version (3.12 in 8.6) resolve without any manual interpreter setup.
 */
object RenpyPythonSdkBridge {
    fun pythonSdkName(sdk: RenpySdk): String = "${sdk.name} (bundled Python)"

    fun find(sdk: RenpySdk): Sdk? = ProjectJdkTable.getInstance().findJdk(pythonSdkName(sdk))

    /**
     * Must be called on the EDT. Creating the SDK runs the interpreter (to read its version and
     * paths) and the extra paths need file-system lookups, so that work runs under a modal
     * progress off the EDT; only registration happens on it.
     */
    fun findOrCreate(sdk: RenpySdk, project: Project? = null): Sdk {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val existing = find(sdk)
        if (existing != null && hasAddedPaths(existing, sdk)) return existing
        val (python, paths) = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            ThrowableComputable<Pair<Sdk, Set<VirtualFile>>, IOException> {
                (existing ?: createDetached(sdk)) to addedPaths(sdk)
            },
            "Setting Up Ren'Py's Bundled Python", false, project,
        )
        // Attach the extra paths only now: their file pointers then belong to a real SDK and are
        // disposed with it.
        val modificator = python.sdkModificator
        (modificator.sdkAdditionalData as? PythonSdkAdditionalData)?.setAddedPathsFromVirtualFiles(paths)
        ApplicationManager.getApplication().runWriteAction { modificator.commitChanges() }
        if (existing == null) SdkConfigurationUtil.addSdk(python)
        return python
    }

    /**
     * The SDK folder (so `import renpy` resolves) and the skeleton generator shim (so PyCharm's
     * skeleton generator can run on Ren'Py's Python, see [RenpyGeneratorShim]). Not on the EDT.
     */
    private fun addedPaths(sdk: RenpySdk): Set<VirtualFile> {
        val home = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sdk.home)
            ?: throw IOException("SDK folder not found: ${sdk.home}")
        return setOfNotNull(home, RenpyGeneratorShim.ensure())
    }

    /** Whether [python] already has both extra paths (Python SDKs made by v0.1 lack the shim). Cheap. */
    private fun hasAddedPaths(python: Sdk, sdk: RenpySdk): Boolean {
        val data = python.sdkAdditionalData as? PythonSdkAdditionalData ?: return false
        val have = addedPathsOf(data)
        return have == setOf(sdk.home, RenpyGeneratorShim.dir) && RenpyGeneratorShim.isCurrent()
    }

    /** The paths added to [data], read from its saved form (the getter is internal to the Python plugin). */
    private fun addedPathsOf(data: PythonSdkAdditionalData): Set<Path> {
        val element = org.jdom.Element("data")
        data.save(element)
        return element.getChildren("PATHS_ADDED_BY_USER_ROOT").mapNotNull { it.getAttributeValue("PATH_ADDED_BY_USER") }
            .map { Path.of(com.intellij.openapi.vfs.VfsUtilCore.urlToPath(it)) }.toSet()
    }

    /** Builds the Python SDK without registering it. Slow: runs the interpreter. Not on the EDT. */
    private fun createDetached(sdk: RenpySdk): Sdk {
        val python = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sdk.python)
            ?: throw IOException("Bundled Python not found: ${sdk.python}")
        return SdkConfigurationUtil.setupSdk(
            ProjectJdkTable.getInstance().allJdks, python, PythonSdkType.getInstance(), false, PythonSdkAdditionalData(),
            pythonSdkName(sdk),
        ) ?: throw IOException("Could not set up the bundled Python: ${sdk.python}")
    }

    /** Makes the SDK's Python the project interpreter. Must be called on the EDT. */
    fun applyToProject(project: Project, sdk: RenpySdk): Sdk {
        val python = findOrCreate(sdk, project)
        SdkConfigurationUtil.setDirectoryProjectSdk(project, python)
        return python
    }

    /** Removes the Python SDK created for [sdk], if any. Must be called on the EDT. */
    fun remove(sdk: RenpySdk) {
        val python = find(sdk) ?: return
        ApplicationManager.getApplication().runWriteAction { ProjectJdkTable.getInstance().removeJdk(python) }
    }
}
