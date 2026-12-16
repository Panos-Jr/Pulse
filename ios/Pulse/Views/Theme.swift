import SwiftUI

enum Theme {
    static let bg = Color(red: 0.043, green: 0.043, blue: 0.06)
    static let surface = Color(red: 0.09, green: 0.09, blue: 0.12)
    static let surface2 = Color(red: 0.13, green: 0.13, blue: 0.17)
    static let accent = Color(red: 0.616, green: 0.549, blue: 1.0)
    /// Text/icons on the violet accent (dark, like the website's buttons).
    static let onAccent = Color(red: 0.08, green: 0.06, blue: 0.18)
    static let accent2 = Color(red: 0.36, green: 0.86, blue: 0.82)
    static let text2 = Color.white.opacity(0.62)
    static let text3 = Color.white.opacity(0.38)

    /// A stable gradient per song for when there's no cover art.
    static func gradient(_ seed: String) -> LinearGradient {
        var h: UInt64 = 1469598103934665603
        for b in seed.utf8 { h = (h ^ UInt64(b)) &* 1099511628211 }
        let hue = Double(h % 360) / 360
        return LinearGradient(colors: [Color(hue: hue, saturation: 0.55, brightness: 0.75), Color(hue: (hue + 0.12).truncatingRemainder(dividingBy: 1), saturation: 0.7, brightness: 0.35)],
                              startPoint: .topLeading, endPoint: .bottomTrailing)
    }
}

func formatTime(_ ms: Int64) -> String {
    let s = max(0, ms / 1000)
    return s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
}

struct Artwork: View {
    @Environment(AppModel.self) private var model
    let track: Track?
    var size: CGFloat = 48
    var radius: CGFloat = 8

    var body: some View {
        ZStack {
            if let t = track, let img = model.library.artImage(t) {
                Image(uiImage: img).resizable().scaledToFill()
            } else {
                Rectangle().fill(Theme.gradient(track?.id ?? "pulse"))
                Image(systemName: "music.note").font(.system(size: size * 0.38, weight: .semibold)).foregroundStyle(.white.opacity(0.85))
            }
        }
        .frame(width: size, height: size)
        .clipShape(RoundedRectangle(cornerRadius: radius, style: .continuous))
    }
}

struct Toast: View {
    let text: String
    var body: some View {
        Text(text).font(.subheadline.weight(.medium)).padding(.horizontal, 16).padding(.vertical, 10)
            .background(.ultraThinMaterial, in: Capsule()).overlay(Capsule().stroke(.white.opacity(0.08)))
            .shadow(radius: 12).transition(.move(edge: .top).combined(with: .opacity))
            .accessibilityIdentifier("toast")
    }
}

struct EmptyState: View {
    let icon: String, title: String, message: String
    var body: some View {
        VStack(spacing: 10) {
            Image(systemName: icon).font(.system(size: 40)).foregroundStyle(Theme.accent)
            Text(title).font(.title3.bold())
            Text(message).font(.subheadline).foregroundStyle(Theme.text2).multilineTextAlignment(.center)
        }.padding(32).frame(maxWidth: .infinity)
    }
}
