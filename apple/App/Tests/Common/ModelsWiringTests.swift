import XCTest
import AsomModels
#if os(watchOS)
@testable import AsomWatch
#else
@testable import AsomMobile
#endif

/// Compiled into both unit-test bundles. Wiring only: the bundled catalogue parses and validates, the device profile is
/// sane, CI-only models are hidden by default, and the engine is either real or the documented stub.
final class ModelsWiringTests: XCTestCase {
    private func bundledCatalogue() throws -> Catalogue {
        let url = try XCTUnwrap(Bundle.main.url(forResource: "catalogue.starter.v1", withExtension: "json"))
        return try Catalogue.parse(Data(contentsOf: url))
    }

    func testBundledCatalogueIsOneClickValid() throws {
        let cat = try bundledCatalogue()
        let result = OneClickCatalogue.validate(cat)
        XCTAssertTrue(result.rejected.isEmpty, "\(result.rejected)")
        XCTAssertNotNil(cat.model("smollm2-135m-instruct-q4km"))
    }

    @MainActor
    func testDeviceProfileAndDefaults() throws {
        let c = ModelsController.shared
        XCTAssertGreaterThan(c.profile.totalRamBytes, 0)
        #if os(watchOS)
        XCTAssertEqual(c.profile.deviceClass, "watch")
        XCTAssertEqual(c.profile.os, "watchos")
        #else
        XCTAssertTrue(["phone", "tablet"].contains(c.profile.deviceClass))
        #endif
        XCTAssertFalse(ModelsController.allowCiOnly, "CI-only models are hidden unless -asomAllowCiOnly YES is passed")
        XCTAssertFalse(c.items.contains { $0.entry.ciOnly })
        XCTAssertTrue(c.wifiOnly, "Wi-Fi only is the default")
    }

    @MainActor
    func testEngineIsRealOrTheDocumentedStub() {
        let info = ModelsController.shared.engineInfo
        if info.present {
            XCTAssertEqual(info.name, "llama.cpp")
        } else {
            XCTAssertEqual(info.backend, "absent")
            XCTAssertFalse(ModelsController.shared.noEngineMessage.isEmpty)
        }
    }
}
