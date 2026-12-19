import AVFoundation
import Combine
import CoreImage

struct PictureTuning: Equatable, Codable, Sendable {
    let contrast: Int
    let sharpness: Int

    init(_ contrast: Int = 0, _ sharpness: Int = 0) {
        self.contrast = min(50, max(-50, contrast))
        self.sharpness = min(50, max(0, sharpness))
    }

    func render(_ image: CIImage) -> CIImage {
        var result = image
        if contrast != 0 {
            result = result.applyingFilter("CIColorControls", parameters: [
                kCIInputContrastKey: 1 + Double(contrast) / 100
            ])
        }
        if sharpness != 0 {
            result = result.clampedToExtent().applyingFilter("CISharpenLuminance", parameters: [
                kCIInputSharpnessKey: Double(sharpness) / 50
            ]).cropped(to: image.extent)
        }
        return result
    }
}

/// AVFoundation may render consecutive frames on different threads. Only the
/// two small scalar values cross the lock, never an image or a UI object.
private final class FrameTuning: @unchecked Sendable {
    private let lock = NSLock()
    private var current = PictureTuning()

    func update(_ tuning: PictureTuning) {
        lock.lock()
        current = tuning
        lock.unlock()
    }

    func render(_ request: AVAsynchronousCIImageFilteringRequest) {
        lock.lock()
        let tuning = current
        lock.unlock()
        request.finish(with: tuning.render(request.sourceImage), context: nil)
    }
}

@MainActor
final class PlaybackPicture: ObservableObject {
    static let presets: [(name: String, tuning: PictureTuning)] = [
        ("원본", PictureTuning()), ("부드럽게", PictureTuning(-8, 0)),
        ("선명한 영상", PictureTuning(10, 18)), ("영화", PictureTuning(5, 5)),
        ("스포츠", PictureTuning(6, 12)), ("게임", PictureTuning(3, 8)),
        ("밝은 공간", PictureTuning(2, 6)), ("어두운 공간", PictureTuning(-2, 2)),
        ("필름메이커", PictureTuning())
    ]
    private let defaults: UserDefaults
    private let frames = FrameTuning()
    private weak var item: AVPlayerItem?
    private var isHLS = false
    private var preparation: Task<Void, Never>?
    @Published private(set) var hlsItem: AVPlayerItem?
    @Published private(set) var warning: String?
    @Published private(set) var tuning: PictureTuning
    @Published private(set) var selected: String?
    @Published private(set) var custom: [String: PictureTuning] = [:]

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        tuning = PictureTuning(defaults.integer(forKey: "picture.contrast"),
                               defaults.integer(forKey: "picture.sharpness"))
        if let data = defaults.data(forKey: "picture.custom"),
           let saved = try? JSONDecoder().decode([String: PictureTuning].self, from: data) {
            custom = saved.mapValues { PictureTuning($0.contrast, $0.sharpness) }
        }
        if let name = defaults.string(forKey: "picture.selected"), preset(name) == tuning {
            selected = name
        } else if tuning == PictureTuning() {
            selected = "원본"
        }
    }

    private func preset(_ name: String) -> PictureTuning? {
        Self.presets.first(where: { $0.name == name })?.tuning ?? custom[name]
    }

    func select(_ name: String) {
        guard let value = preset(name) else { return }
        set(value, name: name)
    }

    func adjust(_ value: PictureTuning) {
        set(value, name: value == PictureTuning() ? "원본" : nil)
    }

    private func set(_ value: PictureTuning, name: String?) {
        selected = name
        defaults.set(name, forKey: "picture.selected")
        guard tuning != value else { return }
        tuning = value
        defaults.set(value.contrast, forKey: "picture.contrast")
        defaults.set(value.sharpness, forKey: "picture.sharpness")
        refresh()
    }

    func canSave(_ text: String) -> Bool {
        let name = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return (1...24).contains(name.count) && !name.contains("\n") && preset(name) == nil
    }

    func save(_ text: String) {
        guard canSave(text) else { return }
        let name = text.trimmingCharacters(in: .whitespacesAndNewlines)
        custom[name] = tuning
        defaults.set(try? JSONEncoder().encode(custom), forKey: "picture.custom")
        select(name)
    }

    func remove(_ name: String) {
        guard custom.removeValue(forKey: name) != nil else { return }
        defaults.set(try? JSONEncoder().encode(custom), forKey: "picture.custom")
        if selected == name { adjust(tuning) }
    }

    func attach(_ item: AVPlayerItem, isHLS: Bool) {
        detach()
        self.item = item
        self.isHLS = isHLS
        refresh()
    }

    func detach() {
        preparation?.cancel()
        preparation = nil
        if item?.videoComposition != nil { item?.videoComposition = nil }
        item = nil
        hlsItem = nil
        warning = nil
    }

    func bypass(_ source: AVPlayerItem) {
        guard item === source else { return }
        hlsItem = nil
        warning = "이 영상은 보정을 지원하지 않아 원본 색상으로 재생합니다."
    }

    private func refresh() {
        guard let item else { return }
        frames.update(tuning)
        if tuning == PictureTuning() {
            preparation?.cancel()
            preparation = nil
            if item.videoComposition != nil { item.videoComposition = nil }
            hlsItem = nil
            warning = nil
            return
        }

        // Sliding a control updates the next frame without rebuilding the graph.
        guard preparation == nil else { return }
        preparation = Task { [weak self, frames, isHLS] in
            do {
                let asset = item.asset
                let protected = try await asset.load(.hasProtectedContent)
                let tracks = try await asset.loadTracks(withMediaType: .video)
                var bypass = protected || (!isHLS && tracks.isEmpty)
                for track in tracks {
                    let traits = try await track.load(.mediaCharacteristics)
                    if traits.contains(.containsHDRVideo) { bypass = true }
                }
                guard !Task.isCancelled, let self, self.item === item else { return }
                guard !bypass else { self.bypass(item); return }

                // Apple doesn't support AVVideoComposition on HLS playlists.
                if isHLS {
                    self.hlsItem = item
                } else {
                    let composition = try await AVVideoComposition.videoComposition(with: asset) { request in
                        frames.render(request)
                    }
                    guard !Task.isCancelled, self.item === item else { return }
                    item.videoComposition = composition
                }
            } catch {
                if !Task.isCancelled { self?.bypass(item) }
            }
        }
    }
}
