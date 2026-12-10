package xyz.mdhv.asom.ut

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.Failover
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.mesh.ledger.JsonlSink
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException

/** S3: the ledger file holds contract rows (A9 columns), fails closed, and still reads every row the S2 build wrote. */
class ContractLedgerTest {
    private inline fun <T> inTemp(block: (java.nio.file.Path) -> T): T {
        val dir = Files.createTempDirectory("asom-ut-cl-")
        try {
            return block(dir.resolve("ledger").resolve("ledger.jsonl").also { Files.createDirectories(it.parent) })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun peerTerminal(i: Int) = RouteRecord(
        ts = 1_000L + i, callerPkg = UT_CALLER_PKG, requestedModel = "stories15m", servedProvider = "peer:abc", servedModel = "stories15m", egress = Egress.PEER,
        bytesOut = 10, tokensOut = 5, latencyMs = 40, status = 200, requestId = "r$i", attemptId = "a$i", phase = Phase.OUTCOME, attemptIndex = 0, reach = Egress.PEER,
        terminal = true, servedClass = Egress.PEER, peerNode = "abc", peerAlias = "alias", peerPath = xyz.mdhv.asom.contract.PeerPath.LAN, bytesIn = 20,
    )

    @Test
    fun aContractRowRoundTripsThroughTheFile() = inTemp { file ->
        val l = FileLedger.open(file)!!
        val rows = listOf(peerTerminal(1), peerTerminal(2).copy(failover = Failover.PEER_LOST, adviceCode = "none", adviceDetail = "m=;want="))
        try { rows.forEach { l.append(it) } } finally { l.close() }
        val back = LedgerFile.scan(file, 0, 10).map { ContractRows.fromRow(it) }
        assertEquals(rows, back, "the A9 and A6 members survive the file")
    }

    @Test
    fun rowsTheS2BuildWroteAreReadUnchanged() = inTemp { file ->
        // the S2 writer (the lab sink) with the S2 row type: a file from an installed S2 app
        val s2 = listOf(
            xyz.mdhv.asom.mesh.ledger.LabRouteRecord(ts = 5, callerPkg = "self-ui:xyz.mdhv.asom.ut", requestedModel = "m", egress = xyz.mdhv.asom.mesh.ledger.LabEgress.LOCAL, status = 200),
            xyz.mdhv.asom.mesh.ledger.LabRouteRecord(
                ts = 6, callerPkg = "self-ui:xyz.mdhv.asom.ut", requestedModel = "https://catalogue.example/m", egress = xyz.mdhv.asom.mesh.ledger.LabEgress.DOWNLOAD,
                costBasis = "none", status = 200,
            ),
        )
        JsonlSink(file).use { s -> s2.forEach { s.append(it) } }
        val before = Files.readAllBytes(file)
        val l = FileLedger.open(file)
        assertNotNull(l, "an S2 file opens")
        try {
            val back = l!!.rows(0, 10)
            assertEquals(2, back.size)
            assertEquals(Egress.LOCAL, ContractRows.fromRow(back[0]).egress)
            assertEquals(Egress.DOWNLOAD, ContractRows.fromRow(back[1]).egress)
            // appending a contract row after S2 rows leaves the old bytes alone, and the new row is a superset-free S2-shaped line
            l.append(peerTerminal(3))
        } finally {
            l!!.close()
        }
        val after = Files.readAllBytes(file)
        assertTrue(after.copyOf(before.size).contentEquals(before), "no S2 byte was rewritten (a dual reader, not a migration)")
        val newest = String(after, Charsets.UTF_8).trimEnd().lines().last()
        assertTrue(!newest.contains("failover") && !newest.contains("adviceCode"), "a row without A6 members is byte-for-byte the S2 shape")
        assertEquals(3, LedgerFile.scan(file, 0, 10).size)
    }

    @Test
    fun aMalformedRowIsRefusedAndNothingIsWritten() = inTemp { file ->
        val l = FileLedger.open(file)!!
        try {
            val sizeBefore = Files.size(file)
            // a mesh row that does not name its session, and an attempt row with no phase: both break row rules
            val bad = listOf(
                peerTerminal(1).copy(terminal = false, meshKind = MeshKind.INFER_SENT, phase = null, sessionId = null),
                peerTerminal(2).copy(costEst = 1.0, costBasis = xyz.mdhv.asom.contract.CostBasis.USAGE, terminal = false, meshKind = MeshKind.DIAL, sessionId = "s", attemptId = null, phase = Phase.INTENT),
            )
            for (b in bad) assertFailsWith<LedgerWriteException> { l.append(b) }
            assertEquals(sizeBefore, Files.size(file), "a refused row leaves the file as it was")
            l.append(peerTerminal(9))
            assertEquals(1, LedgerFile.scan(file, 0, 10).size, "the ledger still works after a refusal")
        } finally {
            l.close()
        }
    }

    @Test
    fun aDamagedFileFailsStartingClosed() = inTemp { file ->
        Files.writeString(file, "{\"ts\":1}\n")
        assertEquals(null, FileLedger.open(file), "a complete line that is not a row refuses to open (FC-1)")
    }

    @Test
    fun theUiProjectionIsTheContractRowsOwnColumns() {
        val rec = UiProjection.project(peerTerminal(1))
        for (c in UiProjection.COLUMNS) assertNotNull(rec[c], "projected member $c")
        assertTrue((rec["provenance"] as xyz.mdhv.asom.manifest.json.JString).value.startsWith("served by peer:alias/stories15m"))
    }
}
