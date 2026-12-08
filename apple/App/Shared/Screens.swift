import SwiftUI

/// The six iPhone and iPad screens. The watch shows a subset (see Watch/).
enum AppScreen: String, CaseIterable, Identifiable {
    case status, models, devices, bench, ledger, about

    var id: String { rawValue }

    var title: String {
        switch self {
        case .status: return "Status"
        case .models: return "Models"
        case .devices: return "Devices"
        case .bench: return "Bench"
        case .ledger: return "Ledger"
        case .about: return "About"
        }
    }

    var symbolName: String {
        switch self {
        case .status: return "gauge"
        case .models: return "shippingbox"
        case .devices: return "iphone"
        case .bench: return "stopwatch"
        case .ledger: return "list.bullet.rectangle"
        case .about: return "info.circle"
        }
    }

    /// One line of real step-1 content that the UI tests assert on after navigating here.
    var marker: String {
        switch self {
        case .status: return "No local engine yet"
        case .models: return "One-click models arrive in step 2"
        case .devices: return "Pairing and the mesh arrive in step 3"
        case .bench: return "The benchmark arrives in step 4"
        case .ledger: return "This app makes no network connections in step 1, so the ledger is empty"
        case .about: return "Hyle commit f2d9d47"
        }
    }

    @MainActor @ViewBuilder
    var view: some View {
        switch self {
        case .status: StatusView()
        case .models: ModelsView()
        case .devices: DevicesView()
        case .bench: BenchView()
        case .ledger: LedgerView()
        case .about: AboutView()
        }
    }
}

/// Common page chrome: Hyle background, scrolling column, navigation title.
struct ScreenScaffold<Content: View>: View {
    let title: String
    let content: Content

    init(title: String, @ViewBuilder content: () -> Content) {
        self.title = title
        self.content = content()
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: HyleSeam.space3) {
                content
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(HyleSeam.space4)
        }
        .background(HyleSeam.background)
        .navigationTitle(title)
    }
}

struct BodyText: View {
    let text: String

    init(_ text: String) {
        self.text = text
    }

    var body: some View {
        Text(text)
            .font(HyleSeam.font(.body))
            .foregroundStyle(HyleSeam.textPrimary)
            .fixedSize(horizontal: false, vertical: true)
    }
}

struct SecondaryText: View {
    let text: String

    init(_ text: String) {
        self.text = text
    }

    var body: some View {
        Text(text)
            .font(HyleSeam.font(.label))
            .foregroundStyle(HyleSeam.textSecondary)
            .fixedSize(horizontal: false, vertical: true)
    }
}

enum AppInfo {
    static var version: String {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "unknown"
    }

    static var build: String {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "unknown"
    }
}

struct StatusView: View {
    var body: some View {
        ScreenScaffold(title: AppScreen.status.title) {
            BodyText("This device")
            ProvenanceBadge(kind: .local)
            BodyText(AppScreen.status.marker)
            BodyText("No network connections in step 1")
            SecondaryText("Version \(AppInfo.version) (build \(AppInfo.build))")
        }
    }
}

struct ModelsView: View {
    var body: some View {
        ScreenScaffold(title: AppScreen.models.title) {
            BodyText(AppScreen.models.marker)
        }
    }
}

struct DevicesView: View {
    var body: some View {
        ScreenScaffold(title: AppScreen.devices.title) {
            BodyText(AppScreen.devices.marker)
            SecondaryText("Badge legend")
            BadgeLegend()
        }
    }
}

struct BadgeLegend: View {
    private func meaning(_ kind: ProvenanceKind) -> String {
        switch kind {
        case .local: return "ran on the device you are holding"
        case .peer: return "ran on another of your own devices"
        case .cloud: return "ran at a provider you configured"
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: HyleSeam.space3) {
            ForEach(ProvenanceKind.allCases, id: \.self) { kind in
                HStack(alignment: .center, spacing: HyleSeam.space3) {
                    ProvenanceBadge(kind: kind)
                    SecondaryText(meaning(kind))
                }
            }
        }
    }
}

struct BenchView: View {
    var body: some View {
        ScreenScaffold(title: AppScreen.bench.title) {
            BodyText(AppScreen.bench.marker)
        }
    }
}

struct LedgerView: View {
    var body: some View {
        ScreenScaffold(title: AppScreen.ledger.title) {
            BodyText(AppScreen.ledger.marker)
        }
    }
}

struct AboutView: View {
    private var licenseNote: String {
        guard let url = Bundle.main.url(forResource: "LICENSE-NOTE", withExtension: "txt"),
              let text = try? String(contentsOf: url, encoding: .utf8) else {
            return "LICENSE-NOTE.txt not found in the app bundle"
        }
        return text
    }

    var body: some View {
        ScreenScaffold(title: AppScreen.about.title) {
            BodyText("asystemofmodels step 1")
            SecondaryText("Version \(AppInfo.version) (build \(AppInfo.build))")
            BodyText(AppScreen.about.marker)
            BodyText(HyleFonts.familyName)
            ForEach(HyleWeight.allCases, id: \.self) { weight in
                if HyleFonts.isLoaded(weight) {
                    Text("\(weight.label): The quick brown fox jumps over the lazy dog")
                        .font(HyleSeam.font(weight, size: HyleTokens.Size.fontSizeMd))
                        .foregroundStyle(HyleSeam.textPrimary)
                        .fixedSize(horizontal: false, vertical: true)
                } else {
                    BodyText("\(weight.label): font not loaded")
                }
            }
            BodyText("SIL Open Font License 1.1")
            SecondaryText(licenseNote)
        }
    }
}
