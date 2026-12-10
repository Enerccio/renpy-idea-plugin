package com.github.enerccio.renpy.sdk

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.projectRoots.impl.SdkConfigurationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.jetbrains.python.sdk.PythonSdkAdditionalData
import com.jetbrains.python.sdk.PythonSdkType
import java.io.IOException

/**
 * Turns a Ren'Py SDK's bundled interpreter into a PyCharm Python SDK, so `renpy.*` and the exact
 * Python version (3.12 in 8.6) resolve without any manual interpreter setup.
 */
object RenpyPythonSdkBridge {
    fun pythonSdkName(sdk: RenpySdk): String = "${sdk.name} (bundled Python)"

    fun find(sdk: RenpySdk): Sdk? = ProjectJdkTable.getInstance().findJdk(pythonSdkName(sdk))

    /** Must be called on the EDT. */
    fun findOrCreate(sdk: RenpySdk): Sdk {
        ApplicationManager.getApplication().assertIsDispatchThread()
        find(sdk)?.let { return it }
        val fs = LocalFileSystem.getInstance()
        val python = fs.refreshAndFindFileByNioFile(sdk.python)
            ?: throw IOException("Bundled Python not found: ${sdk.python}")
        val home = fs.refreshAndFindFileByNioFile(sdk.home)
            ?: throw IOException("SDK folder not found: ${sdk.home}")

        val created = SdkConfigurationUtil.setupSdk(
            ProjectJdkTable.getInstance().allJdks, python, PythonSdkType.getInstance(), PythonSdkAdditionalData(),
            pythonSdkName(sdk),
        )
        // Only now attach the SDK folder (so `import renpy` resolves): its file pointer then
        // belongs to a real SDK and is disposed with it.
        val modificator = created.sdkModificator
        (modificator.sdkAdditionalData as? PythonSdkAdditionalData)?.setAddedPathsFromVirtualFiles(setOf(home))
        ApplicationManager.getApplication().runWriteAction { modificator.commitChanges() }
        SdkConfigurationUtil.addSdk(created)
        return created
    }

    /** Makes the SDK's Python the project interpreter. Must be called on the EDT. */
    fun applyToProject(project: Project, sdk: RenpySdk): Sdk {
        val python = findOrCreate(sdk)
        SdkConfigurationUtil.setDirectoryProjectSdk(project, python)
        return python
    }

    /** Removes the Python SDK created for [sdk], if any. Must be called on the EDT. */
    fun remove(sdk: RenpySdk) {
        val python = find(sdk) ?: return
        ApplicationManager.getApplication().runWriteAction { ProjectJdkTable.getInstance().removeJdk(python) }
    }
}
