import AVFoundation
import XCTest
@testable import Shyniflex

/// The repository's synthetic six-second A/V sample is in the test bundle only.
final class DevicePlaybackTests: XCTestCase {
    @MainActor
    func testNativeDecoderOutputsFramesAndResumesAtSavedPosition() async throws {
        let file = try XCTUnwrap(Bundle(for: DevicePlaybackTests.self)
            .url(forResource: "playback-sample", withExtension: "mp4"))
        let asset = AVURLAsset(url: file)
        let duration = try await asset.load(.duration)
        let seconds = CMTimeGetSeconds(duration)
        XCTAssertGreaterThan(seconds, 3)
        let videos = try await asset.loadTracks(withMediaType: .video)
        let audios = try await asset.loadTracks(withMediaType: .audio)
        XCTAssertFalse(videos.isEmpty)
        XCTAssertFalse(audios.isEmpty)

        let output = AVPlayerItemVideoOutput(pixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA
        ])
        let item = AVPlayerItem(asset: asset)
        item.add(output)
        let player = AVPlayer(playerItem: item)
        player.isMuted = true
        defer { player.pause(); player.replaceCurrentItem(with: nil) }
        player.play()

        var frames = 0
        var clock = PlaybackClock(startMS: 0, durationMS: try XCTUnwrap(PlaybackClock.milliseconds(seconds)))
        for _ in 0..<150 {
            try await Task.sleep(nanoseconds: 80_000_000)
            if let error = item.error { throw error }
            let time = item.currentTime()
            clock.observe(seconds: time.seconds, playing: player.timeControlStatus == .playing,
                          now: ProcessInfo.processInfo.systemUptime)
            if output.hasNewPixelBuffer(forItemTime: time),
               let frame = output.copyPixelBuffer(forItemTime: time, itemTimeForDisplay: nil) {
                XCTAssertGreaterThan(CVPixelBufferGetWidth(frame), 0)
                frames += 1
            }
            if clock.positionMS >= 1000 && frames >= 2 { break }
        }
        player.pause()
        XCTAssertGreaterThanOrEqual(frames, 2)
        XCTAssertGreaterThan(clock.watchedMS, 0)
        XCTAssertFalse(clock.completed)
        let point = CMTime(value: Int64(clock.positionMS), timescale: 1000)
        player.replaceCurrentItem(with: AVPlayerItem(url: file))
        let finished = await player.seek(to: point, toleranceBefore: .zero, toleranceAfter: .zero)
        XCTAssertTrue(finished)
        XCTAssertEqual(player.currentTime().seconds, point.seconds, accuracy: 0.15)
    }
}
