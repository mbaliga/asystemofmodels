import XCTest
import UIKit

/// Launches the app, visits every screen by its title, asserts one line of real content per
/// screen and the three badge labels, and attaches one screenshot per screen (kept always).
@MainActor
final class ScreenTourUITests: XCTestCase {
    private let screens: [(title: String, marker: String)] = [
        ("Status", "Local engine"),
        ("Models", "One-click models"),
        ("Try", "Try a local model"),
        ("Devices", "Use my devices lets this device borrow your other devices"),
        ("Bench", "The benchmark arrives in step 4"),
        ("Ledger", "Ledger of network events"),
        ("About", "Hyle commit f2d9d47"),
    ]

    private var app: XCUIApplication!

    override func setUpWithError() throws {
        continueAfterFailure = false
        #if os(iOS)
        if UIDevice.current.userInterfaceIdiom == .pad {
            XCUIDevice.shared.orientation = .landscapeLeft
        }
        #endif
        app = XCUIApplication()
        app.launch()
    }

    private func firstExisting(_ queries: [XCUIElementQuery], _ title: String) -> XCUIElement? {
        for query in queries {
            let element = query[title].firstMatch
            if element.exists && element.isHittable { return element }
        }
        return nil
    }

    /// Navigates by visible title: tab bar button, sidebar row, or the More list.
    private func open(_ title: String) {
        // iPad: the sidebar may be collapsed; wait for a row, else reveal it via the toggle button.
        if UIDevice.current.userInterfaceIdiom == .pad {
            let row = app.cells.staticTexts[title].firstMatch
            if !row.waitForExistence(timeout: 3) || !row.isHittable {
                let toggle = app.navigationBars.buttons.matching(
                    NSPredicate(format: "label CONTAINS[c] 'sidebar'")).firstMatch
                if toggle.exists { toggle.tap() }
            }
            let cell = app.cells.containing(.staticText, identifier: title).firstMatch
            if cell.waitForExistence(timeout: 5) {
                cell.tap()
                return
            }
        }
        let direct = [app.tabBars.buttons, app.buttons, app.cells.staticTexts, app.staticTexts]
        if let element = firstExisting(direct, title) {
            element.tap()
            return
        }
        let more = app.tabBars.buttons["More"].firstMatch
        if more.waitForExistence(timeout: 5) {
            more.tap()
            // "More" is a NavigationStack: a screen opened from it earlier is still pushed, so pop back to the list first
            let back = app.navigationBars.buttons["More"].firstMatch
            if back.waitForExistence(timeout: 2) { back.tap() }
            let row = app.buttons[title].firstMatch
            let text = app.staticTexts[title].firstMatch
            if row.waitForExistence(timeout: 5) {
                row.tap()
            } else if text.waitForExistence(timeout: 5) {
                text.tap()
            }
        }
    }

    private func staticText(_ text: String) -> XCUIElement {
        app.staticTexts[text].firstMatch
    }

    private func badge(_ label: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label == %@", label)).firstMatch
    }

    private func attachScreenshot(_ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    func testVisitEveryScreen() throws {
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 15))
        for screen in screens {
            open(screen.title)
            XCTAssertTrue(
                staticText(screen.marker).waitForExistence(timeout: 10),
                "screen \(screen.title): expected text not found: \(screen.marker)"
            )
            if screen.title == "Devices" {
                for label in ["this device", "peer", "cloud"] {
                    XCTAssertTrue(badge(label).waitForExistence(timeout: 5), "badge label missing: \(label)")
                }
            }
            if screen.title == "Status" {
                XCTAssertTrue(badge("this device").waitForExistence(timeout: 5), "badge label missing on Status")
            }
            attachScreenshot("screen-" + screen.title.lowercased())
        }
    }
}
