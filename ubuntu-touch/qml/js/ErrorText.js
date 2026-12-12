.pragma library

// What the owner reads for each `error{code}` of asom-ut-ctl/1. The wording is the node's own (ErrorMapping.kt, UiErrorCode);
// tools/check_texts.py fails the build when the two lists differ.
var MESSAGES = {
    "NOT_PAIRED": "this app is not paired",
    "TOKEN_REVOKED": "this pairing was revoked",
    "NO_PROVIDER_KEY": "pair a device to use asom here",
    "MODEL_UNKNOWN": "no paired device has this model",
    "ALL_PROVIDERS_COOLING": "all your paired devices are unavailable",
    "LOCAL_ENGINE_ABSENT": "this device has no local engine",
    "UNSUPPORTED_BY_DRIVER": "this build cannot do that yet",
    "CONTEXT_OVERFLOW": "the request is longer than this model can read",
    "MODEL_OOM": "this device ran out of memory for that model",
    "LEDGER_UNAVAILABLE": "the ledger cannot be written, so nothing was sent",
    "MESH_STREAM_INTERRUPTED": "the paired device stopped in the middle of the answer",
    "INTERRUPTED_BY_SUSPEND": "the app was paused, so the answer was cut"
}

var FALLBACK = "the node reported an error this build does not know"

function messageFor(code) {
    return Object.prototype.hasOwnProperty.call(MESSAGES, code) ? MESSAGES[code] : FALLBACK
}

// The owner-facing reason for a plugin failure (NodeProcess.failed): fixed words, never a path.
var FAILURES = {
    "runtime-missing": "the bundled Java runtime is missing from this install",
    "runtime-hash-mismatch": "the bundled Java runtime does not match its checksum list, so it was not started",
    "jar-missing": "the node program is missing from this install",
    "jar-hash-mismatch": "the node program does not match its checksum, so it was not started",
    "options-missing": "the runtime options file is missing from this install",
    "spawn-failed": "the node could not be started",
    "line-too-long": "the node sent a line over 1 MiB, so it was stopped",
    "bad-frame": "the node sent something that is not a frame, so it was stopped"
}

function failureText(reason) {
    return Object.prototype.hasOwnProperty.call(FAILURES, reason) ? FAILURES[reason] : "the node stopped for an unknown reason"
}

// S2: what the owner reads for each `download.done{result}` of asom-ut-ctl/1. Fixed words; the node's own detail may follow them.
var DOWNLOAD_RESULTS = {
    "ok": "downloaded and checked: the file matches its checksum",
    "hash_mismatch": "refused: the file does not match its checksum, so it was deleted",
    "size_mismatch": "refused: the file has the wrong size, so it was deleted",
    "host_refused": "refused: the address is not one the consent screen listed",
    "http_error": "stopped: the connection failed or the server said no; what arrived is kept, so you can resume",
    "insufficient_storage": "not started: there is not enough free storage",
    "cancelled": "stopped by you; what arrived is kept, so you can resume",
    "ledger_unavailable": "refused: the ledger cannot be written, so nothing was fetched",
    "consent_mismatch": "refused: what you were shown is not what the node would fetch",
    "unknown_model": "refused: the node does not know this model",
    "not_fit": "refused: this model does not fit this phone",
    "busy": "not started: another download is running",
    "interrupted": "stopped: the app was paused"
}

function downloadResultText(result) {
    return Object.prototype.hasOwnProperty.call(DOWNLOAD_RESULTS, result) ? DOWNLOAD_RESULTS[result] : "the node reported a result this build does not know"
}
