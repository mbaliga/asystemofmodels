import XCTest
@testable import AsomModels

final class CatalogueTests: XCTestCase {
    func testStarterCatalogueParsesAndIsOneClickValid() throws {
        let cat = try Catalogue.parse(TestPaths.fixture("fixtures/catalogue.starter.v1.json"))
        XCTAssertEqual(cat.version, 1)
        XCTAssertNotNil(cat.model("stories15m"))
        let stories = cat.model("stories15m")!
        XCTAssertTrue(stories.ciOnly)
        XCTAssertEqual(stories.files.first?.shaSource, "hashed")
        XCTAssertEqual(stories.files.first?.kvBytesPerToken, 6912)
        XCTAssertEqual(stories.files.first?.hosts, ["huggingface.co", "*.hf.co"])
        let result = OneClickCatalogue.validate(cat)
        XCTAssertTrue(result.rejected.isEmpty, "rejected: \(result.rejected)")
        XCTAssertFalse(result.valid.isEmpty)
    }

    func testFullCatalogueFixtureParses() throws {
        let cat = try Catalogue.parse(TestPaths.fixture("fixtures/catalogue.v1.json"))
        XCTAssertEqual(cat.version, 1)
    }

    func testVersionMustBeOne() {
        let json = Data("{\"version\":2,\"updatedAt\":\"x\",\"providers\":[],\"models\":[]}".utf8)
        XCTAssertThrowsError(try Catalogue.parse(json)) { err in
            XCTAssertEqual(err as? CatalogueError, .unsupportedVersion(2))
        }
    }

    func testUnknownKeysAreIgnored() throws {
        let json = Data("""
        {"version":1,"updatedAt":"x","futureKey":{"a":1},"providers":[],
         "models":[{"id":"m","family":"f","kind":"chat","newThing":true,"files":[]}]}
        """.utf8)
        let cat = try Catalogue.parse(json)
        XCTAssertEqual(cat.models.first?.id, "m")
        XCTAssertEqual(cat.models.first?.ciOnly, false)
    }

    func testMalformedIsATypedError() {
        XCTAssertThrowsError(try Catalogue.parse(Data("{\"version\":1}".utf8))) { err in
            guard case CatalogueError.malformed = err else { return XCTFail("expected malformed, got \(err)") }
        }
    }

    func testHostPattern() {
        XCTAssertTrue(HostPattern.matches("huggingface.co", ["huggingface.co", "*.hf.co"]))
        XCTAssertTrue(HostPattern.matches("us.aws.cdn.hf.co", ["huggingface.co", "*.hf.co"]))
        XCTAssertTrue(HostPattern.matches("CDN.HF.CO", ["*.hf.co"]))
        XCTAssertFalse(HostPattern.matches("hf.co", ["*.hf.co"]), "a wildcard needs at least one label")
        XCTAssertFalse(HostPattern.matches("evilhf.co", ["*.hf.co"]))
        XCTAssertFalse(HostPattern.matches("huggingface.co.evil.com", ["huggingface.co"]))
    }

    func testRamRule() {
        XCTAssertEqual(RamRule.need(bytes: 1000, kvBytesPerToken: 10, nCtx: 2048), 1000 + 20480 + 300 * 1024 * 1024)
        XCTAssertEqual(RamRule.classNCtx("watch"), 1024)
        XCTAssertEqual(RamRule.classNCtx("phone"), 2048)
        XCTAssertEqual(RamRule.roundUpToMiB(1), 1 << 20)
        XCTAssertEqual(RamRule.roundUpToMiB(1 << 20), 1 << 20)
        XCTAssertEqual(RamRule.permille("watch"), 600)
        XCTAssertEqual(RamRule.permille("tablet"), 700)
        XCTAssertEqual(RamRule.permille("desktop"), 750)
    }

    func testRejectionReasons() throws {
        let bad = try TestEntries.entry(url: "http://example.com/x/resolve/main/f.gguf", sha256: "zz", bytes: 0, hosts: [], format: "safetensors")
        let reasons = OneClickCatalogue.reasonsFor(bad)
        XCTAssertTrue(reasons.contains { $0.contains("licence") })
        XCTAssertTrue(reasons.contains { $0.contains("url must be https") })
        XCTAssertTrue(reasons.contains { $0.contains("sha256") })
        XCTAssertTrue(reasons.contains { $0.contains("bytes") })
        XCTAssertTrue(reasons.contains { $0.contains("format") })
        XCTAssertTrue(reasons.contains { $0.contains("hosts") })
        XCTAssertTrue(reasons.contains { $0.contains("kvBytesPerToken") })
    }

    func testSpecificityGrammar() {
        let p = DeviceProfile(deviceClass: "phone", os: "ubuntu-touch", arch: "aarch64", totalRamBytes: 1, freeStorageBytes: 1)
        XCTAssertEqual(OneClickCatalogue.specificity("phone", p), 1)
        XCTAssertEqual(OneClickCatalogue.specificity("phone:ubuntu-touch", p), 2)
        XCTAssertEqual(OneClickCatalogue.specificity("phone:ubuntu-touch-aarch64", p), 3)
        XCTAssertEqual(OneClickCatalogue.specificity("phone:ubuntu-touch-x86_64", p), 0)
        XCTAssertEqual(OneClickCatalogue.specificity("phone:android", p), 0)
        XCTAssertEqual(OneClickCatalogue.specificity("tablet", p), 0)
    }

    func testVerifiedRecordJsonShape() {
        let r = VerifiedRecord(modelId: "m1", sha256: "ab", bytes: 3, revision: nil, verifiedAt: "2026-12-09T00:00:00Z")
        XCTAssertEqual(r.jsonString(), "{\"modelId\":\"m1\",\"sha256\":\"ab\",\"bytes\":3,\"verifiedAt\":\"2026-12-09T00:00:00Z\"}")
        let r2 = VerifiedRecord(modelId: "m1", sha256: "ab", bytes: 3, revision: "rev", verifiedAt: "t")
        XCTAssertEqual(r2.jsonString(), "{\"modelId\":\"m1\",\"sha256\":\"ab\",\"bytes\":3,\"revision\":\"rev\",\"verifiedAt\":\"t\"}")
        XCTAssertEqual(VerifiedRecord.decode(Data(r2.jsonString().utf8)), r2)
    }

    func testModelLayoutNames() {
        let l = ModelLayout(root: URL(fileURLWithPath: "/r"))
        XCTAssertEqual(l.weights("m").path, "/r/m/weights.gguf")
        XCTAssertEqual(l.part("m").path, "/r/m/weights.gguf.part")
        XCTAssertEqual(l.verified("m").path, "/r/m/verified.json")
    }
}
