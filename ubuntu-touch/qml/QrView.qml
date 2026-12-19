import QtQuick 2.12
import "tokens"

// The pairing QR. The node renders it (zxing-core, a PNG over stdio, pair.window{png}); this item only paints that PNG, with no smoothing
// so the modules stay square. The quiet zone and the white background are part of the PNG: a camera reads a QR, so nothing here carries
// a meaning by colour (Invariant 6). Painted with a Canvas because the plain-text law (tools/check_qml_text.py) admits no Image type.
// The page sets width and height (the same number).
Canvas {
    id: qr

    property string png: ""
    readonly property string url: png === "" ? "" : "data:image/png;base64," + png
    property bool loaded: false

    renderTarget: Canvas.Image
    antialiasing: false

    onUrlChanged: {
        loaded = false
        if (url !== "")
            loadImage(url)
        requestPaint()
    }
    onImageLoaded: {
        loaded = isImageLoaded(url)
        requestPaint()
    }
    onPaint: {
        var c = getContext("2d")
        c.reset()
        c.clearRect(0, 0, width, height)
        if (url !== "" && isImageLoaded(url)) {
            c.imageSmoothingEnabled = false
            c.drawImage(url, 0, 0, width, height)
        }
    }
}
