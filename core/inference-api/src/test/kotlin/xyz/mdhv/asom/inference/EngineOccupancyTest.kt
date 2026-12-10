package xyz.mdhv.asom.inference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject

class EngineOccupancyTest {
    @Test
    fun `the default occupancy is idle and NoopEngine compiles unchanged`() {
        assertEquals(EngineOccupancy(0, false, null, null), NoopEngine.occupancy())
        val anonymous = object : LocalEngine {
            override val hasLocalEngine = false
            override suspend fun chatCompletion(rawRequest: JsonObject) = rawRequest
        }
        assertEquals(EngineOccupancy.IDLE, anonymous.occupancy())
    }

    @Test
    fun `an engine can override the occupancy`() {
        val e = object : LocalEngine {
            override val hasLocalEngine = true
            override suspend fun chatCompletion(rawRequest: JsonObject) = rawRequest
            override fun occupancy() = EngineOccupancy(2, true, "m", 4_000)
        }
        assertEquals(2, e.occupancy().queued)
        assertEquals("m", e.occupancy().loadedModelId)
    }
}
