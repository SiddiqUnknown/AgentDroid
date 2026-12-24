package dev.agentdroid

import dev.agentdroid.uniffi.Session
import dev.agentdroid.uniffi.SessionConfig

object SessionFactory {
    const val IS_OFFLINE_TEST_VARIANT: Boolean = false
    const val MODE_LABEL: String = "Gemini HTTP"
    val REQUIRED_TARGET_PACKAGE: String? = null

    fun createSession(config: SessionConfig, apiKey: String): Session =
        Session(config = config, apiKey = apiKey)
}
