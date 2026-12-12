.pragma library

// asom-ut-ctl/1, UI side (ubuntu-touch.md 7.3): one JSON object per line. Integers only; a string never holds a lone
// surrogate (the node's strict tokenizer would end the session on one), so text typed or pasted is scrubbed first.

var MAX_LINE_BYTES = 1048576

function scrub(s) {
    var out = ""
    for (var i = 0; i < s.length; i++) {
        var c = s.charCodeAt(i)
        if (c >= 0xD800 && c <= 0xDBFF) {
            var d = i + 1 < s.length ? s.charCodeAt(i + 1) : 0
            if (d >= 0xDC00 && d <= 0xDFFF) {
                out += s.charAt(i) + s.charAt(i + 1)
                i++
            } else {
                out += "�"
            }
        } else if (c >= 0xDC00 && c <= 0xDFFF) {
            out += "�"
        } else {
            out += s.charAt(i)
        }
    }
    return out
}

function line(obj) {
    return JSON.stringify(obj)
}

function hello() { return line({ t: "hello", v: 1 }) }
function lifecycle(state) { return line({ t: "lifecycle", state: state }) }
function borrow(rid, model, prompt, maxTokens) {
    return line({ t: "borrow", rid: rid, model: scrub(model), messages: [{ role: "user", content: scrub(prompt) }],
                  maxTokens: Math.floor(maxTokens), stream: true })
}
function cancel(rid) { return line({ t: "cancel", rid: rid }) }
function peers(open) { return line({ t: "peers", op: open ? "open" : "close" }) }
function pairBegin(value) { return line({ t: "pair", op: "begin", value: scrub(value) }) }
function pairConfirm(value) { return line({ t: "pair", op: "confirm", value: scrub(value) }) }
function pairApprove() { return line({ t: "pair", op: "approve" }) }
function revoke(peer) { return line({ t: "revoke", peer: scrub(peer) }) }
function ledger(since, limit) { return line({ t: "ledger", since: Math.floor(since), limit: Math.floor(limit) }) }
function exportKind(kind) { return line({ t: "export", kind: kind }) }
function selftest() { return line({ t: "selftest" }) }

// S2: the one-click model frames. Integers only. downloadStart carries the bytes and the sha256 the consent dialog showed: the node
// refuses the download when they are not the ones it would fetch (no network is touched before that check).
function catalogueList() { return line({ t: "catalogue.list" }) }
function engineStatus() { return line({ t: "engine.status" }) }
function downloadStart(modelId, bytes, sha256) { return line({ t: "download.start", modelId: modelId, bytes: Math.floor(bytes), sha256: sha256 }) }
function downloadCancel(modelId) { return line({ t: "download.cancel", modelId: modelId }) }
function engineVerify(modelId) { return line({ t: "engine.verify", modelId: modelId }) }
function generateStart(rid, modelId, prompt, maxTokens, temperaturePermille) {
    return line({ t: "generate.start", rid: rid, modelId: modelId, messages: [{ role: "user", content: scrub(prompt) }],
                  params: { maxTokens: Math.floor(maxTokens), temperaturePermille: Math.floor(temperaturePermille) } })
}
function generateCancel(rid) { return line({ t: "generate.cancel", rid: rid }) }
function shutdown() { return line({ t: "shutdown" }) }

// S3 (s3-ubuntu-touch): the mesh frames of the Devices screen. All of them are owner acts: the node refuses them when the UI is not active.
// netConfirm is the owner saying "this is a network I trust": only WIFI and ETHERNET are accepted by the node. pairOpen opens the 120 s
// window (this phone is the one that asks for the code). pairTyped carries the code the owner TYPED from the other device's screen.
function netList() { return line({ t: "net.list" }) }
function netConfirm(id) { return line({ t: "net.confirm", id: scrub(id) }) }
function netUnconfirm(id) { return line({ t: "net.unconfirm", id: scrub(id) }) }
function pairOpen() { return line({ t: "pair.open" }) }
function pairCancel() { return line({ t: "pair.cancel" }) }
function pairTyped(code) { return pairConfirm(code) }
// op is one of suspend, restore, forget (revoke is its own frame)
function peerOp(peer, op) { return line({ t: "peer.op", peer: scrub(peer), op: op }) }
// the two boxes: Borrow and Status. Nothing else can be granted from this phone.
function peerGrant(peer, borrow, status) { return line({ t: "peer.grant", peer: scrub(peer), borrow: borrow === true, status: status === true }) }
function peerEndpoint(peer, addr, port) { return line({ t: "peer.endpoint", peer: scrub(peer), addr: scrub(addr), port: Math.floor(port) }) }

// A node line as an object, or null when it is not a frame. The node only ever sends frames; null means the pipe is broken.
function parseNode(text) {
    try {
        var o = JSON.parse(text)
        if (o !== null && typeof o === "object" && typeof o.t === "string")
            return o
    } catch (e) {
    }
    return null
}
