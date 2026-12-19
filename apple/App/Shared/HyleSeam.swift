import SwiftUI

/// The token-contract seam: the only place views get colours, fonts and spacing from.
/// Every colour is a Hyle token. Red and green never carry meaning (the owner is colourblind),
/// so no signal, success, danger or native-provenance token is used here.
/// The two accents that carry meaning (violet and cyan) are used only by the provenance badge.
enum HyleSeam {
    // MARK: colour roles. The unit tests walk `usedTokens`.
    static var usedTokens: [(name: String, value: HyleRGBA)] {
        [
            ("colorBackgroundField", HyleTokens.Color.colorBackgroundField),
            ("colorBackgroundSurface", HyleTokens.Color.colorBackgroundSurface),
            ("colorTextPrimary", HyleTokens.Color.colorTextPrimary),
            ("colorTextSecondary", HyleTokens.Color.colorTextSecondary),
            ("colorBorderHairline", HyleTokens.Color.colorBorderHairline),
            ("colorBorderStrong", HyleTokens.Color.colorBorderStrong),
        ]
    }

    static var background: Color { HyleTokens.Color.colorBackgroundField.swiftUIColor }
    static var surface: Color { HyleTokens.Color.colorBackgroundSurface.swiftUIColor }
    static var textPrimary: Color { HyleTokens.Color.colorTextPrimary.swiftUIColor }
    static var textSecondary: Color { HyleTokens.Color.colorTextSecondary.swiftUIColor }
    static var hairline: Color { HyleTokens.Color.colorBorderHairline.swiftUIColor }
    static var hairlineStrong: Color { HyleTokens.Color.colorBorderStrong.swiftUIColor }

    // MARK: spacing and radius
    static var space1: CGFloat { HyleTokens.Size.spacing1 }
    static var space2: CGFloat { HyleTokens.Size.spacing2 }
    static var space3: CGFloat { HyleTokens.Size.spacing3 }
    static var space4: CGFloat { HyleTokens.Size.spacing4 }
    static var radius: CGFloat { HyleTokens.Size.radiusMd }

    // MARK: type
    enum Role {
        case title, body, label, small

        var size: CGFloat {
            switch self {
            case .title: return HyleTokens.Size.fontSizeXl
            case .body: return HyleTokens.Size.fontSizeSm
            case .label: return HyleTokens.Size.fontSizeXs
            case .small: return HyleTokens.Size.fontSizeLabel
            }
        }

        var weight: HyleWeight {
            switch self {
            case .title: return .medium
            case .body: return .regular
            case .label: return .medium
            case .small: return .light
            }
        }

        var style: Font.TextStyle {
            switch self {
            case .title: return .title3
            case .body: return .body
            case .label: return .caption
            case .small: return .caption2
            }
        }
    }

    static func font(_ role: Role) -> Font {
        font(role.weight, size: role.size, relativeTo: role.style)
    }

    static func font(_ weight: HyleWeight, size: CGFloat, relativeTo style: Font.TextStyle = .body) -> Font {
        Font.custom(weight.postScriptName, size: size, relativeTo: style)
    }
}
