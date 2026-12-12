package com.github.enerccio.renpy.project

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.backend.observation.Observation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Runs work once the opened project is configured.
 *
 * A project can open from the cached project model; a moment later PyCharm reloads the model from
 * `.idea` and replaces it, dropping changes made in between (excluded folders, the interpreter).
 * That reload is a startup activity tracked as configuration, so [Observation.awaitConfiguration]
 * returns only after it. The wait runs in this project-scoped coroutine, never inside a startup
 * activity: those are tracked too, and one waiting for configuration would wait for itself.
 */
@Service(Service.Level.PROJECT)
class RenpyProjectConfigured(private val project: Project, private val scope: CoroutineScope) {
    fun whenConfigured(what: String, action: suspend () -> Unit) {
        scope.launch {
            val start = System.currentTimeMillis()
            Observation.awaitConfiguration(project)
            logger<RenpyProjectConfigured>().info("Project configured after ${System.currentTimeMillis() - start} ms: $what")
            try {
                action()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                logger<RenpyProjectConfigured>().warn("Could not $what", e)
            }
        }
    }

    companion object {
        fun getInstance(project: Project): RenpyProjectConfigured = project.service()
    }
}
