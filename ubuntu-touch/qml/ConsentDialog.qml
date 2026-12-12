import QtQuick 2.12
import Lomiri.Components 1.3
import "tokens"
import "js/Models.js" as Models

// The consent screen of a model download (S2): everything the owner is told BEFORE a single byte moves. Accepting sends the exact
// bytes and checksum shown here to the node, which refuses the download if they are not the ones it would fetch. The node does nothing
// on the network until this is accepted. Plain words; no colour carries a meaning.
Rectangle {
    id: dialog

    // a model entry of the node's `catalogue` frame, or null (the dialog is then hidden)
    property var entry: null
    property var profile: null
    signal accepted()
    signal declined()

    visible: entry !== null
    color: Tokens.surface
    border.color: Tokens.outline
    border.width: Tokens.borderThick

    Column {
        anchors { fill: parent; margins: Tokens.space }
        spacing: Tokens.space

        HyleLabel {
            objectName: "consentTitle"
            width: parent.width
            weightName: "bold"
            font.pixelSize: Tokens.fontTitle
            text: dialog.entry !== null ? "Download " + dialog.entry.id + "?" : ""
        }
        HyleLabel {
            objectName: "consentBytes"
            width: parent.width
            text: dialog.entry !== null ? "Size: " + Models.bytesText(dialog.entry.bytes) + " (" + dialog.entry.bytes + " bytes)" : ""
        }
        HyleLabel {
            objectName: "consentLicence"
            width: parent.width
            text: dialog.entry !== null ? "Licence: " + dialog.entry.licence + ". Publisher: " + dialog.entry.publisher + "." : ""
        }
        HyleLabel {
            objectName: "consentHosts"
            width: parent.width
            text: dialog.entry !== null ? "Contacts: " + Models.hostsText(dialog.entry) + ". Every request is written to your ledger before its answer is read." : ""
        }
        HyleLabel {
            objectName: "consentChecksum"
            width: parent.width
            text: dialog.entry !== null ? Models.checksumText(dialog.entry) + ". The file is deleted if it does not match." : ""
        }
        HyleLabel {
            objectName: "consentStorage"
            width: parent.width
            text: dialog.entry !== null && dialog.profile !== null ? "Free storage: " + Models.bytesText(dialog.profile.freeStorageBytes) + ". This download needs " + Models.bytesText(dialog.entry.bytes) + " and some margin." : ""
        }
        HyleLabel {
            objectName: "consentWifi"
            width: parent.width
            text: dialog.entry !== null ? "This is a large download (" + Models.bytesText(dialog.entry.bytes) + "): use Wi-Fi, not mobile data, if you can. It runs only while this app is open on screen." : ""
        }
        HyleLabel {
            objectName: "consentNothing"
            width: parent.width
            font.pixelSize: Tokens.fontSmall
            text: "Nothing else leaves this phone: no account, no analytics, no prompts."
        }
        Row {
            spacing: Tokens.space
            Button {
                objectName: "consentAccept"
                text: "Download"
                onClicked: dialog.accepted()
            }
            Button {
                objectName: "consentDecline"
                text: "Not now"
                onClicked: dialog.declined()
            }
        }
    }
}
