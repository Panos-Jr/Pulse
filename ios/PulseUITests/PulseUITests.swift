import XCTest

/// Drives the app with the `-demo` library. Screenshots go to $SCREENSHOT_DIR when set (CI uploads them).
final class PulseUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-demo"]
        app.launch()
    }

    private func shot(_ name: String) {
        let s = XCUIScreen.main.screenshot()
        let a = XCTAttachment(screenshot: s); a.name = name; a.lifetime = .keepAlways; add(a)
        if let dir = ProcessInfo.processInfo.environment["SCREENSHOT_DIR"] {
            try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
            try? s.pngRepresentation.write(to: URL(fileURLWithPath: dir).appendingPathComponent("\(name).png"))
        }
    }

    func testPlayAndLyricsFlow() {
        let song = app.descendants(matching: .any)["song.Neon Skyline"]
        XCTAssertTrue(song.waitForExistence(timeout: 10))
        shot("ios-library")
        song.tap()

        let mini = app.descendants(matching: .any)["miniplayer"]
        XCTAssertTrue(mini.waitForExistence(timeout: 5), "mini player appears after tapping a song")
        XCTAssertEqual(app.buttons["mini.playpause"].label, "Pause", "playing")
        app.buttons["mini.playpause"].tap()
        XCTAssertEqual(app.buttons["mini.playpause"].label, "Play", "paused")
        app.buttons["mini.playpause"].tap()

        mini.tap()
        let title = app.staticTexts["np.title"]
        XCTAssertTrue(title.waitForExistence(timeout: 5))
        XCTAssertEqual(title.label, "Neon Skyline")
        sleep(2)
        shot("ios-now-playing")
        assertOnScreen(["np.close", "np.playpause", "np.like", "np.lyrics"])

        app.buttons["np.lyrics"].tap()
        // lines scrolled far out of view aren't kept, so look for any line of the song
        let lines = ["City lights are humming low", "Every window's got a glow", "Turn it up and let it go", "We're the pulse below", "Neon skyline, take me home"]
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label IN %@", lines)).firstMatch.waitForExistence(timeout: 5), "synced lyrics show")
        sleep(3)
        shot("ios-lyrics")

        app.buttons["Next"].firstMatch.tap()   // song 2 has wide art
        sleep(1)
        assertOnScreen(["np.close", "np.playpause", "np.like", "np.lyrics"])
        shot("ios-now-playing-wide-art")
        XCTAssertTrue(app.staticTexts["np.title"].label != "Neon Skyline")
        app.buttons["np.close"].tap()
        XCTAssertTrue(mini.waitForExistence(timeout: 5))
    }

    /// Every control must be inside the screen and tappable (big cover art once pushed them off the edges).
    private func assertOnScreen(_ ids: [String], file: StaticString = #filePath, line: UInt = #line) {
        let screen = app.windows.firstMatch.frame
        for id in ids {
            let e = app.buttons[id]
            XCTAssertTrue(e.waitForExistence(timeout: 3), "\(id) exists", file: file, line: line)
            XCTAssertTrue(screen.contains(e.frame), "\(id) at \(e.frame) is outside the screen \(screen)", file: file, line: line)
            XCTAssertTrue(e.isHittable, "\(id) is hittable", file: file, line: line)
        }
    }

    func testTabsAndPairingScreen() {
        app.buttons["Playlists"].firstMatch.tap()
        XCTAssertTrue(app.descendants(matching: .any)["playlist.Late night"].waitForExistence(timeout: 5))
        shot("ios-playlists")

        app.tabBars.buttons["Get music"].tap()
        XCTAssertTrue(app.staticTexts["Downloads go through your computer"].waitForExistence(timeout: 5))
        app.tabBars.buttons["Computer"].tap()
        XCTAssertTrue(app.staticTexts["Pair with Pulse on your computer"].waitForExistence(timeout: 5))
        shot("ios-computer")
        app.buttons["pair.manual"].tap()
        XCTAssertTrue(app.textFields["pair.address"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["pair.submit"].isEnabled, "can't pair without a code")
    }

    func testPhoneToPhoneHostShowsACode() {
        app.tabBars.buttons["Computer"].tap()
        let open = app.buttons["share.open"]
        XCTAssertTrue(open.waitForExistence(timeout: 5))
        open.tap()
        XCTAssertTrue(app.buttons["share.merge"].waitForExistence(timeout: 5))
        shot("ios-share")
        app.buttons["share.merge"].tap()
        let code = app.staticTexts["share.code"]
        XCTAssertTrue(code.waitForExistence(timeout: 10), "hosting shows a pairing code")
        XCTAssertEqual(code.label.filter(\.isNumber).count, 6)
        shot("ios-share-hosting")
        app.buttons["share.close"].tap()
        XCTAssertTrue(open.waitForExistence(timeout: 5))
    }
}
