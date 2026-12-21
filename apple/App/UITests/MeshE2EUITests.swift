import XCTest
import UIKit

/// S3 requester end to end on an iPhone or iPad SIMULATOR (E3 SIMULATOR, never a device), against two REAL asom desktop nodes that listen on the runner's own private LAN
/// address (apple/App/ci/mesh_bridge.py starts them; this test and the bridge talk through small files in $ASOM_MESH_BRIDGE). The app is a separate process and runs the
/// production address policy: no loopback path exists. Camera, Secure Enclave, the Local Network prompt and real Wi-Fi are NOT exercised (NEEDS-DEVICE-VALIDATION).
///
/// Skipped unless ASOM_MESH_BRIDGE is set (xcodebuild: TEST_RUNNER_ASOM_MESH_BRIDGE=<dir>), so the unedited apple-app.yml, which has no lenders, reports it as skipped.
/// What it proves, in order: the switch is off with the Amendment 3 copy and nothing else; a pasted link previews "Connect to <name>?" before any dial; a WRONG code typed on
/// the lender is refused and nothing is paired; the right code pairs; a second lender pairs; two borrows (streamed and not) are served by the first lender and say so; the
/// first lender is killed and the next borrow fails over to the second with a stated reason; the second is revoked and the next borrow is refused; every served attempt id
/// on this app's ledger is an infer-served row on a lender's own ledger (the bridge does that join and answers in join.json).
/// UNVERIFIED: written without Xcode; element lookups are best effort and may need adjusting after the first CI run.
@MainActor
final class MeshE2EUITests: XCTestCase {
    private var app: XCUIApplication!
    private var bridge = ""

    override func setUpWithError() throws {
        continueAfterFailure = false
        let dir = ProcessInfo.processInfo.environment["ASOM_MESH_BRIDGE"] ?? ""
        try XCTSkipUnless(!dir.isEmpty, "set TEST_RUNNER_ASOM_MESH_BRIDGE to the bridge directory to run the mesh E2E")
        bridge = dir
        XCUIDevice.shared.orientation = .portrait
        app = XCUIApplication()
        // The Local Network question may appear on a first connection: allow it (the app asked for exactly this). Never "Don't Allow" here.
        addUIInterruptionMonitor(withDescription: "system prompts") { alert in
            for label in ["Allow", "OK", "Allow Paste"] {
                let b = alert.buttons[label]
                if b.exists { b.tap(); return true }
            }
            return false
        }
    }

    // MARK: the bridge

