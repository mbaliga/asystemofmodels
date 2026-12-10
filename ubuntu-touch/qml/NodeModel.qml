import QtQuick 2.12
import Asom.Bridge 1.0
import "js/Frames.js" as Frames
import "js/ErrorText.js" as ErrorText

// The UI's view of the node: it owns the bridge objects, speaks asom-ut-ctl/1 through Frames.js, and exposes plain properties
// to the pages. The node is the only source of truth: nothing here is computed from anything but a frame.
Item {
    id: model
    visible: false

    property string nodeState: "idle"
    property int sessions: 0
    property bool ready: false
    property string nodeTag: ""
    property string keyStorage: ""
    property string lending: "off"
    property string failure: ""
    property string failureText: ""
    property string notice: ""
    property var answer: ({ rid: "", text: "", record: null, error: "", done: true })
    property var peers: []
    property var rows: []

    // S3: the Devices screen. All of it comes from frames of the node. `clockMs` moves once a second with the plugin's lifecycle heartbeat
    // (no Timer type is allowed in qml/), and the pairing countdown is computed from it.
    property var net: []
    property var pairWindow: null
    property var pairState: ({ state: "", detail: "", peer: "" })
    property var meshResult: ({ what: "", code: "" })
    property double clockMs: Date.now()
    readonly property bool windowOpen: pairWindow !== null && pairState.state !== "CLOSED" && pairState.state !== "DONE" && pairState.state !== "ABORTED"
    readonly property int windowSecondsLeft: pairWindow === null ? 0 : Math.max(0, Math.ceil((pairWindow.windowMs - Math.max(0, clockMs - pairWindow.openedAt)) / 1000))
    readonly property bool hasConfirmedNetwork: {
        for (var i = 0; i < net.length; i++)
            if (net[i].confirmed)
                return true
        return false
    }
    property var selfTestResult: null
    property int ridCounter: 0
    property bool inflight: false

    // S2: the one-click models. Everything here comes from a frame of the node: the catalogue, what fits, the downloads, the engine.
    property var profile: null
    property var catalogue: []
    property var engine: ({ present: false, backend: "none", commit: "", reason: "", nCtx: 0, installed: [] })
    // modelId -> { running, bytes, total, result, detail }
    property var downloads: ({})
    // modelId -> { running, ok, checks, tokPerSecX10, reason }
    property var verifies: ({})
    property var tryAnswer: ({ rid: "", modelId: "", text: "", record: null, error: "", done: true, tokPerSecX10: 0, completionTokens: 0 })
    property int genCounter: 0

    property alias process: proc
    property alias display: keeper
    property alias lifecycle: lc
    // Tests only. Production QML never sets it, so the bundled runtime is always what runs.
    property alias testCommand: proc.testCommand

    signal frame(var frame)

    function begin() {
        var installDir = String(Qt.resolvedUrl("..")).replace(/^file:\/\//, "").replace(/\/$/, "")
        if (proc.installDir === "")
            proc.installDir = installDir
        if (!proc.start())
            return false
        return true
    }

    function end() {
        keeper.release()
        proc.stop()
    }

    function send(text) {
        return proc.send(text)
    }

    function borrow(modelName, prompt) {
        ridCounter += 1
        var rid = "r" + ridCounter
        answer = { rid: rid, text: "", record: null, error: "", done: false }
        inflight = true
        keeper.hold()
        if (!proc.send(Frames.borrow(rid, modelName, prompt, 256))) {
            finish("INTERRUPTED_BY_SUSPEND")
            return ""
        }
        return rid
    }

    function cancel() {
        if (answer.rid === "" || answer.done)
            return
        proc.send(Frames.cancel(answer.rid))
        answer = { rid: answer.rid, text: answer.text, record: null, error: "cancelled", done: true }
        inflight = false
        keeper.release()
    }

    function finish(code) {
        keeper.release()
        inflight = false
        answer = { rid: answer.rid, text: answer.text, record: answer.record, error: code === "" ? "" : ErrorText.messageFor(code), done: true }
    }

    // ------------------------------------------------------------------ S3: devices

    function loadDevices() {
        proc.send(Frames.netList())
        proc.send(Frames.peers(true))
    }

    function confirmNetwork(id, on) {
        return proc.send(on ? Frames.netConfirm(id) : Frames.netUnconfirm(id))
    }

    function openPairingWindow() {
        return proc.send(Frames.pairOpen())
    }

    function closePairingWindow() {
        return proc.send(Frames.pairCancel())
    }

    // The code the owner typed from the other device. It is sent as typed and never kept here.
    function typeCode(code) {
        return proc.send(Frames.pairTyped(code))
    }

    function peerOp(peer, op) {
        return op === "revoke" ? proc.send(Frames.revoke(peer)) : proc.send(Frames.peerOp(peer, op))
    }

    function grant(peer, borrow, status) {
        return proc.send(Frames.peerGrant(peer, borrow, status))
    }

    function addEndpoint(peer, addr, port) {
        return proc.send(Frames.peerEndpoint(peer, addr, port))
    }

    function handleMeshFrame(f) {
        if (f.t === "net") {
            net = f.list
        } else if (f.t === "pair.window") {
            clockMs = Date.now()
            pairWindow = { qr: f.qr, png: f.png, windowMs: f.windowMs, port: f.port, addrs: f.addrs, openedAt: clockMs }
            pairState = { state: "WINDOW_OPEN", detail: "", peer: "" }
        } else if (f.t === "pair.state") {
            pairState = { state: f.state, detail: f.detail, peer: f.peer }
            if (f.state === "CLOSED" || f.state === "DONE" || f.state === "ABORTED")
                proc.send(Frames.peers(true))
        } else if (f.t === "mesh.result") {
            meshResult = { what: f.what, code: f.code }
            if (f.what === "net.confirm" || f.what === "net.unconfirm")
                proc.send(Frames.netList())
            else if (f.what === "peer.op" || f.what === "peer.grant")
                proc.send(Frames.peers(true))
        }
    }

    // ------------------------------------------------------------------ S2: models

    function loadModels() {
        proc.send(Frames.catalogueList())
        proc.send(Frames.engineStatus())
    }

    function withEntry(map, id, entry) {
        var out = {}
        for (var k in map)
            out[k] = map[k]
        out[id] = entry
        return out
    }

    // The display is held while a download, a check or a generation runs (L-UT2), and given back the moment none does.
    function refreshHold() {
        var busy = !tryAnswer.done
        for (var d in downloads)
            if (downloads[d].running)
                busy = true
        for (var v in verifies)
            if (verifies[v].running)
                busy = true
        if (busy)
            keeper.hold()
        else
            keeper.release()
    }

    // `bytes` and `sha256` are the ones the consent dialog showed; the node refuses the download if they are not the ones it would fetch.
    function startDownload(modelId, bytes, sha256) {
        downloads = withEntry(downloads, modelId, { running: true, bytes: 0, total: bytes, result: "", detail: "" })
        refreshHold()
        return proc.send(Frames.downloadStart(modelId, bytes, sha256))
    }

    function cancelDownload(modelId) {
        proc.send(Frames.downloadCancel(modelId))
    }

    function verifyModel(modelId) {
        verifies = withEntry(verifies, modelId, { running: true, ok: false, checks: [], tokPerSecX10: 0, reason: "" })
        refreshHold()
        return proc.send(Frames.engineVerify(modelId))
    }

    function generate(modelId, prompt) {
        genCounter += 1
        var rid = "g" + genCounter
        tryAnswer = { rid: rid, modelId: modelId, text: "", record: null, error: "", done: false, tokPerSecX10: 0, completionTokens: 0 }
        refreshHold()
        if (!proc.send(Frames.generateStart(rid, modelId, prompt, 128, 700))) {
            tryAnswer = { rid: rid, modelId: modelId, text: "", record: null, error: ErrorText.messageFor("INTERRUPTED_BY_SUSPEND"), done: true, tokPerSecX10: 0, completionTokens: 0 }
            refreshHold()
            return ""
        }
        return rid
    }

    function cancelGenerate() {
        if (tryAnswer.done)
            return
        proc.send(Frames.generateCancel(tryAnswer.rid))
        tryAnswer = { rid: tryAnswer.rid, modelId: tryAnswer.modelId, text: tryAnswer.text, record: null, error: "stopped", done: true, tokPerSecX10: 0, completionTokens: 0 }
        refreshHold()
    }

    function handleModelFrame(f) {
        if (f.t === "catalogue") {
            profile = f.profile
            catalogue = f.models
        } else if (f.t === "engine.status") {
            engine = f.status
        } else if (f.t === "download.progress") {
            downloads = withEntry(downloads, f.modelId, { running: true, bytes: f.bytes, total: f.total, result: "", detail: "" })
        } else if (f.t === "download.done") {
            var was = downloads[f.modelId]
            downloads = withEntry(downloads, f.modelId, { running: false, bytes: was ? was.bytes : 0, total: was ? was.total : 0,
                                                          result: f.result, detail: f.detail })
            refreshHold()
            loadModels()
        } else if (f.t === "engine.verified") {
            verifies = withEntry(verifies, f.modelId, { running: false, ok: f.ok, checks: f.checks, tokPerSecX10: f.tokPerSecX10 === null ? 0 : f.tokPerSecX10, reason: f.reason })
            refreshHold()
        } else if (f.t === "generate.token") {
            if (f.rid === tryAnswer.rid && !tryAnswer.done)
                tryAnswer = { rid: tryAnswer.rid, modelId: tryAnswer.modelId, text: tryAnswer.text + f.delta, record: null, error: "", done: false, tokPerSecX10: 0, completionTokens: 0 }
        } else if (f.t === "generate.end") {
            if (f.rid === tryAnswer.rid) {
                tryAnswer = { rid: tryAnswer.rid, modelId: tryAnswer.modelId, text: tryAnswer.text, record: f.record, error: "", done: true,
                              tokPerSecX10: f.tokPerSecX10, completionTokens: f.usage.completionTokens }
                refreshHold()
                loadModels()
            }
        }
    }

    function handleLine(text) {
        var f = Frames.parseNode(text)
        if (f === null) {
            failure = "bad-frame"
            failureText = ErrorText.failureText("bad-frame")
            proc.stop()
            return
        }
        frame(f)
        handleModelFrame(f)
        handleMeshFrame(f)
        if (f.t === "hello_ack") {
            nodeTag = f.nodeTag
            keyStorage = f.keyStorage
            ready = true
            loadModels()
        } else if (f.t === "state") {
            nodeState = f.node
            sessions = f.sessions
            lending = f.lending
        } else if (f.t === "chunk") {
            if (f.rid === answer.rid && !answer.done)
                answer = { rid: answer.rid, text: answer.text + f.delta, record: null, error: "", done: false }
        } else if (f.t === "end") {
            if (f.rid === answer.rid) {
                keeper.release()
                inflight = false
                answer = { rid: answer.rid, text: answer.text, record: f.record, error: "", done: true }
            }
        } else if (f.t === "error") {
            if (f.rid !== null && f.rid === tryAnswer.rid && !tryAnswer.done) {
                tryAnswer = { rid: tryAnswer.rid, modelId: tryAnswer.modelId, text: tryAnswer.text, record: null, error: ErrorText.messageFor(f.code),
                              done: true, tokPerSecX10: 0, completionTokens: 0 }
                refreshHold()
            } else if (f.rid !== null && f.rid === answer.rid)
                finish(f.code)
            else
                notice = ErrorText.messageFor(f.code)
        } else if (f.t === "peers") {
            peers = f.list
        } else if (f.t === "rows") {
            rows = f.rows
        } else if (f.t === "selftest") {
            selfTestResult = f.result
        }
    }

    NodeProcess {
        id: proc
        onLineReceived: model.handleLine(line)
        onStarted: {
            proc.send(Frames.hello())
            proc.send(Frames.lifecycle(lc.state))
        }
        onFailed: {
            model.failure = reason
            model.failureText = ErrorText.failureText(reason)
        }
        onExited: {
            model.ready = false
            model.nodeState = "interrupted"
            model.keeperReleaseAll()
        }
    }

    function keeperReleaseAll() {
        keeper.release()
        inflight = false
    }

    DisplayKeeper {
        id: keeper
    }

    LifecycleForwarder {
        id: lc
        onReport: {
            model.clockMs = Date.now()
            if (proc.running)
                proc.send(Frames.lifecycle(state))
        }
        onStateChanged: {
            // L-UT2: leaving the foreground ends the hold at once, without waiting for the node.
            if (state !== "active")
                keeper.release()
        }
    }
}
