package com.lagradost.cloudstream3.plugins

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.api.Log
import com.lagradost.cloudstream3.utils.extractorApis
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val PLUGIN_TAG = "PluginInstance"

abstract class BasePlugin {

    /** Optional native integration; call only after the host advertises the required capabilities. */
    fun registerContinueWatchingSource(
        provider: MainAPI,
        source: com.lagradost.cloudstream3.resume.ContinueWatchingSource,
    ): com.lagradost.cloudstream3.resume.ResumeRegistration {
        // a copy made only for its settings page: the real registration is in the sandbox, but a login on that page still has to reach the rows
        if (registrationSuppressed) return object : com.lagradost.cloudstream3.resume.ResumeRegistration {
            override fun close() {}
            override fun invalidate() { com.lagradost.cloudstream3.resume.NativeResumeBridge.invalidate() }
        }
        val owner = requireNotNull(filename) { "Plugin must be loaded before registering resume support" }
        require(provider.sourcePlugin == owner && APIHolder.allProviders.any { it === provider }) {
            "Resume handlers must belong to this plugin's registered provider"
        }
        return com.lagradost.cloudstream3.resume.NativeResumeBridge.register(
            com.lagradost.cloudstream3.resume.ResumeSourceKey(owner, provider.name), source)
    }

    /**
     * Used to register providers instances of MainAPI
     * @param element MainAPI provider you want to register
     */
    fun registerMainAPI(element: MainAPI) {
        if (registrationSuppressed) return
        Log.i(PLUGIN_TAG, "Adding ${element.name} (${element.mainUrl}) MainAPI")
        element.sourcePlugin = this.filename
        APIHolder.allProviders.add(element)
        APIHolder.addPluginMapping(element)
    }

    /**
     * Used to register extractor instances of ExtractorApi
     * @param element ExtractorApi provider you want to register
     */
    fun registerExtractorAPI(element: ExtractorApi) {
        if (registrationSuppressed) return
        Log.i(PLUGIN_TAG, "Adding ${element.name} (${element.mainUrl}) ExtractorApi")
        element.sourcePlugin = this.filename
        extractorApis.add(element)
    }

    /**
     * Called when your Plugin is being unloaded
     */
    @Throws(Throwable::class)
    open fun beforeUnload() {
    }

    /**
     * Called when your Plugin is loaded
     */
    @Throws(Throwable::class)
    open fun load() {
    }

    /** Full file path to the plugin. */
    @Deprecated(
        "Renamed to `filename` to follow conventions",
        replaceWith = ReplaceWith("filename"),
        level = DeprecationLevel.ERROR
    )
    var __filename: String?
        get() = filename
        set(value) {
            filename = value
        }
    var filename: String? = null

    companion object {
        /** True on the current thread while the app makes a copy of an extension only to show its settings page (the extension itself runs in the sandbox): nothing it registers counts */
        var registrationSuppressed: Boolean
            get() = isRegistrationSuppressedForCurrentThread()
            set(value) = setRegistrationSuppressedForCurrentThread(value)
    }

    @Serializable
    class Manifest {
        @JsonProperty("name") @SerialName("name")
        var name: String? = null

        @JsonProperty("pluginClassName") @SerialName("pluginClassName")
        var pluginClassName: String? = null

        @JsonProperty("requiresResources") @SerialName("requiresResources")
        var requiresResources: Boolean = false

        @JsonProperty("version") @SerialName("version")
        var version: Int? = null
    }
}
