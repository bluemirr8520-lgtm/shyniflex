import AVFoundation
import Combine

@MainActor
final class PlaybackCaptions: ObservableObject {
    enum Selection: Hashable {
        case automatic, off, embedded(Int), external(Int)
    }

    @Published private(set) var selection: Selection = .automatic
    @Published private(set) var embedded: [AVMediaSelectionOption] = []
    @Published private(set) var showingEmbedded = false
    @Published private(set) var spoken: [AVMediaSelectionOption] = []
    @Published private(set) var selectedAudio: Int?
    @Published private(set) var external: [SubtitleSource] = []
    @Published private(set) var text = ""
    @Published private(set) var warning: String?
    @Published private(set) var loading = false
    @Published private(set) var lookingUp = false
    @Published var fontSize: Double = 21
    @Published var delayMS = 0

    private var source: Stream?
    private var client: ShyniClient?
    private weak var item: AVPlayerItem?
    private var legible: AVMediaSelectionGroup?
    private var audible: AVMediaSelectionGroup?
    private var tracksTask: Task<Void, Never>?
    private var nativeTask: Task<Void, Never>?
    private var parseTask: Task<Void, Never>?
    private var timeline: CaptionTimeline?
    private var activeSelection: Selection?
    private var nativeReady = false
    private var sourceTime = 0

    func attach(_ item: AVPlayerItem, source: Stream, client: ShyniClient) {
        self.item = item
        self.source = source
        self.client = client
        external = source.subtitles
        if external.isEmpty { lookupExternal() }
        nativeTask = Task { [weak self] in
            let captions = try? await item.asset.loadMediaSelectionGroup(for: .legible)
            guard !Task.isCancelled else { return }
            if let captions { item.select(nil, in: captions) }
            let audio = try? await item.asset.loadMediaSelectionGroup(for: .audible)
            guard !Task.isCancelled, let self, self.item === item else { return }
            self.legible = captions
            self.audible = audio
            self.embedded = captions?.options ?? []
            self.spoken = audio?.options ?? []
            if let audio, let option = item.currentMediaSelection.selectedMediaOption(in: audio) {
                self.selectedAudio = self.spoken.firstIndex(of: option)
            }
            self.nativeReady = true
            self.apply()
        }
    }

    func lookupExternal() {
        guard !lookingUp, let source, let client else { return }
        lookingUp = true
        tracksTask = Task { [weak self] in
            do {
                let tracks = try await client.subtitleTracks(for: source)
                guard !Task.isCancelled, let self else { return }
                self.external = tracks
                self.lookingUp = false
                self.apply()
            } catch {
                guard !Task.isCancelled else { return }
                self?.lookingUp = false
                self?.warning = "서버 자막 목록을 받지 못했습니다."
            }
        }
    }

    func chooseAudio(_ index: Int) {
        guard let audible, spoken.indices.contains(index) else { return }
        item?.select(spoken[index], in: audible)
        selectedAudio = index
        apply()
    }

    func choose(_ value: Selection) {
        selection = value
        activeSelection = nil
        apply()
    }

    private func preference() -> Selection {
        guard selection == .automatic else { return selection }
        let audio = selectedAudio.flatMap { spoken.indices.contains($0) ? spoken[$0].extendedLanguageTag : nil }
        if CaptionTimeline.korean(source?.item.language) ||
            CaptionTimeline.korean(audio ?? source?.audioLanguage) { return .off }
        if let index = embedded.firstIndex(where: {
            CaptionTimeline.korean($0.extendedLanguageTag) || $0.displayName.contains("한국어")
        }) {
            return .embedded(index)
        }
        if let korean = external.first(where: {
            CaptionTimeline.korean($0.language) || $0.title.contains("한국어")
        }) {
            return .external(korean.id)
        }
        return .off
    }

    private func apply() {
        guard nativeReady, let item, let client else { return }
        let target = preference()
        guard target != activeSelection else { return }
        parseTask?.cancel()
        timeline = nil
        text = ""
        warning = nil
        loading = false
        activeSelection = target
        showingEmbedded = false
        if let legible { item.select(nil, in: legible) }
        switch target {
        case .embedded(let index):
            if let legible, embedded.indices.contains(index) {
                item.select(embedded[index], in: legible)
                showingEmbedded = true
            } else {
                choose(.automatic)
            }
        case .external(let id):
            guard let track = external.first(where: { $0.id == id }) else {
                activeSelection = nil
                if !lookingUp { choose(.automatic) }
                return
            }
            loading = true
            parseTask = Task { [weak self] in
                do {
                    let response = try await client.subtitleText(track)
                    try Task.checkCancellation()
                    let parsed = await Task.detached(priority: .userInitiated) {
                        CaptionTimeline(response)
                    }.value
                    guard !Task.isCancelled, let self else { return }
                    self.loading = false
                    self.timeline = parsed
                    if parsed.isEmpty { self.warning = "읽을 수 있는 자막 문장이 없습니다." }
                    self.show(at: self.sourceTime)
                } catch {
                    guard !Task.isCancelled else { return }
                    self?.loading = false
                    self?.warning = "자막을 불러오지 못했습니다. 자막을 다시 선택해 주세요."
                }
            }
        case .off, .automatic: break
        }
    }

    func show(at ms: Int) {
        sourceTime = ms
        guard let timeline else { return }
        let line = timeline.text(at: ms - delayMS)
        if line != text { text = line }
    }

    var canAdjust: Bool { timeline != nil }

    func detach() {
        nativeTask?.cancel()
        tracksTask?.cancel()
        parseTask?.cancel()
        item = nil
        client = nil
        source = nil
        nativeReady = false
        activeSelection = nil
        legible = nil
        audible = nil
        selectedAudio = nil
        showingEmbedded = false
        embedded = []
        spoken = []
        external = []
        loading = false
        lookingUp = false
        warning = nil
        timeline = nil
        text = ""
    }
}
