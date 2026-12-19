import XCTest
import UIKit

/// S2 one-click end to end on an iPhone or iPad SIMULATOR (E3 SIMULATOR, never a device): real download of the CI-only
/// stories15m from Hugging Face through the foreground data task, per-hop ledger rows, sha verify, Load & verify,
/// Try "Once upon a time".
///
/// Skipped unless ASOM_E2E=1 (xcodebuild: TEST_RUNNER_ASOM_E2E=1), so the S1 workflow apple-app.yml, which has no engine
/// artifacts and must stay green, runs this bundle and reports these tests as skipped.
/// UNVERIFIED: written without Xcode; element lookups are best effort and may need adjusting after the first CI run.
@MainActor
final class OneClickE2EUITests: XCTestCase {
    private var app: XCUIApplication!
    private let model = "stories15m"

    override func setUpWithError() throws {
        continueAfterFailure = false
        try XCTSkipUnless(ProcessInfo.processInfo.environment["ASOM_E2E"] == "1", "set TEST_RUNNER_ASOM_E2E=1 to run the one-click E2E")
        // Portrait on iPad too (still the regular-width split view): in landscape the synthesized tap on a model row
        // never activated it (CI 2026-12-10, two runs, UI tree dumped), while the same flow passes on iPhone.
        XCUIDevice.shared.orientation = .portrait
        app = XCUIApplication()
        // Typing into the Try prompt can raise the system "Enable Dictation?" alert; the default handler picked the
        // wrong button and left the app covered (CI 2026-12-10). Decline system prompts explicitly.
        addUIInterruptionMonitor(withDescription: "system prompts") { alert in
            for label in ["Not Now", "Cancel", "Don\u{2019}t Allow", "Don't Allow", "OK"] {
                let b = alert.buttons[label]
                if b.exists { b.tap(); return true }
            }
            return false
        }
    }

    private func launch(extra: [String] = []) {
        app.launchArguments = ["-asomAllowCiOnly", "YES"] + extra
        app.launch()
    }

    /// Evaluates `condition` every `every` seconds until it holds or `timeout` passes. The sleep is what leaves the app's main thread free between snapshots.
    private func pollUntil(_ timeout: TimeInterval, every: TimeInterval, _ condition: () -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while true {
            if condition() { return true }
            if Date() >= end { return false }
            Thread.sleep(forTimeInterval: every)
        }
    }

