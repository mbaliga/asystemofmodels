import QtQuick 2.12
import QtTest 1.2
import Asom.Bridge 1.0
import "../../qml"

// S2: ModelsPage, ConsentDialog and TryPage against the scripted fake node (tests/fake_node.py, held to the JVM `--fake-ui` by
// tools/check_fake_nodes.py), through the REAL Asom.Bridge plugin. Each page is grabbed to ut-page-S2-<Name>.png in the working
// directory (E2 evidence; the ubuntu-touch-engine workflow uploads them). Nothing here proves anything about the real node,
// the engine or a phone: the UTC06 vectors pin the node's frames, and the arm64 runner job drives the real engine.
TestCase {
    name: "Models"
    id: tc
    width: 400
    height: 700
    visible: true
    when: windowShown

    Component { id: modelComponent; NodeModel {} }
    property var m: null

    function fakeNode() {
        return String(Qt.resolvedUrl("../fake_node.py")).replace(/^file:\/\//, "")
    }

    function init() {
        m = modelComponent.createObject(tc)
        m.display.service = "org.invalid.NoSuchScreenService"
        m.lifecycle.simulate("active")
        m.testCommand = ["python3", fakeNode()]
        verify(m.begin(), "the fake node did not start")
        tryVerify(function () { return m.ready }, 5000)
        tryVerify(function () { return m.catalogue.length === 2 && m.engine.present }, 5000)
        wait(50)
    }

    function cleanup() {
        m.end()
        wait(50)
        m.destroy()
        m = null
    }

    function child(item, name) {
        if (item.objectName === name)
            return item
        var kids = item.children
        for (var i = 0; i < kids.length; i++) {
            var f = child(kids[i], name)
            if (f)
                return f
        }
        return null
    }

    function page(file) {
        var p = Qt.createComponent("../../qml/" + file).createObject(tc, { model: m, width: 400, height: 640 })
        verify(p, file + " did not load")
        return p
    }

    function shot(p, name) {
        wait(50)
        var img = grabImage(p)
        verify(img, name + ": no image grabbed")
        console.log("ut-page-S2-" + name + ".png saved: " + img.save("ut-page-S2-" + name + ".png"))
    }

    function install(p) {
        m.lifecycle.simulate("active")
        p.consentEntry = p.entryFor("fake-small")
        child(p, "consentAccept").clicked()
        tryVerify(function () { return m.downloads["fake-small"] !== undefined && m.downloads["fake-small"].result === "ok" }, 5000)
        tryVerify(function () { return m.engine.installed.indexOf("fake-small") >= 0 }, 5000)
    }

    function test_theListShowsWhatFitsAndMarksTheStarterInWords() {
        var p = page("ModelsPage.qml")
        var small = child(p, "modelRow-fake-small")
        var big = child(p, "modelRow-fake-big")
        verify(small && big, "both rows")
        compare(child(small, "modelName").text, "fake-small")
        verify(child(small, "starterBadge").visible, "the starter is marked")
        compare(child(small, "starterText").text, "starter for this phone")
        verify(!child(big, "starterBadge").visible)
        compare(child(small, "modelMeta").text, "1.0 kB · Apache-2.0 · fake-publisher")
        verify(child(small, "modelFit").text.indexOf("fits this phone") === 0, child(small, "modelFit").text)
        verify(child(big, "modelFit").text.indexOf("does not fit this phone: needs 9400000000 bytes of RAM") === 0, child(big, "modelFit").text)
        compare(child(small, "modelState").text, "not downloaded")
        verify(child(small, "downloadButton").enabled)
        verify(!child(big, "downloadButton").enabled, "a model that does not fit cannot be downloaded")
        verify(child(p, "engineLine").text.indexOf("engine: llama.cpp") === 0, child(p, "engineLine").text)
        shot(p, "Models")
        p.destroy()
    }

    function test_theConsentScreenShowsEverythingBeforeAnythingIsSent() {
        var p = page("ModelsPage.qml")
        var dialog = child(p, "consentDialog")
        verify(!dialog.visible, "no consent screen until a download is asked for")
        child(child(p, "modelRow-fake-small"), "downloadButton").clicked()
        verify(dialog.visible)
        compare(child(dialog, "consentTitle").text, "Download fake-small?")
        compare(child(dialog, "consentBytes").text, "Size: 1.0 kB (1000 bytes)")
        compare(child(dialog, "consentLicence").text, "Licence: Apache-2.0. Publisher: fake-publisher.")
        var hosts = child(dialog, "consentHosts").text
        verify(hosts.indexOf("huggingface.co (the source of the file)") >= 0, hosts)
        verify(hosts.indexOf("*.hf.co (the content network the source redirects to)") >= 0, hosts)
        verify(hosts.indexOf("written to your ledger before its answer is read") >= 0, hosts)
        verify(child(dialog, "consentChecksum").text.indexOf("(hashed: asom computed it from the file)") >= 0, child(dialog, "consentChecksum").text)
        verify(child(dialog, "consentStorage").text.indexOf("Free storage: 20.00 GB") === 0, child(dialog, "consentStorage").text)
        verify(child(dialog, "consentWifi").text.indexOf("Wi-Fi") >= 0)
        for (var n in ["consentTitle", "consentBytes", "consentLicence", "consentHosts", "consentChecksum", "consentStorage", "consentWifi"])
            compare(child(dialog, ["consentTitle", "consentBytes", "consentLicence", "consentHosts", "consentChecksum", "consentStorage", "consentWifi"][n]).textFormat, Text.PlainText)
        compare(m.downloads["fake-small"], undefined, "nothing was sent to the node by opening the screen")
        shot(p, "Consent")
        child(dialog, "consentDecline").clicked()
        verify(!dialog.visible)
        compare(p.consentEntry, null)
        wait(100)
        compare(m.downloads["fake-small"], undefined, "declining sends nothing")
        compare(child(child(p, "modelRow-fake-small"), "modelState").text, "not downloaded")
        p.destroy()
    }

    function test_acceptingDownloadsChecksAndInstalls() {
        var p = page("ModelsPage.qml")
        install(p)
        var small = child(p, "modelRow-fake-small")
        tryVerify(function () { return child(small, "modelState").text === "installed on this phone" }, 5000)
        compare(child(small, "downloadText").text, "downloaded and checked: the file matches its checksum")
        verify(!child(small, "downloadButton").visible, "an installed model has no Download button")
        verify(child(small, "verifyButton").visible)
        child(small, "verifyButton").clicked()
        tryVerify(function () { return child(small, "verifyText").text === "checked on this phone: 12.3 tok/s" }, 5000)
        shot(p, "Installed")
        p.destroy()
    }

    function test_theNodeRefusesWhatWasNotShown() {
        // The consent the node checks is the bytes and checksum the dialog showed; a different pair is refused and nothing is installed.
        verify(m.startDownload("fake-small", 999, "a".repeat(64)))
        tryVerify(function () { return m.downloads["fake-small"].result === "consent_mismatch" }, 5000)
        verify(!m.downloads["fake-small"].running)
        compare(m.engine.installed.length, 0)
    }

    function test_tryStreamsAnAnswerFromThisDevice() {
        var models = page("ModelsPage.qml")
        install(models)
        models.destroy()
        var p = page("TryPage.qml")
        compare(child(p, "tryHelp").text, "The answer is made on this phone. Nothing leaves it.")
        verify(!child(p, "trySend").enabled, "no prompt yet")
        child(p, "tryPrompt").text = "hello"
        verify(child(p, "trySend").enabled)
        child(p, "trySend").clicked()
        tryVerify(function () { return m.tryAnswer.done }, 5000)
        compare(child(p, "tryAnswerText").text, "Hello from the local engine.")
        compare(child(p, "localLabel").text, "LOCAL · this device")
        verify(child(p, "localShape").visible, "the shape is the second signal")
        compare(child(p, "tryProvenance").text, "served by this device/fake-small")
        compare(child(p, "tryRate").text, "5 tokens, 45.6 tok/s, on this device")
        compare(child(p, "tryAnswerText").textFormat, Text.PlainText)
        shot(p, "Try")
        p.destroy()
    }

    function test_theAnswerIsShownAsCharactersNotMarkup() {
        var evil = "<img src=\"http://example.invalid/x.png\"><b>bold</b>"
        m.tryAnswer = { rid: "g9", modelId: "fake-small", text: evil, record: null, error: "", done: true, tokPerSecX10: 0, completionTokens: 0 }
        var p = page("TryPage.qml")
        var label = child(p, "tryAnswerText")
        compare(label.textFormat, Text.PlainText)
        compare(label.text, evil)
        p.destroy()
    }

    function test_theLedgerPageNamesDownloadAndLocalRows() {
        m.rows = [
            { egress: "download", servedProvider: "huggingface.co", servedModel: "w.gguf", status: 302, latencyMs: 40, requestedModel: "m" },
            { egress: "local", servedProvider: "local", servedModel: "fake-small", status: 200, latencyMs: 12, requestedModel: "fake-small" },
            { egress: "peer", ts: 1 }
        ]
        var p = page("LedgerPage.qml")
        var found = []
        function walk(item) {
            if (item.objectName === "ledgerSummary" && item.visible)
                found.push(item.text)
            for (var i = 0; i < item.children.length; i++)
                walk(item.children[i])
        }
        walk(p)
        compare(found.length, 2)
        compare(found[0], "download: huggingface.co w.gguf (HTTP 302, 40 ms)")
        compare(found[1], "local answer: fake-small (status 200, this device, nothing left the phone)")
        shot(p, "Ledger")
        p.destroy()
    }

    function test_theStatusPageSaysWhatTheEngineIs() {
        var p = page("StatusPage.qml")
        var text = child(p, "engineText").text
        verify(text.indexOf("engine: llama.cpp fake") === 0, text)
        verify(text.indexOf("context 2048 tokens") > 0, text)
        compare(child(p, "engineText").textFormat, Text.PlainText)
        shot(p, "Status")
        p.destroy()
    }
}
