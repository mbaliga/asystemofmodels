package xyz.mdhv.asom.meshrouter.conformance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun routerChecker(family: String): FamilyChecker? = when (family) {
    "R01" -> R01Checker()
    "R02" -> R02Checker()
    "R03" -> R03Checker()
    "R04" -> R04Checker()
    "R05" -> R05Checker()
    "R06" -> R06Checker()
    "M08" -> M08Checker()
    else -> null
}

/**
 * The lab router vector families R01 to R06 and M08, read IN PLACE from `lab/conformance` (never copied) and run against the PROMOTED `:core:mesh-router`, with the lab's
 * own checkers (S3_PLAN 4.2: the lab configuration has `tieBandPermille` 0; the snapshot of these worlds carries no tie key, so the tie-break is off). Each family prints
 * `family <F>: <n> vectors, <pass> pass, <fail> fail, ...`.
 */
class RouterFamiliesTest {
    @Test
    fun `R01 to R06 and M08 pass every normative vector against the promoted router, non-vacuously`() {
        val loaded = VectorLoader.loadAll()
        println("==== lab router families against :core:mesh-router (oracle: self) ====")
        var total = 0
        for (fam in listOf("R01", "R02", "R03", "R04", "R05", "R06", "M08")) {
            val checker = routerChecker(fam)!!
            val results = loaded.forFamily(fam).map { it to checker.check(it) }
            val normative = results.filter { it.first.normative }
            val pass = normative.count { it.second is Outcome.Pass }
            val fail = normative.filter { it.second is Outcome.Fail }
            println("family $fam: ${normative.size} vectors, $pass pass, ${fail.size} fail, oracle: ${results.map { it.first.oracle }.groupingBy { it }.eachCount().entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }}")
            checker.laws.forEach { println("  law $fam/${it.key}: ${it.value} cases") }
            fail.forEach { println("  FAIL ${it.first.id}: ${(it.second as Outcome.Fail).why}") }
            assertTrue(normative.isNotEmpty(), "family $fam has no normative vectors")
            assertEquals(emptyList(), checker.requiredLaws.filter { (checker.laws[it] ?: 0) == 0 }, "family $fam is vacuous")
            assertEquals(0, fail.size, "family $fam has failing vectors: ${fail.map { it.first.id }}")
            total += normative.size
        }
        assertTrue(loaded.problems.isEmpty(), "vector envelope problems: ${loaded.problems}")
        println("router families R01-R06 + M08: $total normative vectors, all pass")
    }
}
