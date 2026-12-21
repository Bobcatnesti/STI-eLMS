import SwiftUI

struct ContentView: View {
    @State private var cacheFirst = false

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Toggle("Cache-first", isOn: $cacheFirst)
                    .toggleStyle(.switch)
                    .font(.footnote)
                Spacer()
            }
            .padding(.horizontal)
            .padding(.vertical, 4)
            .background(.bar)

            WebView(url: URL(string: "https://elms.sti.edu/")!, cacheFirst: cacheFirst)
        }
        .ignoresSafeArea(edges: .bottom)
    }
}

#Preview {
    ContentView()
}
