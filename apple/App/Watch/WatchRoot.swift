import SwiftUI

/// Status, Models, Devices, About. Reuses the shared screens where the content is identical.
struct WatchRoot: View {
    var body: some View {
        NavigationStack {
            List {
                NavigationLink("Status") { StatusView() }
                NavigationLink("Models") { WatchModelsView() }
                NavigationLink("Devices") { DevicesView() }
                NavigationLink("About") { AboutView() }
            }
            .navigationTitle("asom")
        }
    }
}

struct WatchModelsView: View {
    static let marker = "Watch models arrive in step 2"

    var body: some View {
        ScreenScaffold(title: "Models") {
            BodyText(WatchModelsView.marker)
        }
    }
}