    private func read(_ name: String) -> String? {
        guard let d = FileManager.default.contents(atPath: bridge + "/" + name) else { return nil }
        return String(decoding: d, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func put(_ name: String, _ text: String = "x") {
        let tmp = bridge + "/" + name + ".tmp"
        XCTAssertTrue(FileManager.default.createFile(atPath: tmp, contents: Data(text.utf8)), "cannot write \(tmp)")
        try? FileManager.default.removeItem(atPath: bridge + "/" + name)
        try? FileManager.default.moveItem(atPath: tmp, toPath: bridge + "/" + name)
    }

    private func waitForFile(_ name: String, timeout: TimeInterval = 120) -> String {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if let t = read(name) { return t }
            if let failed = read("bridge.failed") { XCTFail("the bridge failed: \(failed)"); return "" }
            Thread.sleep(forTimeInterval: 0.25)
        }
        let found = ((try? FileManager.default.contentsOfDirectory(atPath: bridge)) ?? ["<directory unreadable or missing>"]).sorted()
        XCTFail("timeout waiting for the bridge file \(name) after \(Int(timeout))s; looked in \(bridge) (exists: \(FileManager.default.fileExists(atPath: bridge))), found: \(found). Empty means the host bridge (apple/App/ci/mesh_bridge.py) never started or died: read out/bridge-<kind>.log")
        return ""
    }

    // MARK: the app

    private func any(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func attach(_ name: String) {
        let a = XCTAttachment(screenshot: app.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    private func label(_ identifier: String) -> String { any(identifier).label }

    /// What the pairing section shows right now, for a failure message: which of the stage elements exist, and the accessibility tree and a screenshot as attachments.
    /// (Hosted run 156745305619 timed out here with nothing to say what the app showed.)
    private func pairingState(_ name: String) -> String {
        let ids = ["mesh.link.field", "mesh.connect.title", "mesh.pair.dialing", "mesh.sas", "mesh.sas.approve", "mesh.pair.waiting", "mesh.pair.failed", "mesh.pair.done", "mesh.message"]
        let present = ids.filter { any($0).exists }
        let d = XCTAttachment(string: app.debugDescription)
        d.name = name + "-tree"
        d.lifetime = .keepAlways
        add(d)
        attach(name)
        return "elements present: \(present); bridge files: \(((try? FileManager.default.contentsOfDirectory(atPath: bridge)) ?? []).sorted()); bridge.failed: \(read("bridge.failed") ?? "none")"
    }

    /// A SwiftUI Toggle is one element for the whole row; its switch is at the trailing edge.
    private func flip(_ identifier: String) {
        let el = any(identifier)
        XCTAssertTrue(el.waitForExistence(timeout: 10), "\(identifier) not found")
        el.coordinate(withNormalizedOffset: CGVector(dx: 0.93, dy: 0.5)).tap()
    }

    private func tap(_ identifier: String, timeout: TimeInterval = 15) {
        let el = any(identifier)
        XCTAssertTrue(el.waitForExistence(timeout: timeout), "\(identifier) not found")
        el.tap()
    }

    private func type(_ identifier: String, _ text: String) {
        let el = any(identifier)
        XCTAssertTrue(el.waitForExistence(timeout: 15), "\(identifier) not found")
        el.tap()
        el.typeText(text)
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
            let back = app.navigationBars.buttons["More"].firstMatch
            if back.waitForExistence(timeout: 2) { back.tap() }
            let row = app.buttons[title].firstMatch
            if row.waitForExistence(timeout: 5) { row.tap() } else { app.staticTexts[title].firstMatch.tap() }
        }
    }

    private func digits(_ s: String) -> String { s.filter { $0.isNumber } }

    /// Pairs lender `x` (the `n`th time it is asked): link in, name previewed, connect, the six digits out to the lender, approve here.
    /// `wrong`: the lender types a different code (three times) and the ceremony must end with nothing paired.
    private func pair(_ x: String, n: Int, wrong: Bool, ip: String, expectName: String) {
        put("\(x).want-uri.\(n)")
        let uri = waitForFile("\(x).uri.\(n)", timeout: 60)
        XCTAssertTrue(uri.hasPrefix("asom-pair:"), "the bridge gave no pairing link: \(uri.prefix(40))")
        type("mesh.link.field", uri + "\n")
        // "Connect to <name>?" is shown, with where it will connect, before anything is dialled
        XCTAssertTrue(any("mesh.connect.title").waitForExistence(timeout: 20), "no Connect to <name>? step")
        XCTAssertTrue(label("mesh.connect.title").contains("Connect to \(expectName)"), "the name is not shown as the other device's own word: \(label("mesh.connect.title"))")
        XCTAssertTrue(label("mesh.connect.title").contains("(self-reported)"))
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "\(ip):")).firstMatch.exists, "the address \(ip) is not shown before connecting")
        attach("pair-\(x)-\(n)-preview")
        tap("mesh.connect.yes")
        XCTAssertTrue(any("mesh.sas").waitForExistence(timeout: 60), "no six digit code was shown")
        let code = digits(label("mesh.sas"))
        XCTAssertEqual(code.count, 6, "the code is six digits")
        attach("pair-\(x)-\(n)-sas")
        put("\(x).sas.\(n)", (wrong ? "WRONG:" : "") + code)
        tap("mesh.sas.approve")
        if wrong {
            let ended = any("mesh.pair.failed").waitForExistence(timeout: 90)
            XCTAssertTrue(ended, "a wrong code must end the pairing; " + (ended ? "" : pairingState("pair-\(x)-\(n)-not-ended")))
            XCTAssertTrue(label("mesh.pair.failed").contains("Nothing was paired"), label("mesh.pair.failed"))
            _ = waitForFile("\(x).refused.\(n)", timeout: 60)
            XCTAssertFalse(any("mesh.p0.name").exists, "nothing is paired after a wrong code")
            attach("pair-\(x)-\(n)-refused")
        } else {
            XCTAssertTrue(any("mesh.pair.done").waitForExistence(timeout: 90), "the right code must pair")
            _ = waitForFile("\(x).paired.\(n)", timeout: 90)
            attach("pair-\(x)-\(n)-paired")
            tap("mesh.pair.ok")
        }
    }

