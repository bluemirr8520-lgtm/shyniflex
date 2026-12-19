import XCTest
@testable import Shyniflex

final class PlayerTests: XCTestCase {
    func testEventPlaylistUsesAbsoluteTimeAndSkipsDoNotCountAsViewing() {
        var clock = PlaybackClock(startMS: 77_383, durationMS: 3_278_000, offsetMS: 77_383)
        clock.observe(seconds: 0, playing: true, now: 1)
        clock.observe(seconds: 2, playing: true, now: 2)
        XCTAssertEqual(clock.positionMS, 79_383)
        XCTAssertEqual(clock.watchedMS, 1000) // Two seconds of video at 2x speed.
        clock.discontinuity(to: 240_000)
        clock.observe(seconds: 162.617, playing: false, now: 10)
        XCTAssertEqual(clock.positionMS, 240_000)
        clock.observe(seconds: 162.617, playing: true, now: 12)
        clock.observe(seconds: 162.617, playing: false, now: 13)
        XCTAssertEqual(clock.watchedMS, 1000)
        XCTAssertFalse(clock.completed)
    }

    func testSeekBeyondThresholdAloneDoesNotComplete() {
        var clock = PlaybackClock(startMS: 0, durationMS: 100_000)
        clock.observe(seconds: 0, playing: true, now: 0)
        clock.observe(seconds: 1, playing: true, now: 1)
        clock.discontinuity(to: 99_000)
        clock.observe(seconds: 99, playing: true, now: 2)
        clock.finish()
        XCTAssertFalse(clock.completed)
        XCTAssertEqual(clock.watchedMS, 1_000)
    }

    func testNaturalCrossingIsStickyAndPrematureEndIsRejected() {
        var clock = PlaybackClock(startMS: 94_100, durationMS: 100_000)
        clock.observe(seconds: 94.1, playing: true, now: 0)
        clock.observe(seconds: 94.999, playing: true, now: 0.9)
        XCTAssertFalse(clock.completed)
        XCTAssertTrue(clock.prematureEnd)
        clock.observe(seconds: 95, playing: true, now: 1)
        XCTAssertTrue(clock.completed)
        clock.discontinuity(to: 50_000)
        XCTAssertTrue(clock.completed)
    }

    func testRestoredCreditPositionRequiresRealPlaybackToComplete() {
        var clock = PlaybackClock(startMS: 97_000, durationMS: 100_000, offsetMS: 97_000)
        clock.observe(seconds: 0, playing: true, now: 0)
        clock.observe(seconds: 1, playing: true, now: 1)
        XCTAssertFalse(clock.completed)
        clock.observe(seconds: 3, playing: false, now: 3)
        clock.finish()
        XCTAssertTrue(clock.completed)
        XCTAssertFalse(clock.prematureEnd)
    }

    func testNonfiniteAndStalledPlayerCannotInflateTime() {
        var clock = PlaybackClock(startMS: 1_000, durationMS: 30_000)
        clock.observe(seconds: 1, playing: true, now: 0)
        clock.observe(seconds: .nan, playing: true, now: 1)
        clock.observe(seconds: .infinity, playing: true, now: 3)
        clock.observe(seconds: 1, playing: true, now: 8)
        clock.observe(seconds: 1, playing: false, now: 10)
        XCTAssertEqual(clock.positionMS, 1_000)
        XCTAssertEqual(clock.watchedMS, 0)
        XCTAssertEqual(PlaybackClock.timeLabel(3_664_000), "1:01:04")
    }

    func testWebVTTHandlesOverlapsAndRewinds() {
        let captions = CaptionTimeline("""
        WEBVTT

        NOTE 정보
        00:00.000 --> 00:07.000
        표시 안 함

        first
        00:01.000 --> 00:04.000 align:start
        <v Voice><b>안녕</b> &amp; 반가워

        00:02.000 --> 00:03.000
        오늘은
        맑음
        """)
        XCTAssertEqual(captions.text(at: 2_000), "안녕 & 반가워\n오늘은\n맑음")
        XCTAssertEqual(captions.text(at: 3_000), "안녕 & 반가워")
        XCTAssertEqual(captions.text(at: 4_000), "")
        XCTAssertEqual(captions.text(at: 1_000), "안녕 & 반가워")
        XCTAssertEqual(captions.text(at: 999), "")
    }

    func testSubRipBOMWindowsAndBadTimestamps() {
        let input = "\u{feff}1\r\n01:00:00,025 --> 01:00:01,400\r\n<i>한글</i>\r\n\r\n"
            + "2\r\n01:00:06,000 --> 01:00:05,000\r\n역순"
        let subtitles = CaptionTimeline(input)
        XCTAssertEqual(subtitles.text(at: 3_600_024), "")
        XCTAssertEqual(subtitles.text(at: 3_600_025), "한글")
        XCTAssertEqual(subtitles.text(at: 3_601_400), "")
        XCTAssertTrue(CaptionTimeline("00:62.000 --> 00:88.000\n잘못된 시간").isEmpty)
        XCTAssertTrue(CaptionTimeline.korean("ko-KR"))
        XCTAssertTrue(CaptionTimeline.korean("KOR"))
        XCTAssertFalse(CaptionTimeline.korean("en-US"))
    }
}
