# Test resource provenance

`kotlin_route_records.jsonl` was produced on 2026-12-09 by the JVM lane, not hand-written: a throwaway JUnit test in
`core/catalogue` (not committed) built two `DownloadHopEvent`s, mapped them with `DownloadHopEvent.toRouteRecord("asom")`
(`core/catalogue/.../download/Download.kt`) and encoded them with `Json.encodeToString(RouteRecord.serializer(), ...)`
(kotlinx.serialization defaults: `encodeDefaults = false`, so `bytesOut = 0`, the null token fields and
`costBasis = NONE` are omitted, and the `Egress` enum is written by constant name, `"DOWNLOAD"`). The two lines are copied
verbatim. The Swift `RouteRecord` decoder must accept exactly this shape (lower-casing the egress, defaulting
`bytesOut` to 0), see `LedgerTests.testParsesRowsWrittenByTheKotlinLane`.
