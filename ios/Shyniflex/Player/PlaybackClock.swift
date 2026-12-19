import Foundation

/// The server's position includes any skipped material. Its watched counter instead measures
/// active wall time in this playback session, excluding seeks, stalls, pauses and preparation.
struct PlaybackClock {
    let offsetMS: Int
    private(set) var durationMS: Int
    private(set) var positionMS: Int
    private(set) var watchedMS = 0
    private(set) var completed = false
    private var runningSince: TimeInterval?
    private var advanced = false

    init(startMS: Int, durationMS: Int, offsetMS: Int = 0) {
        self.offsetMS = max(0, offsetMS)
        self.durationMS = max(0, durationMS)
        positionMS = max(self.offsetMS, startMS)
    }

    static func milliseconds(_ seconds: Double) -> Int? {
        guard seconds.isFinite, seconds >= 0, seconds < Double(Int.max / 2000) else { return nil }
        return Int((seconds * 1000).rounded())
    }

    // An EVENT playlist reports only the encoded part of the file so far.
    mutating func useOriginalDuration(_ seconds: Double) {
        if let ms = Self.milliseconds(seconds), ms > 0 { durationMS = ms }
    }

    mutating func discontinuity(to ms: Int) {
        positionMS = max(0, ms)
        runningSince = nil
        advanced = false
    }

    /// Completion is sticky, but restoring or scrubbing directly beyond the threshold never earns it.
    mutating func observe(seconds: Double, playing: Bool, now: TimeInterval) {
        guard let localMS = Self.milliseconds(seconds), localMS <= Int.max - offsetMS else {
            runningSince = nil
            return
        }
        let next = durationMS > 0 ? min(durationMS, offsetMS + localMS) : offsetMS + localMS
        if let start = runningSince, now > start, next > positionMS {
            // Ignore large jumps without playback samples (app suspension, system seek, etc).
            let elapsed = now - start
            if elapsed <= 3, Double(next - positionMS) <= elapsed * 2_000 + 750 {
                watchedMS += Int((elapsed * 1000).rounded())
                advanced = true
                if durationMS > 0 {
                    let threshold = durationMS - durationMS / 20
                    if positionMS < threshold && next >= threshold { completed = true }
                }
            }
        }
        positionMS = next
        runningSince = playing ? now : nil
    }

    mutating func finish() {
        if advanced && durationMS > 0 && positionMS >= durationMS - durationMS / 20 {
            completed = true
        }
        runningSince = nil
    }

    var prematureEnd: Bool {
        durationMS > 0 && durationMS - positionMS > min(5_000, durationMS / 20)
    }

    static func timeLabel(_ ms: Int) -> String {
        let seconds = max(ms, 0) / 1000
        if seconds >= 3600 {
            return String(format: "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        }
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }
}
