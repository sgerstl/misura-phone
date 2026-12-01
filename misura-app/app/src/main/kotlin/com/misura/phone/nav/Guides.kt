package com.misura.phone.nav

import com.misura.core.agent.Guide
import com.misura.core.agent.GuideStart
import com.misura.core.agent.PlaceFact

/** The phone's own navigation when this build has one (debug builds install Google's Navigation SDK); otherwise Maps takes over. */
object Guides : Guide {
    @Volatile var engine: Guide? = null
    override suspend fun start(place: PlaceFact, mode: String) = engine?.start(place, mode) ?: GuideStart.Unavailable("not in this build")
    override suspend fun stop() = engine?.stop() ?: false
    override suspend fun status() = engine?.status()
}
