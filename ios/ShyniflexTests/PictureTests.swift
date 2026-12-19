import AVFoundation
import CoreImage
import XCTest
@testable import Shyniflex

final class PictureTests: XCTestCase {
    private let suite = "picture-tests-\(UUID().uuidString)"

    override func tearDown() {
        UserDefaults.standard.removePersistentDomain(forName: suite)
        super.tearDown()
    }

    @MainActor
    func testManualControlsClampPersistAndResetIndependently() async throws {
        let storage = try XCTUnwrap(UserDefaults(suiteName: suite))
        let model = PlaybackPicture(defaults: storage)
        XCTAssertEqual(model.tuning, PictureTuning())
        XCTAssertEqual(PictureTuning(-70, -10), PictureTuning(-50, 0))
        model.adjust(PictureTuning(80, 60))
        XCTAssertEqual(PlaybackPicture(defaults: storage).tuning, PictureTuning(50, 50))
        model.adjust(PictureTuning(-5, model.tuning.sharpness))
        XCTAssertEqual(model.tuning, PictureTuning(-5, 50))
        model.select("원본")
        XCTAssertEqual(PlaybackPicture(defaults: storage).tuning, PictureTuning())
    }

    @MainActor
    func testNamedPresetsSurviveRelaunchAndRemovalKeepsCurrentPicture() async throws {
        let storage = try XCTUnwrap(UserDefaults(suiteName: suite))
        let model = PlaybackPicture(defaults: storage)
        for preset in PlaybackPicture.presets {
            model.select(preset.name)
            let restored = PlaybackPicture(defaults: storage)
            XCTAssertEqual(restored.tuning, preset.tuning)
            XCTAssertEqual(restored.selected, preset.name)
        }
        model.adjust(PictureTuning(7, 21))
        XCTAssertFalse(model.canSave("  "))
        XCTAssertFalse(model.canSave("영화"))
        model.save("  내 화면  ")
        model.select("원본")
        let restored = PlaybackPicture(defaults: storage)
        XCTAssertFalse(restored.canSave("내 화면"))
        restored.select("내 화면")
        XCTAssertEqual(restored.tuning, PictureTuning(7, 21))
        restored.remove("내 화면")
        XCTAssertNil(restored.selected)
        XCTAssertEqual(restored.tuning, PictureTuning(7, 21))
        XCTAssertTrue(PlaybackPicture(defaults: storage).custom.isEmpty)
    }

    func testActualCoreImageContrastAndSharpnessChangeTheVideoOnlyWithinItsExtent() {
        let rect = CGRect(x: 0, y: 0, width: 32, height: 16)
        let light = CIImage(color: CIColor(red: 0.78, green: 0.78, blue: 0.78))
            .cropped(to: CGRect(x: 16, y: 0, width: 16, height: 16))
        let dark = CIImage(color: CIColor(red: 0.61, green: 0.61, blue: 0.61)).cropped(to: rect)
        let source = light.composited(over: dark)
        let context = CIContext(options: [.useSoftwareRenderer: true])
        func edge(_ value: PictureTuning) -> Int {
            let result = value.render(source)
            XCTAssertEqual(result.extent, rect)
            var bytes = [UInt8](repeating: 0, count: 8)
            bytes.withUnsafeMutableBytes { buffer in
                context.render(result, toBitmap: buffer.baseAddress!, rowBytes: 8,
                               bounds: CGRect(x: 15, y: 8, width: 2, height: 1),
                               format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB())
            }
            return Int(bytes[4]) - Int(bytes[0])
        }
        let neutral = edge(PictureTuning())
        XCTAssertGreaterThan(neutral, 0)
        XCTAssertLessThan(edge(PictureTuning(-50, 0)), neutral)
        XCTAssertGreaterThan(edge(PictureTuning(50, 0)), neutral)
        XCTAssertGreaterThan(edge(PictureTuning(0, 50)), neutral)
    }

    @MainActor
    func testDirectAndPlaylistPathsSwitchWithoutReplacingThePlayerItem() async throws {
        let file = try XCTUnwrap(Bundle(for: PictureTests.self)
            .url(forResource: "playback-sample", withExtension: "mp4"))
        let model = PlaybackPicture(defaults: try XCTUnwrap(UserDefaults(suiteName: suite)))
        let item = AVPlayerItem(url: file)
        let player = AVPlayer(playerItem: item)
        defer { model.detach(); player.replaceCurrentItem(with: nil) }
        model.attach(item, isHLS: false)
        XCTAssertNil(item.videoComposition)
        model.select("선명한 영상")
        for _ in 0..<100 where item.videoComposition == nil && model.warning == nil {
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        XCTAssertNotNil(item.videoComposition)
        XCTAssertNil(model.hlsItem)
        model.adjust(PictureTuning(-4, 10))
        XCTAssertTrue(player.currentItem === item)
        model.select("원본")
        XCTAssertNil(item.videoComposition)
        model.select("스포츠")
        model.attach(item, isHLS: true)
        for _ in 0..<100 where model.hlsItem == nil && model.warning == nil {
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        XCTAssertTrue(model.hlsItem === item)
        XCTAssertNil(item.videoComposition)
        model.bypass(item)
        XCTAssertNotNil(model.warning)
        XCTAssertNil(model.hlsItem)
        model.detach()
        XCTAssertNil(model.warning)
    }
}
