import QtQuick 2.12
import Lomiri.Components 1.3
import "tokens"
import "js/Models.js" as Models

// Try (S2): ask an installed model a question. The answer streams from the engine inside this phone's own node process: no listener,
// no network, nothing leaves the phone. The LOCAL mark is a shape AND the words "this device"; tok/s is the node's own number.
Item {
    id: page

    property var model
    readonly property bool hasNode: page.model !== null && page.model !== undefined
    readonly property var installed: page.hasNode && page.model.engine !== undefined ? page.model.engine.installed : []
    property string selected: ""
    readonly property string chosen: page.installed.indexOf(page.selected) >= 0 ? page.selected : (page.installed.length > 0 ? page.installed[0] : "")
    readonly property var answer: page.hasNode ? page.model.tryAnswer : ({ text: "", record: null, error: "", done: true, tokPerSecX10: 0, completionTokens: 0 })

    Flickable {
        anchors.fill: parent
        contentHeight: column.height + Tokens.spaceLg
        clip: true

        Column {
            id: column
            x: Tokens.space
            y: Tokens.space
            width: page.width - Tokens.space - Tokens.space
            spacing: Tokens.space

            HyleLabel {
                objectName: "pageTitle"
                width: parent.width
                weightName: "bold"
                font.pixelSize: Tokens.fontTitle
                text: "Try"
            }
            HyleLabel {
                objectName: "tryHelp"
                width: parent.width
                text: !page.hasNode ? "No node is connected to this page"
                      : !page.hasNode || !page.model.engine.present ? "This build has no local engine, so nothing can run here"
                      : page.installed.length === 0 ? "No model is installed yet: download one on the Models page"
                      : "The answer is made on this phone. Nothing leaves it."
            }
            Row {
                spacing: Tokens.space
                Repeater {
                    model: page.installed
                    delegate: Button {
                        objectName: "pick-" + modelData
                        text: modelData + (modelData === page.chosen ? " (selected)" : "")
                        onClicked: page.selected = modelData
                    }
                }
            }
            TextField {
                id: promptField
                objectName: "tryPrompt"
                width: parent.width
                placeholderText: "your prompt"
            }
            Row {
                spacing: Tokens.space
                Button {
                    objectName: "trySend"
                    text: "Send"
                    enabled: page.hasNode && page.model.ready && page.model.engine.present && page.chosen !== "" && page.answer.done && promptField.text !== ""
                    onClicked: page.model.generate(page.chosen, promptField.text)
                }
                Button {
                    objectName: "tryStop"
                    text: "Stop"
                    enabled: page.hasNode && !page.answer.done
                    onClicked: page.model.cancelGenerate()
                }
            }
            Row {
                objectName: "localRow"
                visible: page.answer.rid !== undefined && page.answer.rid !== "" && page.answer.error === ""
                spacing: Tokens.space
                Glyph {
                    objectName: "localShape"
                    anchors.verticalCenter: parent.verticalCenter
                    shape: Tokens.shapeThisDevice
                    color: Tokens.violet
                }
                HyleLabel {
                    objectName: "localLabel"
                    anchors.verticalCenter: parent.verticalCenter
                    width: implicitWidth
                    wrapMode: Text.NoWrap
                    weightName: "medium"
                    text: "LOCAL · " + Tokens.labelThisDevice
                }
            }
            HyleLabel {
                objectName: "tryAnswerText"
                width: parent.width
                text: page.answer.text
            }
            HyleLabel {
                objectName: "tryError"
                visible: page.answer.error !== ""
                width: parent.width
                text: page.answer.error
            }
            HyleLabel {
                objectName: "tryProvenance"
                visible: page.answer.record !== null && page.answer.record !== undefined
                width: parent.width
                font.pixelSize: Tokens.fontSmall
                color: Tokens.textMuted
                text: page.answer.record ? page.answer.record.provenance : ""
            }
            HyleLabel {
                objectName: "tryRate"
                visible: page.answer.done && page.answer.record !== null && page.answer.record !== undefined
                width: parent.width
                font.pixelSize: Tokens.fontSmall
                text: page.answer.record ? page.answer.completionTokens + " tokens, " + Models.tokPerSecText(page.answer.tokPerSecX10) + ", on this device" : ""
            }
        }
    }
}
