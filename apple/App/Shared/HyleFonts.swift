import Foundation
import CoreText

/// The four bundled weights of Hyle Grotesk Classic (family name "Hyle Grotesk Classic").
/// PostScript names come from `fc-scan` on the vendored TTFs.
enum HyleWeight: CaseIterable {
    case light, regular, medium, bold

    var postScriptName: String {
        switch self {
        case .light: return "HyleGroteskClassicLight"
        case .regular: return "HyleGroteskClassicRegular"
        case .medium: return "HyleGroteskClassicMedium"
        case .bold: return "HyleGroteskClassicBold"
        }
    }

    var fileBaseName: String {
        switch self {
        case .light: return "HyleGroteskClassic-Light"
        case .regular: return "HyleGroteskClassic-Regular"
        case .medium: return "HyleGroteskClassic-Medium"
        case .bold: return "HyleGroteskClassic-Bold"
        }
    }

    var label: String {
        switch self {
        case .light: return "Light"
        case .regular: return "Regular"
        case .medium: return "Medium"
        case .bold: return "Bold"
        }
    }
}

/// Runtime lookup of the bundled face. Never silent: the About screen shows "font not loaded"
/// for any weight that does not resolve.
enum HyleFonts {
    static let familyName = "Hyle Grotesk Classic"

    /// Belt and braces next to `UIAppFonts` in Info.plist (whether watchOS honours UIAppFonts
    /// is not something step 1 could verify). Registering an already-registered file fails
    /// harmlessly; the result is ignored on purpose and `isLoaded` is the truth.
    static func registerBundledFonts() {
        for weight in HyleWeight.allCases where !isLoaded(weight) {
            guard let url = Bundle.main.url(forResource: weight.fileBaseName, withExtension: "ttf") else {
                continue
            }
            var error: Unmanaged<CFError>?
            _ = CTFontManagerRegisterFontsForURL(url as CFURL, .process, &error)
        }
    }

    /// True when a font with exactly this PostScript name resolves (CTFontCreateWithName
    /// substitutes a system font for unknown names, so the returned name is compared).
    static func isLoaded(_ weight: HyleWeight) -> Bool {
        let font = CTFontCreateWithName(weight.postScriptName as CFString, 12, nil)
        let resolved = CTFontCopyPostScriptName(font) as String
        return resolved == weight.postScriptName
    }

    static var allLoaded: Bool {
        HyleWeight.allCases.allSatisfy { isLoaded($0) }
    }
}
