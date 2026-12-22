import XCTest
import UIKit
@testable import AsomMobile

/// The spec's check: UIFont(name:size:) is non-nil for each bundled weight, i.e. UIAppFonts worked.
final class UIFontTests: XCTestCase {
    func testUIFontResolvesEveryWeight() {
        for weight in HyleWeight.allCases {
            XCTAssertNotNil(UIFont(name: weight.postScriptName, size: 14), "UIFont missing: \(weight.postScriptName)")
        }
    }

    func testFamilyIsRegistered() {
        XCTAssertTrue(UIFont.familyNames.contains(HyleFonts.familyName), "family not registered: \(HyleFonts.familyName)")
    }
}
