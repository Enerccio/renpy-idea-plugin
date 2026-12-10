package com.github.enerccio.renpy.sdk

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import java.nio.file.Path

/**
 * IDE-wide list of Ren'Py SDKs, shared by all projects (the "Tomcat installations" list).
 * Projects refer to an SDK by [RenpySdk.name].
 */
@Service(Service.Level.APP)
@State(name = "RenpySdks", storages = [Storage("renpy-sdks.xml")])
class RenpySdkRegistry : PersistentStateComponent<RenpySdkRegistry.RegistryState> {

    class Entry {
        var name: String = ""
        var home: String = ""
        var version: String = ""
        var managed: Boolean = false
    }

    class RegistryState {
        var sdks: MutableList<Entry> = mutableListOf()
        var installRoot: String? = null
    }

    private var state = RegistryState()

    override fun getState(): RegistryState = state
    override fun loadState(state: RegistryState) {
        this.state = state
    }

    @Synchronized
    fun sdks(): List<RenpySdk> = state.sdks.map { RenpySdk(it.name, it.home, it.version, it.managed) }

    fun find(name: String?): RenpySdk? = name?.let { n -> sdks().firstOrNull { it.name == n } }

    fun findByHome(home: Path): RenpySdk? {
        val normalized = home.toAbsolutePath().normalize().toString()
        return sdks().firstOrNull { Path.of(it.homePath).toAbsolutePath().normalize().toString() == normalized }
    }

    /** Newest valid SDK, by version. */
    fun newest(): RenpySdk? = sdks().filter { it.isValid }.maxWithOrNull(compareBy(RenpyVersion.COMPARATOR) { it.version })

    /** Registers the SDK at [home] (or returns the existing entry). Throws if [home] is not an SDK. */
    fun add(home: Path, managed: Boolean): RenpySdk {
        require(RenpySdkLayout.isSdkHome(home)) { "Not a Ren'Py SDK (no renpy.py and renpy/): $home" }
        findByHome(home)?.let { return it }
        val full = RenpySdkLayout.readFullVersion(home) ?: "unknown"
        val version = RenpySdkLayout.shortVersion(full)
        val sdk = synchronized(this) {
            val taken = state.sdks.map { it.name }.toSet()
            var name = "Ren'Py $version"
            var i = 2
            while (name in taken) name = "Ren'Py $version (${i++})"
            state.sdks += Entry().also {
                it.name = name
                it.home = home.toAbsolutePath().normalize().toString()
                it.version = version
                it.managed = managed
            }
            RenpySdk(name, home.toAbsolutePath().normalize().toString(), version, managed)
        }
        fireChanged()
        return sdk
    }

    fun remove(name: String) {
        synchronized(this) { state.sdks.removeIf { it.name == name } }
        fireChanged()
    }

    /** Where downloaded SDKs go; `~/.renpy-sdks` unless the user changed it. */
    var installRoot: Path
        get() = state.installRoot?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"), ".renpy-sdks")
        set(value) {
            state.installRoot = value.toString()
        }

    private fun fireChanged() {
        ApplicationManager.getApplication().messageBus.syncPublisher(TOPIC).sdksChanged()
    }

    fun interface Listener {
        fun sdksChanged()
    }

    companion object {
        @JvmField
        val TOPIC: Topic<Listener> = Topic.create("Ren'Py SDKs changed", Listener::class.java)

        fun getInstance(): RenpySdkRegistry = service()
    }
}
