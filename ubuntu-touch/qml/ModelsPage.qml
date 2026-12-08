import QtQuick 2.12
import "tokens"

// Models: the one-click catalogue is step 2 of the program; this page says so and nothing more.
Item {
    id: page

    property var model

    Column {
        anchors { fill: parent; margins: Tokens.space }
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
            text: "One-click models arrive in step 2"
        }
    }
}
