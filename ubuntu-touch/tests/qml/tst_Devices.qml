import QtQuick 2.12
import QtTest 1.2
import Asom.Bridge 1.0
import "../../qml"
import "../../qml/js/Models.js" as Models

// S3: the Devices page, the Try page's "Use my devices" and the ledger's peer words, against the scripted node (tests/fake_node.py).
// The fake node pairs nobody: it checks that the UI sends the right frames and shows the right words, and it writes screenshots
// (ut-page-Devices-<step>.png in the working directory, E2). Locally the toolkit is a stand-in; CI runs the real Lomiri.Components.
TestCase {
    name: "Devices"
    id: tc
    width: 400
    height: 900
    visible: true
    when: windowShown

    Component { id: modelComponent; NodeModel {} }
    property var m: null

    function fakeNode() {
        return String(Qt.resolvedUrl("../fake_node.py")).replace(/^file:\/\//, "")
    }

    function initTestCase() {
        m = modelComponent.createObject(tc)
        m.lifecycle.simulate("active")
        m.testCommand = ["python3", fakeNode()]
        verify(m.begin())
        tryVerify(function () { return m.ready }, 5000)
        wait(50)
    }

    function cleanupTestCase() {
        m.end()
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
        // Flickable keeps its content in contentItem
        if (item.contentItem) {
            var g = child(item.contentItem, name)
            if (g)
                return g
        }
        return null
    }

    // The page is longer than the window, so a button can sit below the visible area where a mouse click would miss it: the click signal
    // is what the button emits for a tap, and it is what the page handlers listen to.
    function tap(button) {
        verify(button !== null, "no such button")
        verify(button.enabled, button.objectName + " is disabled")
        button.clicked()
    }

    function shot(p, name) {
        wait(80)
        var img = grabImage(p)
        verify(img, name + ": no image grabbed")
        img.save("ut-page-Devices-" + name + ".png")
        console.log("ut-page-Devices-" + name + ".png written")
    }

    property var page: null

    function test_1_networksAndTheCellularRefusal() {
        page = Qt.createComponent("../../qml/DevicesPage.qml").createObject(tc, { model: m, width: 400, height: 880 })
        verify(page, "DevicesPage did not load")
        tryVerify(function () { return child(page, "netLabel-wlan0") !== null }, 5000)
        verify(child(page, "amendmentText").text.indexOf("Only your own devices") === 0)
        verify(child(page, "keyNotice").text.indexOf("fscrypt") > 0, "the key notice says what protects the key at rest")
        verify(!child(page, "showCode").enabled, "no code before a network is trusted")
        verify(!child(page, "netConfirm-rmnet0").enabled, "a cellular network cannot be trusted")
        verify(child(page, "netLabel-rmnet0").text.indexOf("cellular") > 0)
        shot(page, "1-networks")
        tap(child(page, "netConfirm-wlan0"))
        tryVerify(function () { return child(page, "netLabel-wlan0").text.indexOf("· trusted") > 0 }, 5000)
        verify(m.hasConfirmedNetwork)
        tryVerify(function () { return child(page, "showCode").enabled }, 2000)
    }

    function test_2_windowShowsQrAndCountdown() {
        tap(child(page, "showCode"))
        tryVerify(function () { return m.windowOpen }, 5000)
        tryVerify(function () { return child(page, "windowBox").visible }, 2000)
        var qr = child(page, "qrCode")
        verify(qr.png.length > 100, "the PNG from the node reached the QR item")
        tryCompare(qr, "loaded", true, 5000)
        verify(child(page, "windowCountdown").text.indexOf("LISTENING") === 0)
        verify(child(page, "windowCountdown").text.indexOf("closes in 120 s") > 0 || child(page, "windowCountdown").text.indexOf("closes in 119 s") > 0)
        verify(child(page, "pairStateText").text.indexOf("type the code shown on the OTHER device") === 0, "the code is typed here, never shown here")
        verify(child(page, "sasField") !== null)
        shot(page, "2-window")
    }

    function test_3_threeWrongCodesEndTheCeremony() {
        var field = child(page, "sasField")
        for (var i = 0; i < 3; i++) {
            field.text = "000000"
            tap(child(page, "sasSubmit"))
            wait(100)
        }
        tryVerify(function () { return m.pairState.state === "CLOSED" || m.pairState.state === "ABORTED" }, 5000)
        verify(!m.windowOpen)
        compare(m.peers.length, 0, "a wrong code pairs nobody")
        verify(child(page, "pairClosedText").text.indexOf("stopped: nothing was paired") === 0 || child(page, "pairClosedText").text.indexOf("closed") > 0)
    }

    function test_4_theRightCodePairsAndTheTwoBoxesWork() {
        tryVerify(function () { return child(page, "showCode").enabled }, 2000)
        tap(child(page, "showCode"))
        tryVerify(function () { return m.windowOpen }, 5000)
        child(page, "sasField").text = "123 456"
        tap(child(page, "sasSubmit"))
        tryVerify(function () { return m.peers.length === 1 }, 5000)
        var tag = m.peers[0].peer
        tryVerify(function () { return child(page, "peerLabel-" + tag) !== null }, 3000)
        verify(child(page, "peerLabel-" + tag).text.indexOf("PEER · fake-laptop (self-reported)") === 0)
        compare(child(page, "borrow-" + tag).text, "Borrow: off")
        tap(child(page, "borrow-" + tag))
        tryVerify(function () { return m.peers.length === 1 && m.peers[0].borrow === true }, 3000)
        tryVerify(function () { return child(page, "borrow-" + tag).text === "Borrow: on" }, 3000)
        tap(child(page, "status-" + tag))
        tryVerify(function () { return m.peers[0].state === true }, 3000)
        tap(child(page, "suspend-" + tag))
        tryVerify(function () { return m.peers[0].status === "suspended" }, 3000)
        compare(child(page, "suspend-" + tag).text, "Restore")
        tap(child(page, "suspend-" + tag))
        tryVerify(function () { return m.peers[0].status === "paired" }, 3000)
        shot(page, "3-paired")
        page.destroy()
        page = null
    }

    function test_5_useMyDevicesOnTheTryPage() {
        var p = Qt.createComponent("../../qml/TryPage.qml").createObject(tc, { model: m, width: 400, height: 880 })
        verify(p, "TryPage did not load")
        verify(child(p, "useDevices") !== null)
        var field = child(p, "tryPrompt")
        field.text = "hello"
        tryVerify(function () { return child(p, "useDevices").enabled }, 3000)
        tap(child(p, "useDevices"))
        tryVerify(function () { return m.answer.done && m.answer.record !== null }, 5000)
        compare(m.answer.text, "From fake-laptop.")
        tryVerify(function () { return child(p, "peerRow").visible }, 2000)
        verify(child(p, "peerLabel").text.indexOf("PEER") === 0)
        verify(child(p, "meshProvenance").text.indexOf("served by peer:fake-laptop") === 0)
        verify(child(p, "meshAnswerText").text === "From fake-laptop.")
        shot(p, "4-try")
        p.destroy()
    }

    function test_6_peerWordsInTheLedger() {
        var terminal = { egress: "peer", terminal: true, meshKind: null, meshCode: null, destAddr: null, peerAlias: "fake-laptop", peerPath: "lan",
                         servedModel: "stories15m", requestedModel: "auto", status: 200, latencyMs: 40 }
        compare(Models.ledgerSummary(terminal), "borrowed from peer:fake-laptop (self-reported) (stories15m, status 200, via lan, 40 ms)")
        var dial = { egress: "peer", terminal: false, meshKind: "dial", meshCode: "connected", destAddr: "192.168.1.20:11436" }
        compare(Models.ledgerSummary(dial), "asked a paired device: connected (192.168.1.20:11436)")
        compare(Models.ledgerSummary({ egress: "cloud" }), null)
    }
}
