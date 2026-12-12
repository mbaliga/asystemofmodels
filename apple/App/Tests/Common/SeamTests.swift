import XCTest
#if os(watchOS)
@testable import AsomWatch
#else
@testable import AsomMobile
#endif

/// Compiled into both unit-test bundles (AsomMobileTests on iOS, AsomWatchTests on watchOS).
final class SeamTests: XCTestCase {
    private let forbiddenNames = ["Danger", "Success", "ProvenanceNative", "Smog"]

    private var forbiddenValues: [(name: String, value: HyleRGBA)] {
        [
            ("colorPaletteSignalDanger", HyleTokens.Color.colorPaletteSignalDanger),
            ("colorPaletteSignalSuccess", HyleTokens.Color.colorPaletteSignalSuccess),
            ("colorPaletteProvenanceNative", HyleTokens.Color.colorPaletteProvenanceNative),
            ("colorPaletteMaterialSmog", HyleTokens.Color.colorPaletteMaterialSmog),
            ("colorFeedbackDanger", HyleTokens.Color.colorFeedbackDanger),
            ("colorFeedbackSuccess", HyleTokens.Color.colorFeedbackSuccess),
            ("colorProvenanceNative", HyleTokens.Color.colorProvenanceNative),
        ]
    }

    func testSeamNeverReturnsARedOrGreenToken() {
        XCTAssertFalse(HyleSeam.usedTokens.isEmpty)
        for used in HyleSeam.usedTokens {
            for name in forbiddenNames {
                XCTAssertFalse(used.name.contains(name), "seam token \(used.name) is a red/green token")
            }
            for forbidden in forbiddenValues {
                XCTAssertNotEqual(used.value, forbidden.value, "seam token \(used.name) equals \(forbidden.name)")
            }
        }
    }

    func testEveryBadgeKindHasALabelGlyphAndIdentifier() {
        XCTAssertEqual(ProvenanceKind.allCases.count, 3)
        for kind in ProvenanceKind.allCases {
            XCTAssertFalse(kind.label.isEmpty)
            XCTAssertFalse(kind.symbolName.isEmpty)
            XCTAssertFalse(kind.identifier.isEmpty)
        }
        XCTAssertEqual(ProvenanceKind.local.label, "this device")
        XCTAssertEqual(ProvenanceKind.peer.label, "peer")
        XCTAssertEqual(ProvenanceKind.cloud.label, "cloud")
    }

    func testBadgeShapesAreDistinct() {
        let symbols = Set(ProvenanceKind.allCases.map { $0.symbolName })
        XCTAssertEqual(symbols.count, ProvenanceKind.allCases.count)
    }

    func testBundledFontsResolveByCoreText() {
        HyleFonts.registerBundledFonts()
        for weight in HyleWeight.allCases {
            XCTAssertTrue(HyleFonts.isLoaded(weight), "font not loaded: \(weight.postScriptName)")
        }
    }

    func testLicenseNoteIsInTheBundle() {
        XCTAssertNotNil(Bundle.main.url(forResource: "LICENSE-NOTE", withExtension: "txt"))
    }
}
