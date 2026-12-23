import SwiftUI
import AppKit

/// Monospaced debug log sheet with Share and Save.
struct DebugLogView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                Text(text)
                    .font(.system(.caption, design: .monospaced))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
                    .textSelection(.enabled)
            }
            Divider()
            HStack {
                ShareButton(text: { text })
                    .fixedSize()
                Button("Save...") { save() }
                Spacer()
                Button("Close") { dismiss() }
                    .keyboardShortcut(.cancelAction)
            }
            .padding(10)
        }
        .frame(minWidth: 560, minHeight: 420)
        .onAppear { text = DebugLog.report() }
    }

    private func save() {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = "debug-log.txt"
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            try text.write(to: url, atomically: true, encoding: .utf8)
        } catch {
            let alert = NSAlert()
            alert.messageText = "Save failed"
            alert.informativeText = error.localizedDescription
            alert.alertStyle = .warning
            alert.runModal()
        }
    }
}

/// Share button backed by NSSharingServicePicker (ShareLink needs macOS 13).
struct ShareButton: NSViewRepresentable {
    let text: () -> String

    func makeCoordinator() -> Coordinator {
        Coordinator(text: text)
    }

    func makeNSView(context: Context) -> NSButton {
        let button = NSButton(title: "Share", target: context.coordinator,
                              action: #selector(Coordinator.share(_:)))
        button.bezelStyle = .rounded
        return button
    }

    func updateNSView(_ nsView: NSButton, context: Context) {}

    final class Coordinator: NSObject {
        let text: () -> String

        init(text: @escaping () -> String) {
            self.text = text
        }

        @objc func share(_ sender: NSButton) {
            let picker = NSSharingServicePicker(items: [text()])
            picker.show(relativeTo: sender.bounds, of: sender, preferredEdge: .minY)
        }
    }
}
