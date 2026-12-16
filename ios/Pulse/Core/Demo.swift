import Foundation
import UIKit

/// `-demo` launch argument: a throwaway library with three generated tones (UI tests, screenshots).
enum Demo {
    static var enabled: Bool { ProcessInfo.processInfo.arguments.contains("-demo") }

    static func root() -> URL {
        let r = FileManager.default.temporaryDirectory.appendingPathComponent("pulse-demo", isDirectory: true)
        try? FileManager.default.removeItem(at: r)
        return r
    }

    @MainActor static func seed(_ library: Library) {
        let songs: [(String, String, Double, String?)] = [
            ("Neon Skyline", "Aurora Fields", 440, "[00:00.50]City lights are humming low\n[00:03.00]Every window's got a glow\n[00:06.00]Turn it up and let it go\n[00:09.00]We're the pulse below\n[00:12.00]Neon skyline, take me home"),
            ("Midnight Static", "The Low Hum", 330, nil),
            ("Glass Ocean", "Mira Vale", 523, nil),
        ]
        for (i, s) in songs.enumerated() {
            let name = "\(s.1) - \(s.0).wav"
            try? wav(freq: s.2, seconds: 20).write(to: library.musicDir.appendingPathComponent(name))
            // square and wide covers: big art must never stretch the player's layout
            let art = "demo\(i).jpg"
            try? cover(i, size: i == 1 ? CGSize(width: 1600, height: 900) : CGSize(width: 1400, height: 1400))
                .write(to: library.artDir.appendingPathComponent(art))
            library.upsert(Track(id: "Local_demo\(i)", title: s.0, artist: s.1, album: "Demo", durationMs: 20_000, file: name, art: art,
                                 addedAt: nowMs() - Int64(i * 1000), lyricsSynced: s.3, lyricsState: s.3 == nil ? .notFetched : .found,
                                 liked: i == 0, likedAt: i == 0 ? 1 : 0))
        }
        library.createPlaylist("Late night", ids: ["Local_demo1", "Local_demo0"])
    }

    /// A generated cover: gradient with rings.
    static func cover(_ i: Int, size: CGSize) -> Data {
        let hues: [CGFloat] = [0.72, 0.36, 0.55]
        let img = UIGraphicsImageRenderer(size: size).image { ctx in
            let c = ctx.cgContext
            let colors = [UIColor(hue: hues[i % 3], saturation: 0.7, brightness: 0.9, alpha: 1).cgColor,
                          UIColor(hue: hues[i % 3] + 0.1, saturation: 0.8, brightness: 0.25, alpha: 1).cgColor] as CFArray
            c.drawLinearGradient(CGGradient(colorsSpace: nil, colors: colors, locations: nil)!, start: .zero, end: CGPoint(x: size.width, y: size.height), options: [])
            c.setStrokeColor(UIColor.white.withAlphaComponent(0.35).cgColor); c.setLineWidth(size.width / 60)
            for r in stride(from: 0.12, through: 0.42, by: 0.1) {
                let d = min(size.width, size.height) * r * 2
                c.strokeEllipse(in: CGRect(x: size.width / 2 - d / 2, y: size.height / 2 - d / 2, width: d, height: d))
            }
        }
        return img.jpegData(compressionQuality: 0.85) ?? Data()
    }

    /// 16-bit mono PCM sine wave, gently faded.
    static func wav(freq: Double, seconds: Double, rate: Int = 22_050) -> Data {
        let n = Int(Double(rate) * seconds)
        var d = Data()
        func u32(_ v: UInt32) { withUnsafeBytes(of: v.littleEndian) { d.append(contentsOf: $0) } }
        func u16(_ v: UInt16) { withUnsafeBytes(of: v.littleEndian) { d.append(contentsOf: $0) } }
        d.append(contentsOf: Array("RIFF".utf8)); u32(UInt32(36 + n * 2)); d.append(contentsOf: Array("WAVEfmt ".utf8))
        u32(16); u16(1); u16(1); u32(UInt32(rate)); u32(UInt32(rate * 2)); u16(2); u16(16)
        d.append(contentsOf: Array("data".utf8)); u32(UInt32(n * 2))
        var samples = [Int16](repeating: 0, count: n)
        for i in 0..<n {
            let env = min(1, Double(i) / 2000, Double(n - i) / 2000)
            samples[i] = Int16(sin(2 * .pi * freq * Double(i) / Double(rate)) * 6000 * env)
        }
        samples.withUnsafeBytes { d.append(contentsOf: $0) }
        return d
    }
}
