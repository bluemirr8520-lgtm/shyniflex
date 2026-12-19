import Foundation

struct Session: Codable, Hashable, Sendable {
    var server: URL
    var token: String
    var username: String
    var deviceID: String
}

enum ShyniError: LocalizedError {
    case invalidAddress, invalidResponse, unauthorized, otpRequired, server(String)

    var errorDescription: String? {
        switch self {
        case .invalidAddress: return "https로 시작하는 Shyni 서버 주소와 포트를 확인해 주세요."
        case .invalidResponse: return "서버에서 필요한 정보를 받지 못했습니다."
        case .unauthorized: return "로그인 정보가 유효하지 않습니다. 다시 로그인해 주세요."
        case .otpRequired: return "인증 앱에 표시된 코드를 입력해 주세요."
        case .server(let message): return message
        }
    }
}

struct Library: Identifiable, Hashable, Sendable {
    var id: Int
    var title: String
    var type: String
}

struct Media: Hashable, Identifiable, Sendable {
    var id: Int
    var libraryID: Int
    var title: String
    var type: String
    var viewItemID: Int? = nil
    var showID: Int? = nil
    var partID: Int? = nil
    var showTitle: String? = nil
    var summary: String = ""
    var poster: String? = nil
    var backdrop: String? = nil
    var year: Int? = nil
    var season: Int? = nil
    var episode: Int? = nil
    var durationMS: Int = 0
    var resumeMS: Int = 0
    var watched: Bool = false
    var language: String? = nil

    var playable: Bool { type == "movie" || type == "episode" }
    var displayTitle: String {
        if let showTitle, !showTitle.isEmpty, type == "episode" || type == "season" { return showTitle }
        return title
    }
    var episodeLabel: String {
        [season.map { "S\($0)" }, episode.map { "E\($0)" }].compactMap { $0 }.joined(separator: " ")
    }
    var key: String { "\(libraryID)-\(type)-\(id)-\(viewItemID ?? 0)-\(partID ?? 0)" }
    var canResume: Bool { playable && resumeMS > 0 && !watched }
    var fraction: Double { durationMS > 0 ? min(1, max(0, Double(resumeMS) / Double(durationMS))) : 0 }
    var descriptor: String {
        [episodeLabel, year.map(String.init) ?? "", durationMS >= 60_000 ? "\(durationMS / 60_000)분" : ""]
            .filter { !$0.isEmpty }.joined(separator: "  ·  ")
    }
    var remaining: String {
        let rest = max(0, durationMS - resumeMS)
        guard canResume, rest > 0 else { return "" }
        return rest < 60_000 ? "1분 미만 남음" : "\((rest - 1) / 60_000 + 1)분 남음"
    }
}

enum VideoQuality: Int, CaseIterable, Identifiable, Sendable {
    case original = 0, low = 480, medium = 720, high = 1080
    var id: Int { rawValue }
    var title: String { self == .original ? "원본" : "\(rawValue)p" }
}

struct SubtitleSource: Identifiable, Hashable, Sendable {
    var id: Int
    var title: String
    var language: String?
    var url: URL
    var format: String
}

struct Stream: Sendable {
    var url: URL
    var item: Media
    var partID: Int
    var sessionID: String
    var progressToken: String?
    var decision: String
    var quality: VideoQuality
    var durationMS: Int
    var offsetMS: Int
    var subtitles: [SubtitleSource]
    var transcodeID: String? = nil
    var transcodeTicket: String? = nil
    var audioLanguage: String? = nil
}
