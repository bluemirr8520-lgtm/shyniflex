import AVFoundation
import Combine
import UIKit

@MainActor
final class CinemaPlayback: ObservableObject {
    @Published private(set) var player = AVPlayer()
    let item: Media
    let client: ShyniClient
    @Published private(set) var quality: VideoQuality
    @Published private(set) var positionMS: Int
    @Published private(set) var durationMS: Int
    @Published private(set) var speed: Float = 1
    @Published private(set) var loading = true
    @Published private(set) var playing = true
    @Published private(set) var failure: String?
    @Published private(set) var savingFailed = false
    @Published private(set) var closing = false
    @Published private(set) var ready = false
    let captions = PlaybackCaptions()
    let picture = PlaybackPicture()

    private var stream: Stream?
    private var resolvedItem: Media?
    private var clock: PlaybackClock
    private var generation = 0
    private var started = false
    private var awaitingSeek = false
    private var seekID = 0
    private var prepareTask: Task<Void, Never>?
    private var progressTask: Task<Void, Never>?
    private var reportID = 0
    private var lastReport: TimeInterval = 0
    private var lastMovement: TimeInterval = 0
    private var lastTouch: TimeInterval = 0
    private var touched = false
    private var previouslyPreventedSleep = false
    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    init(client: ShyniClient, item: Media, startMS: Int, quality: VideoQuality) {
        self.client = client
        self.item = item
        self.quality = quality
        positionMS = max(startMS, 0)
        durationMS = max(item.durationMS, 0)
        clock = PlaybackClock(startMS: startMS, durationMS: item.durationMS)
    }

    func run() async {
        if !started {
            started = true
            previouslyPreventedSleep = UIApplication.shared.isIdleTimerDisabled
            let audio = AVAudioSession.sharedInstance()
            try? audio.setCategory(.playback, mode: .moviePlayback)
            try? audio.setActive(true)
            player.actionAtItemEnd = .pause
            load(quality, at: positionMS, autoplay: true)
        }
        while !Task.isCancelled && !closing {
            tick()
            do { try await Task.sleep(nanoseconds: 200_000_000) } catch { break }
        }
    }

    func retry(_ choice: VideoQuality? = nil) {
        load(choice ?? quality, at: positionMS, autoplay: true)
    }

    func changeQuality(_ choice: VideoQuality) {
        guard choice != quality else { return }
        sample()
        load(choice, at: positionMS, autoplay: playing)
    }

    private func load(_ choice: VideoQuality, at target: Int, autoplay: Bool) {
        guard !closing else { return }
        retire()
        let expected = generation
        quality = choice
        failure = nil
        loading = true
        playing = autoplay
        positionMS = max(0, target)
        lastMovement = now
        UIApplication.shared.isIdleTimerDisabled = true
        // Bind quality changes and retries to the chosen physical file, even for multi-part works.
        let source = resolvedItem ?? item
        let start = positionMS
        prepareTask = Task { [weak self, client] in
            do {
                let stream = try await client.prepare(source, quality: choice, startMS: start)
                guard let self, self.generation == expected, !Task.isCancelled else {
                    Task { await client.stop(stream) }
                    return
                }
                self.install(stream, start: start)
            } catch {
                guard let self, self.generation == expected, !Task.isCancelled else { return }
                // Do not display a failing URL with its stream ticket.
                self.fail(error is ShyniError || error is ShyniHTTPError
                          ? error.localizedDescription : "재생 정보를 받지 못했습니다. 서버 연결을 확인해 주세요.")
            }
        }
    }

    private func install(_ source: Stream, start: Int) {
        stream = source
        resolvedItem = source.item
        quality = source.quality
        durationMS = source.durationMS > 0 ? source.durationMS : durationMS
        positionMS = durationMS > 0 && start >= durationMS ? 0 : start
        clock = PlaybackClock(startMS: positionMS, durationMS: durationMS, offsetMS: source.offsetMS)
        lastMovement = now
        lastTouch = now
        lastReport = 0
        if player.status == .failed {
            player = AVPlayer()
            player.actionAtItemEnd = .pause
        }
        let current = AVPlayerItem(url: source.url)
        player.replaceCurrentItem(with: current)
        picture.attach(current, isHLS: source.transcodeID != nil)
        captions.attach(current, source: source, client: client)
    }

    private func tick() {
        guard !closing, failure == nil else { return }
        if loading && now - lastMovement > 55 {
            fail("영상 응답이 지연되고 있습니다. 현재 위치에서 다시 시도해 주세요.")
            return
        }
        guard let stream, let current = player.currentItem else { return }
        if current.status == .failed || player.status == .failed {
            fail("영상 연결이 끊겼거나 재생할 수 없는 형식입니다.")
            return
        }
        if stream.transcodeID != nil && now - lastTouch >= 25 && !touched {
            touched = true
            lastTouch = now
            Task { [weak self, client] in
                await client.touch(stream)
                self?.touched = false
            }
        }
        guard current.status == .readyToPlay, !awaitingSeek else { return }
        if !ready {
            // Apple starts an EVENT playlist near its live edge. Pin the initial frame
            // to the server's requested source position instead.
            if positionMS > 0 || stream.quality != .original {
                seekLocally(to: positionMS)
            } else {
                begin()
            }
            return
        }
        let previous = clock.completed
        let oldPosition = positionMS
        sample()
        let waiting = playing && player.timeControlStatus != .playing
        if loading != waiting { loading = waiting }
        if positionMS != oldPosition || !playing { lastMovement = now }
        if playing && now - lastMovement > 55 {
            fail("재생이 멈췄습니다. 현재 위치에서 다시 시도해 주세요.")
            return
        }
        if !previous && clock.completed {
            enqueue("completed_candidate")
        } else if now - lastReport >= 10, progressTask == nil, clock.watchedMS > 0 {
            enqueue(playing ? "playing" : "paused")
        }
    }

