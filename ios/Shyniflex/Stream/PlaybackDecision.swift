import Foundation
import CoreFoundation

typealias PlaybackJSON = [String: Any]

extension Dictionary where Key == String, Value == Any {
    func playbackText(_ key: String) -> String? {
        guard let value = self[key] as? String,
              !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return value
    }

    func playbackInteger(_ key: String) -> Int? {
        if let raw = self[key] as? String { return Int(raw) }
        guard let number = self[key] as? NSNumber,
              CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
        return Int(number.stringValue)
    }

    func requireMatch(_ key: String, _ expected: Int) throws {
        guard let raw = self[key], !(raw is NSNull) else { return }
        guard playbackInteger(key) == expected else { throw ShyniError.invalidResponse }
    }
}

/// The server authorizes a physical part and a library view together. A capability
/// from one decision must never be reused for a different episode, part or view.
struct PlaybackSelection {
    let item: Media
    let partID: Int
    let context: String?
    let audioIndex: Int?
    let audioLanguage: String?
    let quality: VideoQuality

    init(_ result: PlaybackJSON, item: Media, requested: VideoQuality) throws {
        guard let selected = result["selected"] as? PlaybackJSON else {
            throw ShyniError.server("이 작품에 재생할 수 있는 파일이 없습니다.")
        }
        guard let part = selected.playbackInteger("part_id"), part > 0,
              item.partID == nil || item.partID == part else {
            throw ShyniError.server("재생 파일이 변경됐습니다. 작품 정보를 다시 불러오세요.")
        }
        try result.requireMatch("library_view_id", item.libraryID)
        try selected.requireMatch("metadata_item_id", item.id)
        var authorized = item
        // The current view item can change when the server rebuilds a library.
        if let view = result["view_item_id"], !(view is NSNull) {
            guard let id = result.playbackInteger("view_item_id"), id > 0 else {
                throw ShyniError.invalidResponse
            }
            authorized.viewItemID = id
        }
        authorized.partID = part
        if let duration = selected.playbackInteger("duration_ms"), duration > 0 {
            authorized.durationMS = duration
        } else if let seconds = selected["duration_sec"].flatMap({ Double(String(describing: $0)) }),
                  let duration = Int(exactly: (seconds * 1000).rounded()), duration > 0 {
            authorized.durationMS = duration
        }

        self.item = authorized
        partID = part
        context = result.playbackText("playback_context_token")
        let conversion = result["transcode"] as? PlaybackJSON
        audioIndex = (result.playbackInteger("selected_audio_stream_index") ??
                      conversion?.playbackInteger("audio_stream_index")).flatMap { $0 >= 0 ? $0 : nil }
        audioLanguage = result.playbackText("selected_audio_language")

        if requested != .original {
            // A cellular 480p request must never silently open the full original.
            quality = requested
        } else if conversion == nil && (result.playbackText("decision") ?? "direct_play") == "direct_play"
                    && Self.canPlayDirectly(selected) {
            quality = .original
        } else {
            let height = conversion?.playbackInteger("max_height") ?? 1080
            quality = height <= 480 ? .low : (height <= 720 ? .medium : .high)
        }
    }

    private static func canPlayDirectly(_ selected: PlaybackJSON) -> Bool {
        // A missing probe is not a reason to start an expensive conversion.
        func supports(_ key: String, _ allowed: Set<String>) -> Bool {
            guard let value = selected.playbackText(key)?.lowercased() else { return true }
            return value.split(separator: ",").contains { allowed.contains(String($0)) }
        }
        return supports("container", ["mp4", "mov", "m4v", "qt"]) &&
            supports("video_codec", ["h264", "avc", "avc1", "hevc", "h265", "hvc1", "hev1", "mpeg4"]) &&
            supports("audio_codec", ["aac", "mp3", "alac", "ac3", "ac-3", "eac3", "ec-3", "e-ac-3"])
    }

    static func request(_ item: Media, deviceID: String, sessionID: String) throws -> PlaybackJSON {
        guard item.playable, item.id > 0, item.libraryID > 0,
              let view = item.viewItemID, view > 0 else {
            throw ShyniError.server("영화 또는 회차의 라이브러리 정보가 없습니다. 목록을 다시 불러오세요.")
        }

        let profile: PlaybackJSON = [
            "device": "ios", "direct_play": true, "max_video_width": 3840, "max_video_height": 2160,
            "video_codecs": ["h264", "hevc", "mpeg4"],
            "audio_codecs": ["aac", "ac3", "eac3", "mp3", "alac"],
            "containers": ["mp4", "mov", "m4v"]
        ]
        var body: PlaybackJSON = [
            "library_view_id": item.libraryID, "view_item_id": view,
            "client_session_id": sessionID, "client_app": "ios", "platform": "mobile",
            "device_id": deviceID, "client_profile": profile
        ]
        // The height cap belongs to HLS output, not source selection. Restricting
        // source selection to 480p would exclude works with only an HD original.
        if let id = item.partID {
            guard id > 0 else { throw ShyniError.invalidResponse }
            body["part_id"] = id
        } else {
            body["metadata_item_id"] = item.id
        }
        return body
    }
}