    private func runTry(expectRuns: Int) {
        tap("mesh.try.run")
        let runs = any("mesh.try.runs")
        let done = NSPredicate(format: "label == %@", "Runs finished: \(expectRuns)")
        expectation(for: done, evaluatedWith: runs)
        waitForExpectations(timeout: 240)
    }

    func testPairBorrowFailoverRevokeAndJoin() throws {
        let ready = waitForFile("ready.json", timeout: 600)
        let ip = (try? JSONSerialization.jsonObject(with: Data(ready.utf8)) as? [String: Any])?["ip"] as? String ?? ""
        XCTAssertFalse(ip.isEmpty, "the bridge named no LAN address")
        app.launch()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 30))

        // 1. off by default: the switch, the Amendment 3 copy and the provenance legend, and nothing else
        open("Devices")
        XCTAssertTrue(any("mesh.amendment3").waitForExistence(timeout: 15))
        XCTAssertTrue(label("mesh.amendment3").contains("requester only"))
        XCTAssertTrue(any("mesh.off.note").exists)
        XCTAssertFalse(any("mesh.link.field").exists, "pairing is not offered while the switch is off")
        attach("devices-off")

        // 2. turning it on shows the consent step first
        flip("mesh.switch")
        tap("mesh.consent.yes")
        XCTAssertTrue(any("mesh.link.field").waitForExistence(timeout: 20), "turning on must show the pairing section")
        XCTAssertFalse(any("mesh.message").exists, "the identity key and the ledger opened without an error; the app said: \(label("mesh.message"))")
        attach("devices-on")

        // 3. a wrong code on the lender: refused, nothing paired; then the right code pairs; then a second lender
        pair("A", n: 1, wrong: true, ip: ip, expectName: "asom-lender-a")
        pair("A", n: 2, wrong: false, ip: ip, expectName: "asom-lender-a")
        XCTAssertTrue(any("mesh.p0.name").waitForExistence(timeout: 15))
        XCTAssertTrue(label("mesh.p0.name").contains("asom-lender-a"))
        XCTAssertTrue(label("mesh.p0.name").contains("(self-reported)"), "a peer's own name is always labelled")
        XCTAssertEqual(label("mesh.p0.state"), "ready")
        pair("B", n: 1, wrong: false, ip: ip, expectName: "asom-lender-b")
        XCTAssertTrue(label("mesh.p1.name").contains("asom-lender-b"))
        let aliasA = label("mesh.p0.alias").replacingOccurrences(of: "alias ", with: "")
        let aliasB = label("mesh.p1.alias").replacingOccurrences(of: "alias ", with: "")
        XCTAssertNotEqual(aliasA, aliasB)
        attach("devices-two-paired")

        // 4. borrow: streamed, then not streamed. Served by the first device of the list, and the screen says so.
        open("Try")
        type("mesh.try.prompt", "Once upon a time\n")
        runTry(expectRuns: 1)
        XCTAssertTrue(any("mesh.try.servedby").waitForExistence(timeout: 10), "no served-by line")
        XCTAssertTrue(label("mesh.try.servedby").contains("peer:\(aliasA)/stories15m"), label("mesh.try.servedby"))
        XCTAssertFalse(label("mesh.try.output").isEmpty, "no tokens streamed")
        XCTAssertFalse(any("mesh.try.failover").exists, "the first device answered: no failover")
        attach("try-streamed")
        flip("mesh.try.stream")
        runTry(expectRuns: 2)
        XCTAssertTrue(label("mesh.try.servedby").contains("peer:\(aliasA)/stories15m"), label("mesh.try.servedby"))
        XCTAssertFalse(label("mesh.try.output").isEmpty, "no answer for the non-streamed request")
        attach("try-not-streamed")
        flip("mesh.try.stream")

        // 5. the first lender is lost: the next request fails over to the second and says why
        put("A.kill.1")
        _ = waitForFile("A.killed.1", timeout: 60)
        runTry(expectRuns: 3)
        XCTAssertTrue(any("mesh.try.servedby").waitForExistence(timeout: 10), "the second device did not answer: \(any("mesh.try.error").exists ? label("mesh.try.error") : "no error shown")")
        XCTAssertTrue(label("mesh.try.servedby").contains("peer:\(aliasB)/stories15m"), label("mesh.try.servedby"))
        XCTAssertTrue(any("mesh.try.failover").exists, "a failover must be shown with its reason")
        XCTAssertTrue(label("mesh.try.failover").contains("Failover"), label("mesh.try.failover"))
        attach("try-failover")

        // 6. revoke the second device: it is refused afterwards, the dead first device cannot answer, so the request fails and is never sent to the revoked one
        open("Devices")
        tap("mesh.p1.revoke")
        let confirm = app.alerts.buttons["Revoke"].firstMatch
        XCTAssertTrue(confirm.waitForExistence(timeout: 10))
        confirm.tap()
        let revoked = NSPredicate(format: "label == %@", "revoked")
        expectation(for: revoked, evaluatedWith: any("mesh.p1.state"))
        waitForExpectations(timeout: 30)
        attach("devices-revoked")
        open("Try")
        runTry(expectRuns: 4)
        XCTAssertTrue(any("mesh.try.error").waitForExistence(timeout: 10), "a request with only a dead and a revoked device must fail")
        XCTAssertFalse(any("mesh.try.servedby").exists, "nothing answered")
        attach("try-revoked")

        // 7. the app's ledger: every served attempt, with the dial rows; the attempt ids go to the bridge for the join
        open("Ledger")
        XCTAssertTrue(any("mesh.ledger.count").waitForExistence(timeout: 15))
        var rows: [String] = []
        var i = 0
        while any("mesh.ledger.row.\(i)").exists && i < 400 {
            rows.append(label("mesh.ledger.row.\(i)"))
            i += 1
        }
        XCTAssertGreaterThan(rows.count, 0, "the mesh ledger is empty")
        XCTAssertTrue(rows.contains { $0.hasPrefix("dial") && $0.contains("via qr") && $0.contains(ip) }, "the pairing dial is not in the ledger with its address and source")
        var attempts: [String] = []
        for r in rows where r.hasPrefix("infer-sent") && r.contains("outcome") && r.contains("status 200") {
            if let range = r.range(of: "attempt ") {
                let id = String(r[range.upperBound...]).split(separator: ",").first.map(String.init) ?? ""
                if !id.isEmpty && !attempts.contains(id) { attempts.append(id) }
            }
        }
        XCTAssertGreaterThanOrEqual(attempts.count, 3, "three served attempts expected (streamed, not streamed, after failover); rows: \(rows.prefix(12))")
        attach("ledger")
        put("attempts.txt", attempts.joined(separator: "\n") + "\n")
        put("finish")
        let join = waitForFile("join.json", timeout: 180)
        let obj = (try? JSONSerialization.jsonObject(with: Data(join.utf8)) as? [String: Any]) ?? [:]
        XCTAssertEqual(obj["attempts"] as? Int, attempts.count, join)
        XCTAssertEqual(obj["joined"] as? Int, attempts.count, "every served attempt id on this ledger must be an infer-served row on a lender's ledger: \(join)")
    }
}
