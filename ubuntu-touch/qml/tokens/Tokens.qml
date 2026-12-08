pragma Singleton
import QtQuick 2.12
import "../../assets/fonts"

// The token-contract seam (Invariants 6 and 7). Every colour and size the UI uses is defined here and nowhere else: a page that
// needs a colour or a size names a token, so the design system can replace the vendored HyleTokens.qml without touching a page.
// Every value below is a reference to HyleTokens (the vendored Hyle Design System); no colour or number is written here, except
// the desktop window size, a seam-local multiple of Hyle spacing.16 (6 x 10) because Hyle has no window token.
//
// Invariant 6: red and green never carry meaning (the owner is colour-blind). The semantic pair is violet / cyan, and every use
// of it comes with a shape and a label, so colour is never the only signal. tools/check_tokens.py fails the build on any colour
// literal outside the vendored file, on a binding to a red or green Hyle token, and on any hue in the red or green zones.
QtObject {
    // the semantic pair: Hyle accent.violet and provenance.cloud
    readonly property color violet: HyleTokens.colorPaletteAccentViolet
    readonly property color cyan: HyleTokens.colorProvenanceCloud

    // neutrals: Hyle field, surface, border and text roles
    readonly property color background: HyleTokens.colorBackgroundField
    readonly property color surface: HyleTokens.colorBackgroundSurface
    readonly property color outline: HyleTokens.colorBorderStrong
    readonly property color focus: HyleTokens.colorBorderFocus
    readonly property color text: HyleTokens.colorTextPrimary
    readonly property color textMuted: HyleTokens.colorTextSecondary

    // shapes are the second signal: each meaning has one shape and one label
    readonly property string shapeThisDevice: "diamond"
    readonly property string shapePeer: "triangle"
    readonly property string shapeIdle: "circle-open"
    readonly property string shapeActive: "circle-filled"
    readonly property string shapeInterrupted: "square"
    readonly property string shapeNone: "circle-open"

    readonly property string labelThisDevice: "this device"
    readonly property string labelPeer: "peer"

    // one grid unit in pixels; Main.qml sets it from Lomiri's units.gu(1) when the UI toolkit is present. Hyle's spacing2 (8 logical
    // px) is one grid unit, so scale is 1 at the default and follows the device's density otherwise. This is the only place Hyle's
    // logical pixels are converted to Lomiri's.
    property real gu: HyleTokens.spacing2
    readonly property real scale: gu / HyleTokens.spacing2

    // spacing
    readonly property real spaceXs: HyleTokens.spacing1 * scale
    readonly property real space: HyleTokens.spacing2 * scale
    readonly property real spaceMd: HyleTokens.spacing4 * scale
    readonly property real spaceLg: HyleTokens.spacing6 * scale

    // radius, borders, control sizes
    readonly property real radiusSm: HyleTokens.radiusSm * scale
    readonly property real radius: HyleTokens.radiusMd * scale
    readonly property real radiusLg: HyleTokens.radiusLg * scale
    readonly property real borderThin: HyleTokens.sizeBorderThin * scale
    readonly property real borderThick: HyleTokens.sizeBorderThick * scale
    readonly property real controlSm: HyleTokens.sizeControlSm * scale
    readonly property real controlMd: HyleTokens.sizeControlMd * scale
    readonly property real controlLg: HyleTokens.sizeControlLg * scale
    readonly property real glyphSize: HyleTokens.spacing4 * scale
    readonly property real glyphStroke: HyleTokens.sizeBorderThick / HyleTokens.spacing4
    readonly property real windowWidth: HyleTokens.spacing16 * 6 * scale
    readonly property real windowHeight: HyleTokens.spacing16 * 10 * scale

    // typography: the vendored Hyle Grotesk Classic (assets/fonts, loaded once by HyleFonts.qml). Pages never set a family or a weight
    // themselves; they use HyleLabel (this directory), which asks for fontFamilyFor(weight). Weight names: light, regular, medium, bold.
    readonly property string fontFamily: HyleFonts.family
    readonly property bool fontsReady: HyleFonts.ready
    function fontFamilyFor(weightName) { return HyleFonts.familyFor(weightName) }

    // type scale (Hyle fontSize tokens)
    readonly property real fontSmall: HyleTokens.fontSizeXs * scale
    readonly property real fontBody: HyleTokens.fontSizeMd * scale
    readonly property real fontTitle: HyleTokens.fontSizeXl * scale

    // motion (Hyle durations, milliseconds)
    readonly property int durationInstant: HyleTokens.durationInstant
    readonly property int durationCalm: HyleTokens.durationCalm
    readonly property int durationPane: HyleTokens.durationPane
}
