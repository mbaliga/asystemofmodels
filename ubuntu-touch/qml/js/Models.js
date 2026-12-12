.pragma library

// The words of the one-click models screens (S2). Everything shown comes from a frame of the node; this file only formats it.

function bytesText(n) {
    if (n >= 1000000000)
        return (n / 1000000000).toFixed(2) + " GB"
    if (n >= 1000000)
        return (n / 1000000).toFixed(1) + " MB"
    if (n >= 1000)
        return (n / 1000).toFixed(1) + " kB"
    return n + " bytes"
}

function percent(done, total) {
    return total > 0 ? Math.min(100, Math.floor(done * 100 / total)) : 0
}

// 0 to 1, for the width of a progress bar
function fraction(done, total) {
    return total > 0 ? Math.min(1, done / total) : 0
}

function tokPerSecText(x10) {
    return Math.floor(x10 / 10) + "." + (x10 % 10) + " tok/s"
}

// One line about whether the model fits this phone, in words (never colour).
function fitText(m) {
    if (m.fitOk)
        return "fits this phone (needs about " + bytesText(m.needRamBytes) + " of memory while it runs)"
    return "does not fit this phone: " + (m.fitReasons.length > 0 ? m.fitReasons[0] : "unknown reason")
}

// What the model is on this phone: from the node's disk state and the download in flight.
function stateText(m, dl) {
    if (dl && dl.running)
        return "downloading: " + percent(dl.bytes, dl.total) + "% (" + bytesText(dl.bytes) + " of " + bytesText(dl.total) + ")"
    if (m.state === "verified")
        return "installed on this phone"
    if (m.state === "partial")
        return "partly downloaded (" + bytesText(m.partialBytes) + " of " + bytesText(m.bytes) + ")"
    return "not downloaded"
}

function checksumText(m) {
    if (m.shaSource === "hashed")
        return "SHA-256 " + m.sha256.substring(0, 16) + "... (hashed: asom computed it from the file)"
    if (m.shaSource === "hf-reported")
        return "SHA-256 " + m.sha256.substring(0, 16) + "... (reported by Hugging Face; asom has not hashed this file itself)"
    return "SHA-256 " + m.sha256.substring(0, 16) + "..."
}

// The hosts the download may touch, each with its role. The CDN host is a pattern the source redirects to.
function hostsText(m) {
    var out = []
    for (var i = 0; i < m.hosts.length; i++) {
        var h = m.hosts[i]
        out.push(h.indexOf("*.") === 0 ? h + " (the content network the source redirects to)" : h + " (the source of the file)")
    }
    return out.join("; ")
}

function verifyText(v) {
    if (!v)
        return ""
    if (v.running)
        return "checking on this phone..."
    if (v.ok)
        return "checked on this phone" + (v.tokPerSecX10 > 0 ? ": " + tokPerSecText(v.tokPerSecX10) : "")
    return "check failed: " + v.reason
}

// A readable line for the rows the models screens create (download hops and local answers); null for every other row.
function ledgerSummary(row) {
    if (!row || typeof row.egress !== "string")
        return null
    if (row.egress === "download")
        return "download: " + row.servedProvider + " " + row.servedModel + " (HTTP " + row.status + ", " + row.latencyMs + " ms)"
    if (row.egress === "local")
        return "local answer: " + (row.servedModel !== null ? row.servedModel : row.requestedModel) + " (status " + row.status + ", this device, nothing left the phone)"
    return peerSummary(row)
}

// S3: the rows of a borrow. A terminal row says who answered; a mesh row says what was done on the wire. Words first; the shape beside the
// row on the Ledger page repeats it. A peer's name is what the peer says about itself.
function peerSummary(row) {
    if (row.egress !== "peer")
        return null
    if (row.meshKind === "dial")
        return "asked a paired device: " + (row.meshCode !== null ? row.meshCode : "dial") + (row.destAddr !== null ? " (" + row.destAddr + ")" : "")
    if (row.meshKind === "session")
        return "session with a paired device ended" + (row.meshCode !== null ? ": " + row.meshCode : "")
    if (row.meshKind !== null && row.meshKind !== undefined)
        return "wire event with a paired device: " + row.meshKind + (row.meshCode !== null ? " " + row.meshCode : "")
    if (row.terminal === true)
        return "borrowed from peer:" + (row.peerAlias !== null ? row.peerAlias + " (self-reported)" : "?") + " (" + (row.servedModel !== null ? row.servedModel : row.requestedModel) +
               ", status " + row.status + (row.peerPath !== null ? ", via " + row.peerPath : "") + ", " + row.latencyMs + " ms)"
    return null
}
