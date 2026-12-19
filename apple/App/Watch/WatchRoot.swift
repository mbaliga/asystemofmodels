import SwiftUI

/// Status, Models (consent and download), Try, Ledger, Devices, About. Reuses the shared screens where the content is identical.
struct WatchRoot: View {
    var body: some View {
        NavigationStack {
            List {
                NavigationLink("Status") { StatusView() }
                NavigationLink("Models") { ModelsView() }
                NavigationLink("Try") { TryView() }
                NavigationLink("Ledger") { LedgerView() }
                NavigationLink("Devices") { DevicesView() }
                NavigationLink("About") { AboutView() }
            }
            .navigationTitle("asom")
        }
    }
}
