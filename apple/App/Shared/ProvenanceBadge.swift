import SwiftUI

/// Where a result came from. Meaning is always carried by glyph shape AND text label;
/// colour (violet for sovereign kinds, cyan for cloud) is a redundant third channel.
enum ProvenanceKind: CaseIterable {
    case local, peer, cloud

    /// Spec names: LOCAL, PEER, CLOUD.
    var code: String {
        switch self {
        case .local: return "LOCAL"
        case .peer: return "PEER"
        case .cloud: return "CLOUD"
        }
    }

    /// The visible text label and the accessibility label.
    var label: String {
        switch self {
        case .local: return "this device"
        case .peer: return "peer"
        case .cloud: return "cloud"
        }
    }

    /// SF Symbol: circle, diamond, square.
    var symbolName: String {
        switch self {
        case .local: return "circle.fill"
        case .peer: return "diamond.fill"
        case .cloud: return "square.fill"
        }
    }

    var identifier: String {
        "badge." + code.lowercased()
    }
}

struct ProvenanceBadge: View {
    let kind: ProvenanceKind

    private var tint: Color {
        switch kind {
        case .local, .peer:
            return HyleTokens.Color.colorPaletteAccentViolet.swiftUIColor
        case .cloud:
            return HyleTokens.Color.colorPaletteProvenanceCloud.swiftUIColor
        }
    }

    var body: some View {
        HStack(spacing: HyleSeam.space2) {
            Image(systemName: kind.symbolName)
                .foregroundStyle(tint)
                .accessibilityHidden(true)
            Text(kind.label)
                .font(HyleSeam.font(.label))
                .foregroundStyle(HyleSeam.textPrimary)
        }
        .padding(.horizontal, HyleSeam.space3)
        .padding(.vertical, HyleSeam.space1)
        .overlay(
            RoundedRectangle(cornerRadius: HyleSeam.radius)
                .stroke(tint, lineWidth: HyleTokens.Size.sizeBorderThin)
        )
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(kind.label)
        .accessibilityIdentifier(kind.identifier)
    }
}
