import SwiftUI

struct ContentView: View {
    @State private var tapCount = 0

    var body: some View {
        VStack(spacing: 22) {
            Image(systemName: "iphone.gen3")
                .font(.system(size: 72, weight: .medium))
                .foregroundStyle(.blue)

            Text("Pocket Hello")
                .font(.largeTitle.bold())

            Text("This app was built successfully for your iPhone.")
                .font(.title3)
                .multilineTextAlignment(.center)
                .foregroundStyle(.secondary)

            Button {
                tapCount += 1
            } label: {
                Text("Tap me")
                    .font(.headline)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 6)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .accessibilityIdentifier("tapButton")

            Text(tapCount == 0 ? "No taps yet" : "Taps: \(tapCount)")
                .font(.title2.monospacedDigit())
                .accessibilityIdentifier("tapCount")
        }
        .padding(32)
    }
}

struct ContentView_Previews: PreviewProvider {
    static var previews: some View {
        ContentView()
    }
}
