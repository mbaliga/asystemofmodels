package xyz.mdhv.asom.mesh.conformance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The lab vector families whose checkers were promoted with the code, run against the PROMOTED modules and the lab's vector files read IN PLACE
 * (`lab/conformance`, never copied). The checkers are the lab runner's own, with the server, router and W00/W01/W02/W03 families left out (the
 * contract families are in `:core:contract`'s S3ContractTest; the router families belong to s3-mesh-router). The per-family line is printed in the
 * CI log: `family <F>: <n> vectors, <pass> pass, <fail> fail, ...`.
 */
class MeshFamiliesTest {
    private val families = listOf("W04", "W05", "W06", "W07", "W07p", "L01", "L02", "M01", "M02", "M03", "M04", "M05", "M06")

    @Test
    fun `every promoted family passes every normative vector, non-vacuously`() {
        val report = Suite.run(families)
        val lines = report.render()
        println("==== lab conformance families against the promoted modules (oracle: self) ====")
        report.families.forEach { println(it.line()) }
        println("==== laws ====")
        print(lines)
        assertTrue(report.loaded.problems.isEmpty(), "vector envelope problems: ${report.loaded.problems}")
        for (f in report.families) {
            assertTrue(f.implemented, "family ${f.family} has no checker")
            assertEquals(emptyList(), f.vacuity(), "family ${f.family} is vacuous")
            assertEquals(0, f.fail, "family ${f.family} has failing vectors")
            assertTrue(f.normativeCount > 0 && f.pass == f.normativeCount, "family ${f.family}: ${f.pass}/${f.normativeCount}")
        }
        assertEquals(emptyList(), IndexCheck.problems(), "INDEX.json")
    }
}
