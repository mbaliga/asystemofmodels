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

/// Four tabs plus "More" (Try, Ledger, About): five items fit a tab bar without the system overflow list.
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
            ForEach([AppScreen.tryIt, AppScreen.ledger, AppScreen.about]) { screen in
                NavigationLink(screen.title) { screen.view }
            }
        }
        .navigationTitle("More")
    }
}

struct RegularRoot: View {
    @State private var selection: AppScreen? = .status
    @State private var columns: NavigationSplitViewVisibility = .all
    // An explicit path for the detail stack (the documented split-view pattern): value links such as the Models rows
    // push onto it, and a sidebar change starts the new screen at its root. Without it the iPad detail column did not
    // push the model detail (CI 2026-12-10).
    @State private var path = NavigationPath()

    var body: some View {
        NavigationSplitView(columnVisibility: $columns) {
            List(AppScreen.allCases, selection: $selection) { screen in
                Label(screen.title, systemImage: screen.symbolName)
                    .tag(screen)
            }
            .navigationTitle("asom")
        } detail: {
            NavigationStack(path: $path) {
                (selection ?? .status).view
            }
        }
        .onChange(of: selection) { path = NavigationPath() }
        .navigationSplitViewStyle(.balanced)
    }
}
