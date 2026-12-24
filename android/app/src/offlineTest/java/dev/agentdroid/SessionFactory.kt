package dev.agentdroid

import dev.agentdroid.uniffi.Session
import dev.agentdroid.uniffi.SessionConfig
import dev.agentdroid.uniffi.newOfflineFixtureSession

object SessionFactory {
    const val IS_OFFLINE_TEST_VARIANT: Boolean = true
    const val MODE_LABEL: String = "Offline Fixture (No Internet)"
    val REQUIRED_TARGET_PACKAGE: String? = "dev.agentdroid.fixturetarget"

    fun createSession(config: SessionConfig, apiKey: String): Session =
        newOfflineFixtureSession(config = config)
}
