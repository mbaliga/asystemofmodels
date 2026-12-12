import QtQuick 2.12
import Lomiri.Components 1.3

// The one text item the Hyle-font pages use: plain text only (the same law as every other Label, tools/check_qml_text.py), Hyle's
// family for the weight asked for, token colours and sizes. weightName is one of light, regular, medium, bold.
Label {
    id: label

    property string weightName: "regular"

    textFormat: Text.PlainText
    wrapMode: Text.WordWrap
    color: Tokens.text
    font.pixelSize: Tokens.fontBody
    font.family: Tokens.fontFamilyFor(label.weightName)
    font.weight: label.weightName === "light" ? Font.Light : label.weightName === "medium" ? Font.Medium : label.weightName === "bold" ? Font.Bold : Font.Normal
}
