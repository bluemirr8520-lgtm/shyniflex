import Foundation

extension ShyniClient {
    /// Source subtitles stay on the full-file clock even when an HLS session
    /// starts halfway through a movie. The video conversion ticket is never
    /// accepted as a substitute for the original part's subtitle grant.
    func subtitleTracks(for stream: Stream) async throws -> [SubtitleSource] {
        let scope = try playbackScope(stream.item, context: stream.progressToken)
        let root = try await json("/subtitles/\(stream.partID)", query: scope)
        let rows = (root["subtitles"] ?? root["items"] ?? root["results"]) as? [PlaybackJSON] ?? []
        var seen = Set<Int>()
        let tracks = rows.compactMap { row -> (Int, PlaybackJSON)? in
            guard let id = row.playbackInteger("id"), id > 0,
                  (row["playable"] as? Bool) != false,
                  !["pgs", "hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "vobsub"]
                    .contains(row.playbackText("format")?.lowercased() ?? ""),
                  seen.insert(id).inserted else { return nil }
            return (id, row)
        }
        guard !tracks.isEmpty else { return [] }

        let ticket: String
        if stream.quality == .original,
           let current = URLComponents(url: stream.url, resolvingAgainstBaseURL: false),
           current.percentEncodedPath == "/stream/\(stream.partID)",
           let value = current.queryItems?.first(where: { $0.name == "ticket" })?.value,
           !value.isEmpty {
            ticket = value
        } else {
            ticket = try await playbackTicket(item: stream.item, partID: stream.partID,
                                              context: stream.progressToken, convert: false)
        }
        var query = scope
        query["ticket"] = ticket
        return try tracks.map { id, row in
            let language = row.playbackText("lang_code") ?? row.playbackText("language")
            let title = row.playbackText("label") ?? row.playbackText("display_name") ??
                row.playbackText("title") ?? language ?? "자막 \(id)"
            let format = row.playbackText("format")?.lowercased() ?? ""
            let raw = row.playbackText("source")?.lowercased() == "external" &&
                ["srt", "subrip", "vtt", "webvtt"].contains(format)
            let address = try url(raw ? "/subtitles/raw/\(id)" : "/subtitles/track/\(id).vtt", query: query)
            return SubtitleSource(id: id, title: title, language: language, url: address, format: raw ? format : "vtt")
        }
    }

    func subtitleText(_ track: SubtitleSource) async throws -> String {
        guard track.id > 0, var address = URLComponents(url: track.url, resolvingAgainstBaseURL: false)
        else { throw ShyniError.invalidResponse }
        let convertedPath = "/subtitles/track/\(track.id).vtt"
        let raw = address.percentEncodedPath == "/subtitles/raw/\(track.id)"
        guard raw || address.percentEncodedPath == convertedPath else { throw ShyniError.invalidResponse }
        func read(_ endpoint: URL) async throws -> String? {
            let bytes = try await data(endpoint, authenticated: false, limit: 8 * 1024 * 1024)
            guard let text = String(data: bytes, encoding: .utf8),
                  text.contains("-->") || text.contains("WEBVTT") else { return nil }
            return text.trimmingCharacters(in: CharacterSet(charactersIn: "\u{FEFF}"))
        }
        do {
            if let text = try await read(track.url) { return text }
        } catch let error as ShyniHTTPError where raw && [400, 404, 415, 422].contains(error.status) {
            // This server cannot deliver an original text file for this format.
        }
        if raw {
            // The converter also handles older Korean subtitle encodings.
            address.percentEncodedPath = convertedPath
            if let fallback = address.url, let text = try await read(fallback) { return text }
        }
        throw ShyniError.server("이 자막을 읽지 못했습니다. 다른 자막을 선택하세요.")
    }
}
