import QtQuick 2.12
import Lomiri.Components 1.3
import "tokens"
import "js/Frames.js" as Frames

// Devices (S3). This phone is a BORROW-ONLY member of the owner's own mesh: it asks paired devices to answer, it lends nothing, it holds no
// cloud keys. Everything on this page is an owner act and every word comes from a frame of the node.
//
//   1. Networks: the owner says which network is trusted. Only Wi-Fi and Ethernet can be confirmed; cellular and anything else cannot.
//   2. Show code: opens the pairing window for two minutes. The phone listens ONLY now, on the confirmed network, and stops when the window
//      ends. The other device scans the QR; its own screen shows a short code; the owner TYPES that code here (it is never shown here).
//   3. Devices: the two boxes (Borrow, Status), suspend, restore, revoke, forget, and an address typed by hand. A paired device's name is
//      what it says about itself and is shown as such.
//
// Shapes carry the meaning beside colour (Invariant 6): a triangle for a peer, a filled circle for confirmed, an open circle for not.
Item {
    id: page

    property var model
    readonly property bool hasNode: page.model !== null && page.model !== undefined
    readonly property var peers: page.hasNode ? page.model.peers : []
    readonly property var nets: page.hasNode ? page.model.net : []

    Component.onCompleted: {
        if (page.hasNode)
            page.model.loadDevices()
    }
    Component.onDestruction: {
        if (page.hasNode)
            page.model.send(Frames.peers(false))
    }

    function stateText(s) {
        if (s === "WINDOW_OPEN") return "waiting for the other device to scan the code"
        if (s === "DIALING" || s === "AWAIT_PEER") return "the other device is connecting"
        if (s === "AWAIT_TYPED_CODE") return "type the code shown on the OTHER device"
        if (s === "DONE") return "paired"
        if (s === "ABORTED") return "stopped: nothing was paired"
        if (s === "CLOSED") return "the pairing window is closed and nothing is listening"
        return s
    }

    function resultText(r) {
        if (r === "ok") return "done"
        if (r === "KIND_NOT_CONFIRMABLE") return "refused: only Wi-Fi and Ethernet can be trusted for pairing"
        if (r === "NO_CONFIRMED_NETWORK") return "confirm a network first"
        if (r === "NOT_FOCUSED") return "refused: the app is not in front"
        if (r === "NO_ADDRESS_TO_BIND") return "refused: that network has no address to listen on"
        if (r === "NO_WINDOW") return "no pairing window is open"
        if (r === "NO_SUCH_PEER") return "that device is not paired"
        return "refused: " + r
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
                text: "Devices"
            }
            // Amendment 3, in plain words
            HyleLabel {
                objectName: "amendmentText"
                width: parent.width
                text: "Only your own devices. This phone shares a short status (idle or busy, a battery band) with devices you paired, and nothing else on its own. " +
                      "What you type and what comes back travels only inside a request you start, and only to a device you ticked Borrow for. " +
                      "This phone opens its door only while the pairing window below is open. It holds no keys and lends nothing."
            }
            HyleLabel {
                objectName: "keyNotice"
                width: parent.width
                font.pixelSize: Tokens.fontSmall
                color: Tokens.textMuted
                text: "This phone's identity key is a file in this app's private folder. It is protected only by your phone's disk encryption (fscrypt), if you turned that on."
            }

            // ---------------------------------------------------------------- 1. networks
            HyleLabel {
                width: parent.width
                weightName: "medium"
                text: "1. Trusted network"
            }
            HyleLabel {
                objectName: "networkHelp"
                width: parent.width
                font.pixelSize: Tokens.fontSmall
                color: Tokens.textMuted
                visible: page.nets.length > 0
                text: "Confirm the network you are on now if it is your own Wi-Fi or Ethernet. Cellular and other networks cannot be confirmed."
            }
            HyleLabel {
                objectName: "networkNone"
                width: parent.width
                visible: page.nets.length === 0
                text: "No network was found. Connect to your Wi-Fi."
            }
            Repeater {
                model: page.nets
                delegate: Column {
                    width: column.width
                    spacing: Tokens.spaceXs
                    Row {
                        spacing: Tokens.space
                        Glyph {
                            id: netShape
                            anchors.verticalCenter: parent.verticalCenter
                            shape: modelData.confirmed ? Tokens.shapeActive : Tokens.shapeIdle
                            color: modelData.confirmed ? Tokens.violet : Tokens.textMuted
                        }
                        HyleLabel {
                            objectName: "netLabel-" + modelData.id
                            anchors.verticalCenter: parent.verticalCenter
                            width: column.width - netShape.width - Tokens.space
                            text: modelData.name + " · " + modelData.kind + (modelData.addresses.length > 0 ? " · " + modelData.addresses[0] : "") + " · " + (modelData.confirmed ? "trusted" : "not trusted")
                        }
                    }
                    Button {
                        objectName: "netConfirm-" + modelData.id
                        text: modelData.confirmed ? "Stop trusting" : "Trust this network"
                        enabled: page.hasNode && page.model.ready && (modelData.confirmed || modelData.kind === "wifi" || modelData.kind === "ethernet")
                        onClicked: page.model.confirmNetwork(modelData.id, !modelData.confirmed)
                    }
                }
            }

            // ---------------------------------------------------------------- 2. pairing window
            HyleLabel {
                width: parent.width
                weightName: "medium"
                text: "2. Pair a device"
            }
            Button {
                objectName: "showCode"
                text: "Show code"
                enabled: page.hasNode && page.model.ready && page.model.hasConfirmedNetwork && !page.model.windowOpen
                onClicked: page.model.openPairingWindow()
            }
            HyleLabel {
                objectName: "showCodeHelp"
                width: parent.width
                font.pixelSize: Tokens.fontSmall
                color: Tokens.textMuted
                text: page.hasNode && page.model.hasConfirmedNetwork
                      ? "Opens a two minute window. Scan the code with your other device (asom on desktop: asom pair join)."
                      : "Trust a network first."
            }
            Column {
                objectName: "windowBox"
                visible: page.hasNode && page.model.windowOpen
                width: parent.width
                spacing: Tokens.space

                QrView {
                    objectName: "qrCode"
                    width: parent.width
                    height: width
                    png: page.hasNode && page.model.pairWindow !== null ? page.model.pairWindow.png : ""
                }
                Row {
                    spacing: Tokens.space
                    Glyph {
                        anchors.verticalCenter: parent.verticalCenter
                        shape: Tokens.shapeActive
                        color: Tokens.violet
                    }
                    HyleLabel {
                        objectName: "windowCountdown"
                        anchors.verticalCenter: parent.verticalCenter
                        width: implicitWidth
                        wrapMode: Text.NoWrap
                        weightName: "medium"
                        text: "LISTENING · closes in " + (page.hasNode ? page.model.windowSecondsLeft : 0) + " s"
                    }
                }
                HyleLabel {
                    objectName: "pairStateText"
                    width: parent.width
                    text: page.hasNode ? page.stateText(page.model.pairState.state) : ""
                }
                TextField {
                    id: sasField
                    objectName: "sasField"
                    width: parent.width
                    placeholderText: "the code from the other device"
                }
                Row {
                    spacing: Tokens.space
                    Button {
                        objectName: "sasSubmit"
                        text: "Check code"
                        enabled: page.hasNode && sasField.text !== ""
                        onClicked: {
                            page.model.typeCode(sasField.text)
                            sasField.text = ""
                        }
                    }
                    Button {
                        objectName: "windowClose"
                        text: "Close window"
                        onClicked: page.model.closePairingWindow()
                    }
                }
            }
            HyleLabel {
                objectName: "pairClosedText"
                visible: page.hasNode && !page.model.windowOpen && page.model.pairWindow !== null
                width: parent.width
                text: page.hasNode ? page.stateText(page.model.pairState.state) + (page.model.pairState.detail !== "" ? " (" + page.model.pairState.detail + ")" : "") : ""
            }
            HyleLabel {
                objectName: "meshResultText"
                visible: page.hasNode && page.model.meshResult.what !== ""
                width: parent.width
                font.pixelSize: Tokens.fontSmall
                color: Tokens.textMuted
                text: page.hasNode ? page.model.meshResult.what + ": " + page.resultText(page.model.meshResult.code) : ""
            }

            // ---------------------------------------------------------------- 3. devices
            HyleLabel {
                width: parent.width
                weightName: "medium"
                text: "3. Your devices"
            }
            HyleLabel {
                objectName: "peersEmpty"
                visible: page.peers.length === 0
                width: parent.width
                text: "No device is paired. Pair a laptop, a desktop or a phone of yours to borrow its models."
            }
            Repeater {
                model: page.peers
                delegate: Column {
                    id: peerBox
                    width: column.width
                    spacing: Tokens.spaceXs
                    readonly property string tag: modelData.peer

                    Row {
                        spacing: Tokens.space
                        Glyph {
                            id: peerShape
                            anchors.verticalCenter: parent.verticalCenter
                            shape: Tokens.shapePeer
                            color: Tokens.cyan
                        }
                        HyleLabel {
                            objectName: "peerLabel-" + peerBox.tag
                            anchors.verticalCenter: parent.verticalCenter
                            width: peerBox.width - peerShape.width - Tokens.space
                            weightName: "medium"
                            text: "PEER · " + modelData.alias + " (self-reported) · " + modelData.status
                        }
                    }
                    Row {
                        spacing: Tokens.space
                        Button {
                            objectName: "borrow-" + peerBox.tag
                            text: "Borrow: " + (modelData.borrow ? "on" : "off")
                            onClicked: page.model.grant(peerBox.tag, !modelData.borrow, modelData.state)
                        }
                        Button {
                            objectName: "status-" + peerBox.tag
                            text: "Status: " + (modelData.state ? "on" : "off")
                            onClicked: page.model.grant(peerBox.tag, modelData.borrow, !modelData.state)
                        }
                    }
                    Row {
                        spacing: Tokens.space
                        Button {
                            objectName: "suspend-" + peerBox.tag
                            text: modelData.status === "suspended" ? "Restore" : "Suspend"
                            onClicked: page.model.peerOp(peerBox.tag, modelData.status === "suspended" ? "restore" : "suspend")
                        }
                        Button {
                            objectName: "revoke-" + peerBox.tag
                            text: "Revoke"
                            onClicked: page.model.peerOp(peerBox.tag, "revoke")
                        }
                        Button {
                            objectName: "forget-" + peerBox.tag
                            text: "Forget"
                            onClicked: page.model.peerOp(peerBox.tag, "forget")
                        }
                    }
                    Row {
                        spacing: Tokens.space
                        TextField {
                            id: addrField
                            objectName: "endpointAddr-" + peerBox.tag
                            width: peerBox.width - portField.width - addButton.width - Tokens.space - Tokens.space
                            placeholderText: "address, like 192.168.1.20"
                        }
                        TextField {
                            id: portField
                            objectName: "endpointPort-" + peerBox.tag
                            width: Tokens.spaceLg + Tokens.controlLg
                            text: "11436"
                        }
                        Button {
                            id: addButton
                            objectName: "endpointAdd-" + peerBox.tag
                            text: "Use"
                            enabled: addrField.text !== "" && parseInt(portField.text) > 0
                            onClicked: page.model.addEndpoint(peerBox.tag, addrField.text, parseInt(portField.text))
                        }
                    }
                }
            }
            HyleLabel {
                width: parent.width
                font.pixelSize: Tokens.fontSmall
                color: Tokens.textMuted
                text: "Overlay networks are installed by you, outside asom. Without one this phone reaches only devices on the same Wi-Fi or Ethernet."
            }
        }
    }
}
