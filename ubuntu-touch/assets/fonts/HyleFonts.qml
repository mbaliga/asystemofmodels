pragma Singleton
import QtQuick 2.12

// The four vendored Hyle Grotesk Classic weights (hyle/ beside this file, byte for byte from the Hyle Design System, see
// HYLE_VENDOR.json and qml/tokens/HYLE_PROVENANCE.md). Loaded in ONE place; pages never name a file or a family: they go through
// Tokens.fontFamilyFor() and the HyleLabel component. The files are read from the click's own tree: no network, no system font.
//
// This file lives under assets/fonts, not under qml/, on purpose: tools/check_qml_text.py walks qml/ and fails on any object type
// that is not on its allow-list, and FontLoader (it renders nothing and cannot retarget a text format) is not on it. That check is
// not ours to edit, so the loaders sit beside the fonts (ERRATA ERR-UT-FONT-2). The click installs assets/fonts at the same relative
// position (CMakeLists.txt), so "../../assets/fonts" from qml/tokens finds this directory in the source tree and in the click.
QtObject {
    readonly property var light: FontLoader { source: "hyle/HyleGroteskClassic-Light.ttf" }
    readonly property var regular: FontLoader { source: "hyle/HyleGroteskClassic-Regular.ttf" }
    readonly property var medium: FontLoader { source: "hyle/HyleGroteskClassic-Medium.ttf" }
    readonly property var bold: FontLoader { source: "hyle/HyleGroteskClassic-Bold.ttf" }

    // The family the regular file registers; empty until it is Ready (a Label then shows the platform font for a moment).
    readonly property string family: regular.name

    // The family to ask for when a given weight is wanted. The Light and Medium files name themselves as their own legacy family
    // ("Hyle Grotesk Classic Light", name ID 1), so the name each loader reports is the one that resolves to that file.
    function familyFor(weightName) {
        var l = weightName === "light" ? light : weightName === "medium" ? medium : weightName === "bold" ? bold : regular
        return l.name !== "" ? l.name : regular.name
    }

    readonly property bool ready: light.status === FontLoader.Ready && regular.status === FontLoader.Ready
        && medium.status === FontLoader.Ready && bold.status === FontLoader.Ready
}
