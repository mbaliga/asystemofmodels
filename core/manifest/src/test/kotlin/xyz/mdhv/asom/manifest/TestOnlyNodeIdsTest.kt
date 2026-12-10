package xyz.mdhv.asom.manifest

import kotlin.test.Test
import kotlin.test.assertEquals

class TestOnlyNodeIdsTest {
    @Test
    fun `main node ids equal the testFixtures key table`() {
        assertEquals(TestOnlyKeys.entries.map { it.nodeId }.toSet(), TestOnlyNodeIds.nodeIds)
    }
}
