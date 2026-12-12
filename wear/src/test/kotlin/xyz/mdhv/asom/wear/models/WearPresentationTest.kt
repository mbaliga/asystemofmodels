package xyz.mdhv.asom.wear.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import xyz.mdhv.asom.catalogue.OneClickCatalogue
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.engine.EngineConfig
import xyz.mdhv.asom.wear.ui.FakeWearHost
import xyz.mdhv.asom.inference.NoopEngine

class WearPresentationTest {
    @Test
    fun `the watch engine config equals the watch class context`() {
        // WearServiceLocator builds EngineConfig(nThreads = 2, nCtx = 1024); fit uses RamRule.classNCtx("watch").
        assertEquals(1024, RamRule.classNCtx("watch"))
        assertEquals(1024, EngineConfig(nThreads = 2, nCtx = 1024).nCtx)
    }

    @Test
    fun `the wearos starter is smollm2 360m q8 and it fits a 2 GB watch`() {
        val items = OneClickCatalogue.list(StarterCatalogue.load(), FakeWearHost(NoopEngine).profile)
        val starter = items.single { it.isStarter }
        assertEquals("smollm2-360m-instruct-q8", starter.entry.id)
        assertTrue(starter.fit.ok)
        assertTrue(items.none { it.entry.ciOnly })
    }

    @Test
    fun `wording matches the phone consent sheet`() {
        assertEquals("verified by asom project", WearPresentation.checksumSource("hashed"))
        assertEquals("HF-reported", WearPresentation.checksumSource("hf-reported"))
        assertEquals("third-party build", WearPresentation.publisherLabel("third-party-quantiser"))
        assertEquals("huggingface.co and its download CDN *.hf.co, e.g. us.aws.cdn.hf.co", WearPresentation.HOSTS_LINE)
    }

    @Test
    fun `chunk text reads the delta content and ignores a role-only chunk`() {
        val chunk = Json.parseToJsonElement("""{"choices":[{"index":0,"delta":{"content":"hi"}}]}""").jsonObject
        assertEquals("hi", WearPresentation.chunkText(chunk))
        assertEquals("", WearPresentation.chunkText(Json.parseToJsonElement("""{"choices":[{"delta":{"role":"assistant"}}]}""").jsonObject))
        assertEquals("", WearPresentation.chunkText(Json.parseToJsonElement("{}").jsonObject))
    }
}
