import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import Shyniflex

/// Every request is intercepted in this ephemeral session. The app must use
/// short-lived grants on media routes and keep the account on control routes.
private final class PlaybackURLStub: URLProtocol {
    static let lease = "00112233445566778899aabbccddeeff"

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    private func jsonBody() throws -> [String: Any] {
        var bytes = request.httpBody ?? Data()
        if bytes.isEmpty, let input = request.httpBodyStream {
            input.open()
            defer { input.close() }
            var chunk = [UInt8](repeating: 0, count: 4096)
            while true {
                let count = input.read(&chunk, maxLength: 4096)
                if count <= 0 { break }
                bytes.append(contentsOf: chunk.prefix(count))
            }
        }
        return try XCTUnwrap(JSONSerialization.jsonObject(with: bytes) as? [String: Any])
    }

    override func startLoading() {
        do {
            let url = try XCTUnwrap(request.url)
            let fields = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
            func query(_ name: String) -> String? { fields.first { $0.name == name }?.value }
            let path = url.path
            let base = "/transcode/hls/\(Self.lease)"
            let ticketOnly = path.hasPrefix("/transcode/") || path.hasPrefix("/subtitles/raw/") || path.hasSuffix(".vtt")
            XCTAssertFalse(url.absoluteString.contains("private-account-token"))
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"),
                           ticketOnly ? nil : "Bearer private-account-token")
            var object: [String: Any] = [:]
            var text: String?
            var code = 200
            switch path {
            case "/playback/decision":
                let body = try jsonBody()
                XCTAssertEqual(body["platform"] as? String, "mobile")
                XCTAssertEqual(body["client_app"] as? String, "ios")
                XCTAssertEqual(body["metadata_item_id"] as? Int, 72)
                XCTAssertEqual(body["view_item_id"] as? Int, 45)
                XCTAssertNil(body["max_video_height"])
                object = [
                    "selected": ["part_id": 90, "duration_sec": 123.5, "container": "mp4",
                                 "video_codec": "h264", "audio_codec": "aac"] as [String: Any],
                    "selected_audio_stream_index": 0, "selected_audio_language": "en",
                    "playback_context_token": "context+1", "library_view_id": 9, "view_item_id": 46,
                    "decision": "direct_play"
                ]
            case "/stream-ticket/90":
                XCTAssertEqual(query("playback_context_token"), "context+1")
                object = ["ticket": "text+media", "part_id": 90, "library_view_id": 9, "view_item_id": 46]
            case "/playback/transcode-ticket/90":
                XCTAssertEqual(query("playback_context_token"), "context+1")
                XCTAssertEqual(query("mode"), "video")
                object = ["ticket": "video-only", "mode": "video", "library_view_id": 9, "view_item_id": 46]
            case "/transcode/90/hls":
                XCTAssertEqual(request.httpMethod, "POST")
                XCTAssertEqual(query("ticket"), "video-only")
                XCTAssertEqual(query("segment_format"), "mpegts")
                XCTAssertEqual(query("max_height"), "480")
                XCTAssertEqual(query("audio_stream_index"), "0")
                XCTAssertEqual(query("start_ms"), "65000")
                XCTAssertNotNil(query("client_session_id"))
                let foreign = url.host == "invalid.shyni.test"
                object = ["session_id": Self.lease, "start_ms": 65_000, "segment_format": "mpegts",
                          "playlist": (foreign ? "https://untrusted.test" : "") + base + "/index.m3u8"]
            case base + "/index.m3u8":
                XCTAssertEqual(request.httpMethod, "GET")
                XCTAssertEqual(query("ticket"), "video-only")
                text = "#EXTM3U\n"
            case base:
                XCTAssertEqual(request.httpMethod, "DELETE")
                XCTAssertEqual(query("ticket"), "video-only")
                code = 204
            case "/subtitles/90":
                object = ["subtitles": [
                    ["id": 3, "format": "pgs"],
                    ["id": 5, "lang_code": "ko", "label": "한국어", "format": "srt", "source": "external"],
                    ["id": 5, "format": "ass"],
                    ["id": 6, "lang_code": "en", "format": "srt", "source": "external"],
                    ["id": 9, "playable": false]
                ] as [[String: Any]]]
            case "/subtitles/raw/5":
                XCTAssertEqual(query("ticket"), "text+media")
                code = 415
            case "/subtitles/raw/6":
                XCTAssertEqual(query("ticket"), "text+media")
                text = "1\n00:01:07,000 --> 00:01:09,000\nHello\n"
            case "/subtitles/track/5.vtt":
                XCTAssertEqual(query("ticket"), "text+media")
                text = "\u{FEFF}WEBVTT\n\n00:01:07.000 --> 00:01:09.000\n대사\n"
            case "/playback/progress":
                let body = try jsonBody()
                XCTAssertEqual(body["part_id"] as? Int, 90)
                XCTAssertEqual(body["view_item_id"] as? Int, 46)
                XCTAssertEqual(body["playback_context_token"] as? String, "context+1")
                XCTAssertEqual(body["position_ms"] as? Int, 75_500)
                XCTAssertEqual(body["duration_ms"] as? Int, 123_500)
                XCTAssertEqual(body["watched_ms"] as? Int, 46_000)
                XCTAssertEqual(body["decision"] as? String, "video_transcode")
                XCTAssertEqual(body["delivery_mode"] as? String, "server_proxy")
                XCTAssertEqual(body["completion_eligible"] as? Bool, false)
                object = ["ok": true]
            default:
                XCTFail("Unexpected playback route: \(path)")
                code = 404
            }
            let response = try XCTUnwrap(HTTPURLResponse(url: url, statusCode: code, httpVersion: nil, headerFields: nil))
            let bytes = try text.map { Data($0.utf8) } ?? JSONSerialization.data(withJSONObject: object)
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            if code != 204 { client?.urlProtocol(self, didLoad: bytes) }
            client?.urlProtocolDidFinishLoading(self)
        } catch {
            client?.urlProtocol(self, didFailWithError: error)
        }
    }
}

