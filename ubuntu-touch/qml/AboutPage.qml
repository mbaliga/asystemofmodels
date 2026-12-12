import QtQuick 2.12
import "tokens"

// About: the app version, the Hyle commit the tokens and the font come from, the font licence, and one specimen line per weight.
// The licence text below must equal assets/fonts/hyle/LICENSE-NOTE.txt and the version must equal manifest.json.in
// (tools/check_fonts.py compares both).
Item {
    id: page

    property var model
    readonly property string appVersion: "0.0.1"
    readonly property string hyleCommit: "f2d9d47"
    readonly property string licenceName: "SIL Open Font License 1.1"
    readonly property string licenceNote: "Hyle Grotesk Classic is licensed under the SIL Open Font License, Version 1.1. " +
        "It is built on Space Grotesk with Archivo letterforms substituted. It is a derivative work, not an original design, " +
        "so it is not eligible for the Google Fonts catalog. It is free to use, modify, and redistribute under the OFL."

    Column {
        anchors { fill: parent; margins: Tokens.space }
        spacing: Tokens.space

        HyleLabel {
            objectName: "pageTitle"
            width: parent.width
            weightName: "bold"
            font.pixelSize: Tokens.fontTitle
            text: "About"
        }
        HyleLabel {
            objectName: "versionText"
            width: parent.width
            text: "asom for Ubuntu Touch, version " + page.appVersion
        }
        HyleLabel {
            objectName: "hyleText"
            width: parent.width
            color: Tokens.textMuted
            font.pixelSize: Tokens.fontSmall
            text: "Hyle Design System commit " + page.hyleCommit
        }
        Repeater {
            model: ["light", "regular", "medium", "bold"]
            delegate: HyleLabel {
                objectName: "specimen-" + modelData
                width: page.width - Tokens.spaceMd
                weightName: modelData
                text: "Hyle Grotesk Classic " + modelData + ": Sphinx of black quartz, judge my vow 0123456789"
            }
        }
        HyleLabel {
            objectName: "licenceNote"
            width: parent.width
            color: Tokens.textMuted
            font.pixelSize: Tokens.fontSmall
            text: page.licenceNote
        }
        HyleLabel {
            objectName: "licenceName"
            width: parent.width
            font.pixelSize: Tokens.fontSmall
            text: page.licenceName
        }
    }
}
