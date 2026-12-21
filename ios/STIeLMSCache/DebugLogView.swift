import SwiftUI
import UIKit

/// Monospaced debug log sheet with Share and Save.
struct DebugLogView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var showShare = false
    @State private var alertMessage = ""
    @State private var showAlert = false

    var body: some View {
        NavigationView {
            ScrollView {
                Text(text)
                    .font(.system(.caption, design: .monospaced))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
                    .textSelection(.enabled)
            }
            .navigationTitle("Debug log")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    Button("Share") { showShare = true }
                    Button("Save") { save() }
                }
            }
            .sheet(isPresented: $showShare) {
                ShareSheet(items: [text])
            }
            .alert(isPresented: $showAlert) {
                Alert(title: Text("Debug log"),
                      message: Text(alertMessage),
                      dismissButton: .default(Text("OK")))
            }
            .onAppear { text = DebugLog.report() }
        }
        .navigationViewStyle(.stack)
    }

    private func save() {
        guard let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else {
            alertMessage = "No storage available"
            showAlert = true
            return
        }
        let file = documents.appendingPathComponent("debug-log.txt")
        do {
            try text.write(to: file, atomically: true, encoding: .utf8)
            alertMessage = "Saved: \(file.path)"
        } catch {
            alertMessage = "Save failed: \(error.localizedDescription)"
        }
        showAlert = true
    }
}

/// UIActivityViewController wrapper for the Share button.
struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}
