import QtQuick 2.12
import QtTest 1.2
import "../../qml"
import "../../qml/tokens"
import "../../assets/fonts"

// The Hyle font and the three S1 pages (Models, Bench, About). Every FontLoader must reach Ready, each page must show its title and
// text through the token seam, and each page is grabbed to a PNG (written to the working directory as ut-page-<Name>.png; the
// ubuntu-touch-app workflow uploads them as ut-pages-UNSIGNED-not-for-release). No node, no plugin and no network is involved.
// Where this ran is stated by the workflow log; the local container has no Qt, so this file is CI-only evidence (E2).
TestCase {
    name: "HylePages"
    id: tc
    width: 400
    height: 700
    visible: true
    when: windowShown

    readonly property string family: "Hyle Grotesk Classic"

    function child(item, name) {
        if (item.objectName === name)
            return item
        var kids = item.children
        for (var i = 0; i < kids.length; i++) {
            var f = child(kids[i], name)
            if (f)
                return f
        }
        return null
    }

    function page(file) {
        var p = Qt.createComponent("../../qml/" + file).createObject(tc, { model: null, width: 400, height: 600 })
        verify(p, file + " did not load")
        return p
    }

    function shot(p, name) {
        wait(50)
        var img = grabImage(p)
        verify(img, name + ": no image grabbed")
        var ok = img.save("ut-page-" + name + ".png")
        console.log("ut-page-" + name + ".png saved: " + ok)
    }

    function test_fontLoadersReady() {
        var weights = ["light", "regular", "medium", "bold"]
        for (var i = 0; i < weights.length; i++) {
            var loader = HyleFonts[weights[i]]
            tryVerify(function () { return loader.status === FontLoader.Ready }, 5000, weights[i] + " did not reach FontLoader.Ready")
            console.log("FontLoader " + weights[i] + ": status " + loader.status + ", name '" + loader.name + "'")
            verify(loader.name.indexOf(family) === 0, weights[i] + " reports name '" + loader.name + "', expected one starting with '" + family + "'")
        }
        // Regular and Bold carry the family in both name tables, so they report it exactly (ERRATA ERR-UT-FONT-3).
        compare(HyleFonts.regular.name, family)
        compare(HyleFonts.bold.name, family)
        verify(HyleFonts.ready)
        verify(Tokens.fontsReady)
        compare(Tokens.fontFamily, family)
        for (var j = 0; j < weights.length; j++)
            compare(Tokens.fontFamilyFor(weights[j]), HyleFonts[weights[j]].name)
    }

    function test_modelsPage() {
        var p = page("ModelsPage.qml")
        compare(child(p, "pageTitle").text, "Models")
        // S2: with no node behind it (this test has none) the page says so; with a node it lists the models (tst_Models.qml)
        compare(child(p, "pageText").text, "No node is connected to this page")
        compare(child(p, "pageText").font.family, Tokens.fontFamilyFor("regular"))
        shot(p, "Models")
        p.destroy()
    }

    function test_benchPage() {
        var p = page("BenchPage.qml")
        compare(child(p, "pageTitle").text, "Bench")
        compare(child(p, "pageText").text, "The benchmark arrives in step 4")
        shot(p, "Bench")
        p.destroy()
    }

    function test_aboutPage() {
        var p = page("AboutPage.qml")
        compare(child(p, "pageTitle").text, "About")
        verify(child(p, "versionText").text.indexOf("0.0.1") >= 0, "app version")
        verify(child(p, "hyleText").text.indexOf("f2d9d47") >= 0, "Hyle commit")
        var weights = ["light", "regular", "medium", "bold"]
        for (var i = 0; i < weights.length; i++) {
            var s = child(p, "specimen-" + weights[i])
            verify(s, "specimen-" + weights[i] + " missing")
            verify(s.text.indexOf("Hyle Grotesk Classic") === 0, "specimen text")
            compare(s.font.family, Tokens.fontFamilyFor(weights[i]))
        }
        compare(child(p, "specimen-light").font.weight, Font.Light)
        compare(child(p, "specimen-medium").font.weight, Font.Medium)
        compare(child(p, "specimen-bold").font.weight, Font.Bold)
        verify(child(p, "licenceNote").text.indexOf("licensed under the SIL Open Font License, Version 1.1") >= 0, "licence note")
        compare(child(p, "licenceName").text, "SIL Open Font License 1.1")
        shot(p, "About")
        p.destroy()
    }

    // Plain text everywhere (the same law as tst_Text.qml): the Hyle label never renders markup.
    function test_plainText() {
        var p = page("AboutPage.qml")
        var names = ["pageTitle", "versionText", "hyleText", "specimen-light", "licenceNote", "licenceName"]
        for (var i = 0; i < names.length; i++)
            compare(child(p, names[i]).textFormat, Text.PlainText, names[i])
        p.destroy()
    }
}