final class PlaybackAPITests: XCTestCase {
    private let item = Media(id: 72, libraryID: 9, title: "첫 회", type: "episode", viewItemID: 45)

    private func makeClient(host: String = "shyni.test") throws -> ShyniClient {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [PlaybackURLStub.self]
        let origin = try XCTUnwrap(URL(string: "https://\(host):8443"))
        let account = Session(server: origin, token: "private-account-token", username: "demo", deviceID: "iphone")
        return ShyniClient(session: account, configuration: configuration)
    }

    func testOriginalUsesTicketWithoutCredentialsAndKeepsFullClock() async throws {
        let client = try makeClient()
        let stream = try await client.prepare(item, quality: .original, startMS: 65_000)
        XCTAssertEqual(stream.url.path, "/stream/90")
        XCTAssertEqual(stream.url.query, "ticket=text%2Bmedia")
        XCTAssertEqual(stream.offsetMS, 0)
        XCTAssertEqual(stream.durationMS, 123_500)
        XCTAssertEqual(stream.item.viewItemID, 46)
        XCTAssertEqual(stream.audioLanguage, "en")
        XCTAssertNil(stream.transcodeID)
        await client.stop(stream)
    }

    func testCellularPlaybackUsesCappedHLSAndSeparateSubtitleTicket() async throws {
        let client = try makeClient()
        let stream = try await client.prepare(item, quality: .low, startMS: 65_000)
        XCTAssertEqual(stream.offsetMS, 65_000)
        XCTAssertEqual(stream.quality, .low)
        XCTAssertEqual(stream.transcodeID, PlaybackURLStub.lease)
        XCTAssertEqual(stream.url.path, "/transcode/hls/\(PlaybackURLStub.lease)/index.m3u8")
        XCTAssertEqual(stream.url.query, "ticket=video-only")
        let tracks = try await client.subtitleTracks(for: stream)
        XCTAssertEqual(tracks.map(\.id), [5, 6])
        let track = try XCTUnwrap(tracks.first)
        XCTAssertEqual(track.language, "ko")
        let text = try await client.subtitleText(track)
        XCTAssertTrue(text.hasPrefix("WEBVTT"))
        XCTAssertTrue(text.contains("대사"))
        let direct = try XCTUnwrap(tracks.last)
        let srt = try await client.subtitleText(direct)
        XCTAssertTrue(srt.contains("Hello"))
        await client.touch(stream)
        try await client.report(stream, positionMS: 75_500, durationMS: 13_000, watchedMS: 46_000, state: "stopped")
        await client.stop(stream)
    }

    func testRejectsForeignPlaylistBeforeAttachingVideoTicket() async throws {
        let client = try makeClient(host: "invalid.shyni.test")
        do {
            _ = try await client.prepare(item, quality: .low, startMS: 65_000)
            XCTFail("Must reject a playlist from another origin")
        } catch ShyniError.invalidAddress {}
    }

    func testOnlyPlayedCrossingAt95PercentCanComplete() async throws {
        let client = try makeClient()
        let stream = try await client.prepare(item, quality: .original, startMS: 0)
        func report(_ position: Int, _ state: String) throws -> [String: Any] {
            try client.progressReport(stream, positionMS: position, durationMS: 123_500, watchedMS: 46_000, state: state)
        }
        let before = try report(117_324, "completed_candidate")
        XCTAssertEqual(before["completion_eligible"] as? Bool, false)
        XCTAssertEqual(before["state"] as? String, "stopped")
        let sought = try report(117_325, "paused")
        XCTAssertEqual(sought["completion_eligible"] as? Bool, false)
        let crossed = try report(117_325, "completed_candidate")
        XCTAssertEqual(crossed["completion_eligible"] as? Bool, true)
        XCTAssertEqual(crossed["state"] as? String, "completed_candidate")
    }

    func testIncompatibleOriginalAndMismatchedPartOrLibrary() throws {
        let selected: [String: Any] = ["part_id": 90, "container": "mkv", "video_codec": "hevc"]
        let response: [String: Any] = ["selected": selected, "library_view_id": 9]
        let choice = try PlaybackSelection(response, item: item, requested: .original)
        XCTAssertEqual(choice.quality, .high)
        var other = item
        other.libraryID = 10
        XCTAssertThrowsError(try PlaybackSelection(response, item: other, requested: .original))
        other = item
        other.partID = 91
        XCTAssertThrowsError(try PlaybackSelection(response, item: other, requested: .low))
    }
}
