import Foundation

struct CaptionTimeline: Sendable {
    private struct Cue: Sendable {
        let start: Int
        let end: Int
        let text: String
    }

    private let cues: [Cue]
    private let lastEnds: [Int]
    var isEmpty: Bool { cues.isEmpty }

    /// Accept WebVTT returned by the server and sidecar SubRip. Do not render arbitrary HTML.
    init(_ document: String) {
        let input = document.replacingOccurrences(of: "\u{feff}", with: "")
            .replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        var parsed: [Cue] = []
        var header: (Int, Int)?
        var lines: [String] = []
        var skip = false
        func finishBlock() {
            if let (start, end) = header {
                let text = Self.clean(lines.joined(separator: "\n"))
                if !text.isEmpty { parsed.append(Cue(start: start, end: end, text: text)) }
            }
            header = nil
            lines = []
            skip = false
        }

        for line in input.split(separator: "\n", omittingEmptySubsequences: false) {
            let text = line.trimmingCharacters(in: .whitespaces)
            if parsed.count >= 30_000 || Task.isCancelled { break }
            if text.isEmpty { finishBlock(); continue }
            if skip { continue }
            if header == nil && (text == "NOTE" || text.hasPrefix("NOTE ") || text == "STYLE" || text == "REGION") {
                skip = true
                continue
            }
            if let arrow = text.range(of: "-->") {
                let left = text[..<arrow.lowerBound].trimmingCharacters(in: .whitespaces)
                let right = text[arrow.upperBound...].split(whereSeparator: { $0.isWhitespace }).first
                if let start = Self.time(left), let right, let end = Self.time(String(right)), end > start {
                    if header != nil { finishBlock() }
                    header = (start, end)
                }
            } else if header != nil && lines.count < 8 {
                lines.append(String(text.prefix(512)))
            }
        }
        finishBlock()
        let sorted = parsed.sorted { $0.start < $1.start }
        var last = 0
        cues = sorted
        lastEnds = sorted.map { last = max(last, $0.end); return last }
    }

    private static func time(_ text: String) -> Int? {
        let parts = text.replacingOccurrences(of: ",", with: ".").split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 2 || parts.count == 3,
              let minutes = Int(parts[parts.count - 2]), (0..<60).contains(minutes),
              let seconds = Double(parts[parts.count - 1]), (0..<60).contains(seconds) else { return nil }
        let hours = parts.count == 3 ? (Int(parts[0]) ?? -1) : 0
        guard (0...999).contains(hours) else { return nil }
        return (hours * 3600 + minutes * 60) * 1000 + Int((seconds * 1000).rounded())
    }

    private static let tags = try? NSRegularExpression(pattern: #"<[^>]*>|\{\\[^}]*\}"#)
    private static func clean(_ value: String) -> String {
        let spaced = value.replacingOccurrences(of: "<br>", with: "\n", options: .caseInsensitive)
            .replacingOccurrences(of: "<br/>", with: "\n", options: .caseInsensitive)
        let plain = tags?.stringByReplacingMatches(in: spaced, range: NSRange(spaced.startIndex..., in: spaced), withTemplate: "") ?? spaced
        return plain.replacingOccurrences(of: "&lt;", with: "<").replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "&nbsp;", with: " ").replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#39;", with: "'").replacingOccurrences(of: "&amp;", with: "&")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func text(at ms: Int) -> String {
        var low = 0
        var high = cues.count
        while low < high {
            let mid = (low + high) / 2
            if cues[mid].start <= ms { low = mid + 1 } else { high = mid }
        }
        var active: [String] = []
        var index = low - 1
        while index >= 0 && lastEnds[index] > ms && active.count < 4 {
            let cue = cues[index]
            if cue.end > ms { active.append(cue.text) }
            index -= 1
        }
        return active.reversed().joined(separator: "\n")
    }

    static func korean(_ identifier: String?) -> Bool {
        guard let identifier else { return false }
        let value = identifier.lowercased().trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "_", with: "-")
        return ["ko", "kor", "korean", "한국어"].contains(value) || value.hasPrefix("ko-") || value.hasPrefix("kor-")
    }
}