    private func begin() {
        ready = true
        loading = playing
        lastMovement = now
        UIApplication.shared.isIdleTimerDisabled = previouslyPreventedSleep || playing
        if playing { player.playImmediately(atRate: speed) }
    }

    private func sample() {
        guard ready, !awaitingSeek, let stream, let current = player.currentItem else { return }
        if stream.quality == .original { clock.useOriginalDuration(current.duration.seconds) }
        clock.observe(seconds: current.currentTime().seconds,
                      playing: playing && player.timeControlStatus == .playing, now: now)
        if positionMS != clock.positionMS { positionMS = clock.positionMS }
        if durationMS != clock.durationMS { durationMS = clock.durationMS }
        captions.show(at: positionMS)
    }

    func seek(_ requestedMS: Int) {
        guard ready, let stream, let current = player.currentItem, !closing else { return }
        let target = min(max(0, requestedMS), durationMS > 0 ? durationMS - 1 : Int.max)
        let local = CMTime(value: Int64(target - stream.offsetMS), timescale: 1_000)
        if stream.quality != .original &&
            (target < stream.offsetMS || !current.seekableTimeRanges.contains(where: {
                CMTimeRangeContainsTime($0.timeRangeValue, time: local)
            })) {
            load(quality, at: target, autoplay: playing)
        } else {
            seekLocally(to: target)
        }
    }

    private func seekLocally(to target: Int) {
        guard let current = player.currentItem else { return }
        sample()
        player.pause()
        lastMovement = now
        loading = true
        positionMS = target
        awaitingSeek = true
        seekID += 1
        let token = seekID
        current.cancelPendingSeeks()
        let start = CMTime(value: Int64(max(0, target - clock.offsetMS)), timescale: 1_000)
        player.seek(to: start, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] finished in
            Task { @MainActor [weak self] in
                guard let self, self.seekID == token, !self.closing else { return }
                self.awaitingSeek = false
                guard finished else {
                    self.fail("현재 위치로 이동하지 못했습니다.")
                    return
                }
                self.clock.discontinuity(to: target)
                self.captions.show(at: target)
                self.begin()
            }
        }
    }

    func toggle() {
        guard ready, !closing else { return }
        if playing { pause(); return }
        playing = true
        lastMovement = now
        UIApplication.shared.isIdleTimerDisabled = true
        if !awaitingSeek { player.playImmediately(atRate: speed) }
    }

    func pause() {
        guard playing, !closing else { return }
        player.pause()
        playing = false
        sample()
        UIApplication.shared.isIdleTimerDisabled = previouslyPreventedSleep
        if ready && !awaitingSeek { loading = false; enqueue("paused") }
    }

    func setSpeed(_ value: Float) {
        guard (0.5...2.0).contains(value) else { return }
        speed = value
        if playing && ready && !awaitingSeek { player.playImmediately(atRate: speed) }
    }

    func reachedEnd(_ source: AVPlayerItem?, onClose: @escaping () -> Void) {
        guard let source, source === player.currentItem, ready, !awaitingSeek else { return }
        sample()
        if clock.prematureEnd {
            fail("영상이 끝나기 전에 연결이 끊겼습니다.")
            return
        }
        clock.finish()
        close(onClose)
    }

    func failedToEnd(_ source: AVPlayerItem?) {
        guard let source, source === player.currentItem else { return }
        fail("서버 연결이 끊겼습니다. 현재 위치에서 다시 시도해 주세요.")
    }

    private func fail(_ message: String) {
        guard !closing else { return }
        failure = message
        loading = false
        playing = false
        retire()
        UIApplication.shared.isIdleTimerDisabled = previouslyPreventedSleep
    }

    /// Serialize final and periodic writes across stream changes. A stale packet for the
    /// previous session must never overwrite the next session's position.
    private func enqueue(_ state: String) {
        guard let stream, clock.watchedMS > 0 else { return }
        let sample = clock
        let previous = progressTask
        lastReport = now
        reportID += 1
        let id = reportID
        progressTask = Task { [weak self, client] in
            await previous?.value
            do {
                try await client.report(stream, positionMS: sample.positionMS, durationMS: sample.durationMS,
                                        watchedMS: sample.watchedMS, state: state)
                self?.savingFailed = false
            } catch {
                self?.savingFailed = true
            }
            if self?.reportID == id { self?.progressTask = nil }
        }
    }

    private func retire() {
        generation += 1
        seekID += 1
        prepareTask?.cancel()
        prepareTask = nil
        player.pause()
        sample()
        if ready {
            enqueue(clock.completed ? "completed_candidate" : "stopped")
        }
        if let stream {
            let pending = progressTask
            Task { [client] in
                await pending?.value
                await client.stop(stream)
            }
        }
        stream = nil
        awaitingSeek = false
        ready = false
        picture.detach()
        captions.detach()
        player.currentItem?.cancelPendingSeeks()
        player.replaceCurrentItem(with: nil)
    }

    func close(_ onClose: @escaping () -> Void) {
        guard !closing else { return }
        releasePlayer()
        // Give the home refresh a chance to observe the final write. A server timeout
        // must not trap the viewer in the player.
        guard progressTask != nil else { onClose(); return }
        Task {
            let deadline = now + 1.2
            while progressTask != nil && now < deadline {
                try? await Task.sleep(nanoseconds: 50_000_000)
            }
            onClose()
        }
    }

    func releasePlayer() {
        guard started && !closing else { return }
        closing = true
        retire()
        UIApplication.shared.isIdleTimerDisabled = previouslyPreventedSleep
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }
}
