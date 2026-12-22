import QtQuick 2.12
import "tokens"

// Bench: the benchmark is step 4 of the program; this page says so and nothing more.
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
            text: "Bench"
        }
        HyleLabel {
            objectName: "pageText"
            width: parent.width
            text: "The benchmark arrives in step 4"
        }
    }
}
