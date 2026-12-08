import SwiftUI

/// Compact width (iPhone, iPad split view): TabView. Regular width (iPad): NavigationSplitView.
struct RootView: View {
    @Environment(\.horizontalSizeClass) private var sizeClass

    var body: some View {
        if sizeClass == .regular {
            RegularRoot()
        } else {
            CompactRoot()
        }
    }
}

/// Four tabs plus "More" (Ledger, About): five items fit a tab bar without the system overflow list.
struct CompactRoot: View {
    static let tabScreens: [AppScreen] = [.status, .models, .devices, .bench]

    var body: some View {
        TabView {
            ForEach(CompactRoot.tabScreens) { screen in
                NavigationStack { screen.view }
                    .tabItem { Label(screen.title, systemImage: screen.symbolName) }
            }
            NavigationStack { MoreList() }
                .tabItem { Label("More", systemImage: "ellipsis.circle") }
        }
    }
}

struct MoreList: View {
    var body: some View {
        List {
            ForEach([AppScreen.ledger, AppScreen.about]) { screen in
                NavigationLink(screen.title) { screen.view }
            }
        }
        .navigationTitle("More")
    }
}

struct RegularRoot: View {
    @State private var selection: AppScreen? = .status

    var body: some View {
        NavigationSplitView {
            List(AppScreen.allCases, selection: $selection) { screen in
                Label(screen.title, systemImage: screen.symbolName)
                    .tag(screen)
            }
            .navigationTitle("asom")
        } detail: {
            NavigationStack {
                (selection ?? .status).view
            }
        }
    }
}
