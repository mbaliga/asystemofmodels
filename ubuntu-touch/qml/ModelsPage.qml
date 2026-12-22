import QtQuick 2.12
import Lomiri.Components 1.3
import "tokens"
import "js/Models.js" as Models
import "js/ErrorText.js" as ErrorText

// Models (S2): the one-click list of this phone. Every model the node says fits is offered; a starter is marked in words. Download opens
// the consent screen first: the node does nothing on the network until the owner accepts it. Progress, cancel and the check on this
// phone are the node's own frames; nothing here is computed from anything else.
Item {
    id: page

    property var model
    readonly property bool hasNode: page.model !== null && page.model !== undefined
    readonly property var items: page.hasNode && page.model.catalogue !== undefined ? page.model.catalogue : []
    // the catalogue entry whose consent screen is open, or null
    property var consentEntry: null

    function entryFor(id) {
        for (var i = 0; i < page.items.length; i++)
            if (page.items[i].id === id)
                return page.items[i]
        return null
    }

    function download(id) {
        return page.hasNode && page.model.downloads[id] !== undefined ? page.model.downloads[id] : null
    }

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
                text: "Models"
            }
            HyleLabel {
                objectName: "pageText"
                width: parent.width
                text: !page.hasNode ? "No node is connected to this page"
                      : !page.model.ready ? "The node is starting"
                      : page.items.length === 0 ? "Asking the node for the list of models that fit this phone"
                      : "Nothing is downloaded until you accept the consent screen. A download runs only while this app is open."
            }
            HyleLabel {
                objectName: "engineLine"
                width: parent.width
                font.pixelSize: Tokens.fontSmall
                color: Tokens.textMuted
                visible: page.hasNode && page.model.engine !== undefined
                text: page.hasNode && page.model.engine.present ? "engine: llama.cpp " + page.model.engine.commit.substring(0, 8) + ", " + page.model.engine.backend + ", runs on this phone"
                      : "engine: none in this build, so a model can be downloaded but not run"
            }
            Repeater {
                model: page.items
                delegate: Rectangle {
                    id: row
                    objectName: "modelRow-" + modelData.id
                    width: column.width
                    height: rowColumn.height + Tokens.space + Tokens.space
                    color: Tokens.surface
                    border.color: Tokens.outline
                    border.width: Tokens.borderThin
                    readonly property var dl: page.download(modelData.id)
                    readonly property var check: page.hasNode ? page.model.verifies[modelData.id] : undefined

                    Column {
                        id: rowColumn
                        x: Tokens.space
                        y: Tokens.space
                        width: row.width - Tokens.space - Tokens.space
                        spacing: Tokens.spaceXs

                        Row {
                            spacing: Tokens.space
                            HyleLabel {
                                objectName: "modelName"
                                weightName: "medium"
                                width: rowColumn.width - (modelData.starter ? starterBadge.width + Tokens.space : 0)
                                text: modelData.id
                            }
                            Rectangle {
                                id: starterBadge
                                objectName: "starterBadge"
                                visible: modelData.starter
                                width: starterText.width + Tokens.spaceXs + Tokens.spaceXs
                                height: starterText.height + Tokens.spaceXs + Tokens.spaceXs
                                color: Tokens.surface
                                border.color: Tokens.violet
                                border.width: Tokens.borderThick
                                HyleLabel {
                                    id: starterText
                                    objectName: "starterText"
                                    x: Tokens.spaceXs
                                    y: Tokens.spaceXs
                                    width: implicitWidth
                                    wrapMode: Text.NoWrap
                                    font.pixelSize: Tokens.fontSmall
                                    text: "starter for this phone"
                                }
                            }
                        }
                        HyleLabel {
                            objectName: "modelMeta"
                            width: parent.width
                            font.pixelSize: Tokens.fontSmall
                            color: Tokens.textMuted
                            text: Models.bytesText(modelData.bytes) + " · " + modelData.licence + " · " + modelData.publisher
                        }
                        HyleLabel {
                            objectName: "modelFit"
                            width: parent.width
                            font.pixelSize: Tokens.fontSmall
                            text: Models.fitText(modelData)
                        }
                        HyleLabel {
                            objectName: "modelState"
                            width: parent.width
                            text: Models.stateText(modelData, row.dl)
                        }
                        Rectangle {
                            objectName: "progressTrack"
                            visible: row.dl !== null && row.dl.running
                            width: parent.width
                            height: Tokens.spaceMd
                            color: Tokens.background
                            border.color: Tokens.outline
                            border.width: Tokens.borderThin
                            Rectangle {
                                objectName: "progressFill"
                                height: parent.height
                                width: row.dl !== null ? parent.width * Models.fraction(row.dl.bytes, row.dl.total) : 0
                                color: Tokens.violet
                            }
                        }
                        HyleLabel {
                            objectName: "downloadText"
                            visible: row.dl !== null && !row.dl.running && row.dl.result !== ""
                            width: parent.width
                            font.pixelSize: Tokens.fontSmall
                            text: row.dl !== null ? ErrorText.downloadResultText(row.dl.result) : ""
                        }
                        HyleLabel {
                            objectName: "verifyText"
                            visible: row.check !== undefined
                            width: parent.width
                            font.pixelSize: Tokens.fontSmall
                            text: Models.verifyText(row.check)
                        }
                        Row {
                            spacing: Tokens.space
                            Button {
                                objectName: "downloadButton"
                                visible: modelData.state !== "verified" && !(row.dl !== null && row.dl.running)
                                enabled: page.hasNode && page.model.ready && modelData.fitOk
                                text: modelData.state === "partial" ? "Resume" : "Download"
                                onClicked: page.consentEntry = modelData
                            }
                            Button {
                                objectName: "cancelDownloadButton"
                                visible: row.dl !== null && row.dl.running
                                text: "Cancel"
                                onClicked: page.model.cancelDownload(modelData.id)
                            }
                            Button {
                                objectName: "verifyButton"
                                visible: modelData.state === "verified"
                                enabled: page.hasNode && page.model.ready && !(row.check !== undefined && row.check.running)
                                text: "Check on this phone"
                                onClicked: page.model.verifyModel(modelData.id)
                            }
                        }
                    }
                }
            }
        }
    }

    ConsentDialog {
        objectName: "consentDialog"
        anchors.fill: parent
        entry: page.consentEntry
        profile: page.hasNode ? page.model.profile : null
        onAccepted: {
            var e = page.consentEntry
            page.consentEntry = null
            page.model.startDownload(e.id, e.bytes, e.sha256)
        }
        onDeclined: page.consentEntry = null
    }
}
