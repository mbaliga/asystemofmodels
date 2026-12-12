package xyz.mdhv.asom.manifest

/**
 * The node ids of the published TEST-ONLY keys (`lab/conformance/keys/TEST-ONLY-keys.json`). Production verification refuses them with
 * `TEST_ONLY_KEY` (LAB_SPEC 4.5, vector M03-141). Only the public node ids live in main; the private scalars are in `testFixtures`
 * (`TestOnlyKeys`), and `TestOnlyNodeIdsTest` fails if the two ever differ.
 */
object TestOnlyNodeIds {
    val nodeIds: Set<String> = setOf(
        "vaw93hb8yBZTX2LebYgzri1pfOnBlRIILoBLiyK_eN4",
        "idgZ8sjS2Fz_gsDBjfMRF3rH08Z6lwdee3U3OoPlVGE",
        "Ees1kUrYV_JxZfeLes0ifZTbzDZgbHOzSicMPUhhxlA",
        "Fs7m5h_0Asnep04eOQ30T6BtAI6rXroeBjGk82GQWj8",
    )

    fun isTestOnly(nodeId: String): Boolean = nodeId in nodeIds
}
