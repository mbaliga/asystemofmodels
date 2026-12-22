import QtQuick 2.12
import Lomiri.Components 1.3
import "tokens"
import "js/Frames.js" as Frames
import "js/Models.js" as Models

// The node's own ledger rows, as the node wrote them. Export through Content Hub (UT-1) shows the exact JSON first.
Item {
    id: page

    property var model

    Component.onCompleted: page.model.send(Frames.ledger(0, 50))

    Column {
        anchors { fill: parent; margins: Tokens.space }
        spacing: Tokens.space

        Button {
            objectName: "ledgerRefresh"
            text: "Refresh"
            enabled: page.model.ready
            onClicked: page.model.send(Frames.ledger(0, 50))
        }
        Label {
            objectName: "ledgerEmpty"
            textFormat: Text.PlainText
            visible: page.model.rows.length === 0
            width: parent.width
            wrapMode: Text.WordWrap
            color: Tokens.text
            font.pixelSize: Tokens.fontBody
            text: "The ledger is empty: this app has not sent anything anywhere."
        }
        Repeater {
            model: page.model.rows
            delegate: Column {
                width: page.width - Tokens.spaceMd
                // S2: a download hop or a local answer, in words, above the row exactly as the node wrote it.
                // S3: a borrowed answer or a wire event; the triangle is the peer shape (a second signal beside the words).
                Glyph {
                    objectName: "ledgerPeerShape"
                    visible: modelData.egress === "peer"
                    shape: Tokens.shapePeer
                    color: Tokens.cyan
                }
                Label {
                    objectName: "ledgerSummary"
                    textFormat: Text.PlainText
                    visible: Models.ledgerSummary(modelData) !== null
                    width: parent.width
                    wrapMode: Text.WordWrap
                    color: Tokens.text
                    font.pixelSize: Tokens.fontBody
                    text: Models.ledgerSummary(modelData) !== null ? Models.ledgerSummary(modelData) : ""
                }
                Label {
                    objectName: "ledgerRow"
                    textFormat: Text.PlainText
                    width: parent.width
                    wrapMode: Text.WordWrap
                    color: Tokens.text
                    font.pixelSize: Tokens.fontSmall
                    text: JSON.stringify(modelData)
                }
            }
        }
    }
}