    private func any(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func attach(_ name: String) {
        let a = XCTAttachment(screenshot: app.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    /// Opens a top-level screen by visible title (tab bar, sidebar row or the More list).
    private func open(_ title: String) {
        if UIDevice.current.userInterfaceIdiom == .pad {
            let cell = app.cells.containing(.staticText, identifier: title).firstMatch
            if !cell.waitForExistence(timeout: 3) {
                let toggle = app.navigationBars.buttons.matching(NSPredicate(format: "label CONTAINS[c] 'sidebar'")).firstMatch
                if toggle.exists { toggle.tap() }
            }
            if cell.waitForExistence(timeout: 5) {
                cell.tap()
                return
            }
        }
        let tab = app.tabBars.buttons[title].firstMatch
        if tab.exists && tab.isHittable {
            tab.tap()
            return
        }
        let more = app.tabBars.buttons["More"].firstMatch
        if more.waitForExistence(timeout: 5) {
            more.tap()
            // "More" is a NavigationStack: a screen opened from it earlier is still pushed, so pop back to the list first
            let back = app.navigationBars.buttons["More"].firstMatch
            if back.waitForExistence(timeout: 2) { back.tap() }
            let row = app.buttons[title].firstMatch
            if row.waitForExistence(timeout: 5) { row.tap() } else { app.staticTexts[title].firstMatch.tap() }
        }
    }

    private func openModelDetail() {
        open("Models")
        let row = any("model.\(model)")
        XCTAssertTrue(row.waitForExistence(timeout: 20), "the CI-only model is listed with -asomAllowCiOnly YES")
        row.tap()
        if !any("download.\(model)").waitForExistence(timeout: 10) {
            // Diagnostics for the iPad split view: print the tree, then retry once with a centre tap.
            print("ASOM-UI-TREE after model tap:\n\(app.debugDescription)")
            row.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        }
    }

    func testOneClickDownloadVerifyLoadTry() throws {
        launch()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30))
        openModelDetail()
        // Consent: the Wi-Fi-only default and the hosts are on screen before anything is downloaded.
        XCTAssertTrue(app.staticTexts["Before you download"].waitForExistence(timeout: 10))
        XCTAssertTrue(any("consent.wifi").waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS 'huggingface.co'")).firstMatch.exists)
        attach("consent-" + model)

        let download = any("download.\(model)")
        XCTAssertTrue(download.waitForExistence(timeout: 10))
        download.tap()

        let status = any("status.\(model)")
        let verified = NSPredicate(format: "label == 'VERIFIED'")
        expectation(for: verified, evaluatedWith: status)
        waitForExpectations(timeout: 600)
        attach("verified-" + model)

        let load = any("load.\(model)")
        XCTAssertTrue(load.waitForExistence(timeout: 10), "Load & verify needs a real engine (artifacts built by build_xcframework.sh)")
        load.tap()
        let result = any("conformance.result")
        // The engine decodes on the CPU for the whole conformance run (hosted runner, simulator). waitForExistence and expectation(for:) re-snapshot the whole
        // accessibility tree back to back, and on the iPad split view that starved the app's main thread until the query itself timed out (CI job 154498910737:
        // "Failed to get matching snapshots: Timed out while evaluating UI query" at the former line 115, after 50 s of retries). Poll slowly instead.
        XCTAssertTrue(pollUntil(300, every: 4) { result.exists }, "conformance.result did not appear; tree:\n\(app.debugDescription)")
        XCTAssertTrue(pollUntil(300, every: 4) { result.label.contains("conformance PASS") }, "no 'conformance PASS' in: \(result.label)")
        attach("load-verify-" + model)

        app.navigationBars.buttons.firstMatch.tap()
        open("Try")
        let prompt = any("try.prompt")
        XCTAssertTrue(prompt.waitForExistence(timeout: 10))
        prompt.tap()
        prompt.typeText("Once upon a time")
        any("try.run").tap()
        let output = any("try.output")
        XCTAssertTrue(output.waitForExistence(timeout: 300), "tokens streamed")
        let nonEmpty = NSPredicate(format: "label.length > 0")
        expectation(for: nonEmpty, evaluatedWith: output)
        waitForExpectations(timeout: 120)
        attach("try-" + model)
        // put the keyboard away (it covers the tab bar) before leaving Try
        if app.keyboards.firstMatch.exists { any("try.output").tap() }

        // The ledger has the real hops, written before any body byte: huggingface.co 302, then a *.hf.co 200.
        open("Ledger")
        let count = any("ledger.count")
        XCTAssertTrue(count.waitForExistence(timeout: 10))
        let rows = app.staticTexts.matching(NSPredicate(format: "identifier BEGINSWITH 'ledger.row.'"))
        XCTAssertGreaterThanOrEqual(rows.count, 2, "at least two download rows")
        let labels = (0..<rows.count).map { rows.element(boundBy: $0).label }
        XCTAssertTrue(labels.contains { $0.hasPrefix("302 huggingface.co") }, "302 from huggingface.co in \(labels)")
        XCTAssertTrue(labels.contains { $0.hasPrefix("200 ") && $0.contains("hf.co") && $0.contains(" download ") }, "200 from the hf.co CDN in \(labels)")
        attach("ledger-" + model)
    }

    func testTamperedCatalogueChecksumIsRefused() throws {
        launch(extra: ["-asomTamperModel", model])
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30))
        openModelDetail()
        let download = any("download.\(model)")
        XCTAssertTrue(download.waitForExistence(timeout: 10))
        download.tap()
        let status = any("status.\(model)")
        let refused = NSPredicate(format: "label BEGINSWITH 'REFUSED: checksum mismatch'")
        expectation(for: refused, evaluatedWith: status)
        waitForExpectations(timeout: 600)
        // Nothing is installed: no VERIFIED state, no Load & verify.
        XCTAssertFalse(any("load.\(model)").exists)
        attach("tamper-refused-" + model)
    }
}
