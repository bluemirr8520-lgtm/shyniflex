import Foundation

private struct HLSLease: Sendable {
    let id: String
    let playlist: String?
    let start: Int?
    let format: String?

    static func valid(_ id: String) -> Bool {
        id.utf8.count == 32 && id.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    init(_ response: PlaybackJSON) throws {
        guard let id = response.playbackText("session_id"), Self.valid(id) else {
            throw ShyniError.invalidResponse
        }
        self.id = id
        playlist = response.playbackText("playlist")
        start = response.playbackInteger("start_ms")
        format = response.playbackText("segment_format")
    }

    func address(on client: ShyniClient, ticket: String, offset: Int) throws -> URL {
        guard let playlist, start == offset, format == "mpegts" || format == "fmp4" else {
            throw ShyniError.invalidResponse
        }
        // Validate the unsigned playlist first, then mint a ticketed local URL.
        let target = try client.url(playlist)
        guard let parts = URLComponents(url: target, resolvingAgainstBaseURL: false),
              parts.query == nil,
              ["/transcode/hls/\(id)/index.m3u8", "/transcode/hls/\(id)/master.m3u8"].contains(parts.percentEncodedPath)
        else { throw ShyniError.invalidResponse }
        return try client.url(parts.percentEncodedPath, query: ["ticket": ticket])
    }
}

extension ShyniClient {
    func prepare(_ item: Media, quality: VideoQuality, startMS: Int) async throws -> Stream {
        let sessionID = UUID().uuidString
        let request = try PlaybackSelection.request(item, deviceID: session.deviceID, sessionID: sessionID)
        let response = try await json("/playback/decision", method: "POST", body: request)
        let choice = try PlaybackSelection(response, item: item, requested: quality)
        let convert = choice.quality != .original
        let ticket = try await playbackTicket(item: choice.item, partID: choice.partID,
                                              context: choice.context, convert: convert)
        let duration = choice.item.durationMS
        let offset = startMS < 0 || (duration > 0 && startMS >= duration) ? 0 : startMS
        let address: URL
        var leaseID: String?

        if convert {
            var query = [
                "ticket": ticket, "mode": "video", "segment_format": "mpegts",
                "start_ms": String(offset), "client_session_id": sessionID,
                "max_height": String(choice.quality.rawValue)
            ]
            if let index = choice.audioIndex { query["audio_stream_index"] = String(index) }
            let lease = try await createLease(partID: choice.partID, query: query)
            do {
                try Task.checkCancellation()
                address = try lease.address(on: self, ticket: ticket, offset: offset)
                leaseID = lease.id
            } catch {
                await releaseLease(lease.id, ticket: ticket)
                throw error
            }
        } else {
            address = try url("/stream/\(choice.partID)", query: ["ticket": ticket])
        }

        // Subtitle discovery is deferred so a slow extraction cannot delay the first frame.
        return Stream(url: address, item: choice.item, partID: choice.partID, sessionID: sessionID,
                      progressToken: choice.context, decision: convert ? "video_transcode" : "direct_play",
                      quality: choice.quality, durationMS: duration, offsetMS: convert ? offset : 0,
                      subtitles: [], transcodeID: leaseID, transcodeTicket: convert ? ticket : nil,
                      audioLanguage: choice.audioLanguage)
    }

    func playbackScope(_ item: Media, context: String?) throws -> [String: String] {
        if let context, !context.isEmpty { return ["playback_context_token": context] }
        guard item.libraryID > 0, let view = item.viewItemID, view > 0 else { throw ShyniError.invalidResponse }
        return ["library_view_id": String(item.libraryID), "view_item_id": String(view)]
    }

    func playbackTicket(item: Media, partID: Int, context: String?, convert: Bool) async throws -> String {
        var query = try playbackScope(item, context: context)
        let route = convert ? "/playback/transcode-ticket/\(partID)" : "/stream-ticket/\(partID)"
        if convert { query["mode"] = "video" }
        let result = try await json(route, method: "POST", query: query, body: [:])
        try result.requireMatch("library_view_id", item.libraryID)
        try result.requireMatch("part_id", partID)
        if let view = item.viewItemID { try result.requireMatch("view_item_id", view) }
        if convert, let mode = result.playbackText("mode"), mode != "video" { throw ShyniError.invalidResponse }
        guard let ticket = result.playbackText("ticket") else { throw ShyniError.invalidResponse }
        return ticket
    }

    private func createLease(partID: Int, query: [String: String]) async throws -> HLSLease {
        // A cancelled HTTP POST can still have started an encoder. Retain its
        // response so a late session is closed, even when the screen is gone.
        try Task.checkCancellation()
        return try await Task {
            let created = try await json("/transcode/\(partID)/hls", method: "POST",
                                         query: query, body: [:], authenticated: false)
            return try HLSLease(created)
        }.value
    }

    private func releaseLease(_ id: String, ticket: String) async {
        guard HLSLease.valid(id), !ticket.isEmpty else { return }
        await Task {
            _ = try? await json("/transcode/hls/\(id)", method: "DELETE",
                                query: ["ticket": ticket], authenticated: false)
        }.value
    }

    func stop(_ stream: Stream) async {
        guard let id = stream.transcodeID, let ticket = stream.transcodeTicket else { return }
        await releaseLease(id, ticket: ticket)
    }

    func touch(_ stream: Stream) async {
        guard let id = stream.transcodeID, HLSLease.valid(id),
              let ticket = stream.transcodeTicket, !ticket.isEmpty else { return }
        // A paused player may stop reading segments and still need the server lease.
        guard let playlist = try? url("/transcode/hls/\(id)/index.m3u8", query: ["ticket": ticket]) else { return }
        _ = try? await data(playlist, authenticated: false, limit: 512 * 1024)
    }

    func report(_ stream: Stream, positionMS: Int, durationMS: Int, watchedMS: Int, state: String) async throws {
        let body = try progressReport(stream, positionMS: positionMS, durationMS: durationMS,
                                      watchedMS: watchedMS, state: state)
        try await json("/playback/progress", method: "POST", body: body)
    }

    func progressReport(_ stream: Stream, positionMS: Int, durationMS: Int,
                        watchedMS: Int, state: String) throws -> PlaybackJSON {
        guard ["playing", "paused", "buffering", "stopped", "completed_candidate"].contains(state),
              let view = stream.item.viewItemID, view > 0 else { throw ShyniError.invalidResponse }
        // A growing HLS playlist's duration is a partial window. Never report
        // completion against its much shorter clock.
        let duration = stream.quality == .original && durationMS > 0 ? durationMS : max(0, stream.durationMS)
        let position = duration > 0 ? min(duration, max(0, positionMS)) : max(0, positionMS)
        // Only the playback clock can say that the boundary was reached by playing, not seeking.
        let eligible = state == "completed_candidate" && watchedMS > 0 &&
            duration > 0 && position >= duration - duration / 20
        var body: PlaybackJSON = [
            "part_id": stream.partID, "metadata_item_id": stream.item.id,
            "library_view_id": stream.item.libraryID, "view_item_id": view,
            "client_session_id": stream.sessionID, "device_id": session.deviceID,
            "delivery_mode": "server_proxy", "decision": stream.decision,
            "position_ms": position, "watched_ms": max(0, watchedMS),
            "state": state == "completed_candidate" && !eligible ? "stopped" : state,
            "completion_eligible": eligible
        ]
        if duration > 0 { body["duration_ms"] = duration }
        if let context = stream.progressToken { body["playback_context_token"] = context }
        return body
    }
}
