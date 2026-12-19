import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import Shyniflex

final class CatalogTests: XCTestCase {
    private let host = "https://shyni.example:8443"

    private var configuration: URLSessionConfiguration {
        let value = URLSessionConfiguration.ephemeral
        value.protocolClasses = [CatalogFixture.self]
        return value
    }

    private func client(_ id: String = "test") -> ShyniClient {
        let session = Session(server: URL(string: host)!, token: "fixture-token", username: "tester", deviceID: id)
        return ShyniClient(session: session, configuration: configuration)
    }

    @MainActor
    func testHomePreservesServerIdentityAndStartChoice() async throws {
        let browser = BrowserStore(client: client())
        await browser.refresh()
        XCTAssertFalse(browser.loading)
        XCTAssertNil(browser.failure)
        XCTAssertEqual(browser.rows[8]?.first?.title, "영화")
        XCTAssertEqual(browser.rows[9]?.first?.type, "show")
        XCTAssertEqual(browser.continuing.map(\.id), [24, 26])
        let card = try XCTUnwrap(browser.continuing.first)
        browser.play(card)
        XCTAssertEqual(browser.player?.startMS, 65_000)
        XCTAssertEqual(browser.player?.item.partID, 91)
        browser.player = nil
        browser.play(card, beginning: true)
        XCTAssertEqual(browser.player?.startMS, 0)
    }

    func testNormalizesOnlyHTTPSOriginsAndBlocksUntrustedArtwork() async throws {
        let base = try ShyniClient.normalizedServer("  \(host)/\n")
        XCTAssertEqual(base.absoluteString, host)
        for value in ["http://shyni.example", "https://u:p@shyni.example", "https://shyni.example/sub",
                      "https://shyni.example?token=a", "https://shyni.example#test", "https://shyni.example:0"] {
            XCTAssertThrowsError(try ShyniClient.normalizedServer(value))
        }
        let service = client()
        for address in ["//elsewhere.example/art", "https://shyni.example/art", "https://u@shyni.example:8443/art",
                        "http://shyni.example:8443/art", "/art#fragment"] {
            XCTAssertThrowsError(try service.url(address))
        }
        let ticket = try service.url("/media?signature=a%2Bb", query: ["q": " +&한"])
        XCTAssertTrue(ticket.absoluteString.contains("signature=a%2Bb&q=%20%2B%26"))
        let artwork = try await service.image("/art")
        XCTAssertEqual(String(decoding: artwork, as: UTF8.self), "image")
        do {
            _ = try await service.data(service.url("/art"), authenticated: true, limit: 1)
            XCTFail("Oversized data must not escape the client")
        } catch ShyniError.server(_) {}
    }

    func testLoginWithOTPAndCookieOnlyLogin() async throws {
        do {
            _ = try await ShyniClient.login(server: host, username: "  tester ", password: " p ",
                                            deviceID: "test", configuration: configuration)
            XCTFail("Challenge expected")
        } catch LoginChallenge.totp(let challenge) {
            XCTAssertEqual(challenge, "challenge")
            let session = try await ShyniClient.login(server: host, username: "tester", password: "",
                                                      deviceID: "test", challenge: challenge, code: " 123456 ",
                                                      configuration: configuration)
            XCTAssertEqual(session.token, "fixture-token")
            let authenticated = ShyniClient(session: session, configuration: configuration)
            let name = try await authenticated.me()
            XCTAssertEqual(name, "tester")
            try await authenticated.logout()
        }
        let cookie = try await ShyniClient.login(server: host, username: "tester", password: " p ",
                                                  deviceID: "cookies", configuration: configuration)
        XCTAssertEqual(cookie.token, "cookie:session=token")
        let cookieName = try await ShyniClient(session: cookie, configuration: configuration).me()
        XCTAssertEqual(cookieName, "tester")
    }

    func testForbiddenRedirectAndExpiredSession() async throws {
        do {
            _ = try await client().json("/redirect")
            XCTFail("Redirect requires a new server address")
        } catch let error as ShyniHTTPError { XCTAssertEqual(error.status, 302) }
        do {
            _ = try await client().json("/expired")
            XCTFail("An expired session must stop the request")
        } catch ShyniError.unauthorized {}
    }

    func testLocalLibrariesAndContinueUseServerIdentity() async throws {
        let service = client()
        let libraries = try await service.libraries()
        XCTAssertEqual(libraries.map(\.type), ["movie", "tv"])
        let recent = try await service.recent(libraries[0], limit: 1)
        XCTAssertEqual(recent.map(\.resumeMS), [75_500])
        let detail = try await service.detail(recent[0])
        XCTAssertEqual(detail.viewItemID, 514)
        XCTAssertEqual(detail.summary, "작품 설명")
        XCTAssertEqual(detail.durationMS, 3_600_000)
        let continuing = try await service.continueWatching()
        XCTAssertEqual(continuing.map(\.id), [24, 26])
        XCTAssertEqual(continuing.first?.displayTitle, "시리즈")
        XCTAssertEqual(continuing.first?.poster, "/poster")
        XCTAssertEqual(continuing.first?.episodeLabel, "S1 E1")
        XCTAssertEqual(continuing.first?.partID, 91)
        XCTAssertEqual(continuing.last?.resumeMS, 0)
    }

    func testSeriesPreservesScopeAndPagesEpisodeAndHistoryBatches() async throws {
        let service = client()
        let series = Media(id: 15, libraryID: 9, title: "시리즈", type: "show", language: "ko")
        let seasons = try await service.children(series)
        let season = try XCTUnwrap(seasons.first)
        XCTAssertEqual(season.showID, 15)
        let episodes = try await service.children(season)
        XCTAssertEqual(episodes.count, 101)
        XCTAssertEqual(episodes.first?.language, "ko")
        XCTAssertEqual(episodes.first?.resumeMS, 3_000)
        XCTAssertEqual(episodes.last?.episodeLabel, "S1 E101")
        XCTAssertEqual(episodes.last?.watched, true)
        XCTAssertEqual(episodes.last?.resumeMS, 0)
    }

    func testSearchPrefersRelevantTitlesWithinAuthorizedLibraries() async throws {
        let service = client()
        let libraries = try await service.libraries()
        let results = try await service.search("인턴", libraries: libraries)
        XCTAssertEqual(results.map(\.title), ["인턴", "인턴 이야기"])
        let older = try await client("older").search("인턴", libraries: libraries)
        XCTAssertEqual(older.map(\.title), ["인턴"])
    }

    func testWatchedUpdatesTargetOnlyAnUnambiguousPart() async throws {
        let movie = Media(id: 14, libraryID: 8, title: "영화", type: "movie", viewItemID: 514)
        for state in [true, false] {
            try await client().setWatched(movie, watched: state)
        }
        do {
            try await client("conflict").setWatched(movie, watched: true)
            XCTFail("A part assigned to two items must not be changed")
        } catch ShyniError.server(_) {}
    }

    func testProgressAppliesOnlyToTheSameFileAndView() async throws {
        let items = [14, 15, 16].map { id in
            Media(id: id, libraryID: 8, title: "영화", type: "movie", viewItemID: id + 500,
                  partID: id == 15 ? 96 : nil)
        }
        let result = try await client("files").withProgress(items)
        XCTAssertEqual(result.map(\.resumeMS), [5000, 0, 0])
        XCTAssertEqual(result.map(\.partID), [94, 96, nil])
    }
}

/// Every request is intercepted. The fixture has no socket, shared account or mutable global state.
private final class CatalogFixture: URLProtocol {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    private func body() -> [String: Any] {
        var data = request.httpBody ?? Data()
        if data.isEmpty, let stream = request.httpBodyStream {
            stream.open()
            defer { stream.close() }
            var buffer = [UInt8](repeating: 0, count: 1024)
            while true {
                let count = stream.read(&buffer, maxLength: 1024)
                if count <= 0 { break }
                data.append(contentsOf: buffer.prefix(count))
            }
        }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
    }

    private func reply(_ json: String, _ status: Int = 200, extra: [String: String] = [:]) {
        let response = HTTPURLResponse(url: request.url!, statusCode: status,
                                       httpVersion: "HTTP/1.1", headerFields: extra)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        if !json.isEmpty { client?.urlProtocol(self, didLoad: Data(json.utf8)) }
        client?.urlProtocolDidFinishLoading(self)
    }

    override func startLoading() {
        let url = request.url!
        let args = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
        func parameter(_ name: String) -> String? { args.first { $0.name == name }?.value }
        let device = request.value(forHTTPHeaderField: "X-Device-Id")
        let auth = request.value(forHTTPHeaderField: "Authorization")
        let cookie = request.value(forHTTPHeaderField: "Cookie")
        XCTAssertEqual(url.host, "shyni.example")
        XCTAssertEqual(url.port, 8443)
        XCTAssertNotNil(device)
        if url.path.hasPrefix("/auth/login") {
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertNil(auth)
            XCTAssertNil(cookie)
            let fields = body()
            if url.path == "/auth/login" {
                XCTAssertEqual(fields["username"] as? String, "tester")
                XCTAssertEqual(fields["password"] as? String, " p ")
                XCTAssertEqual(fields["app_name"] as? String, "shyniflex")
                if device == "cookies" {
                    reply(#"{"user":{"username":"tester"}}"#, extra: ["Set-Cookie": "session=token; Path=/; HttpOnly; Secure"])
                } else {
                    reply(#"{"require_totp":true,"challenge_token":"challenge"}"#)
                }
            } else {
                XCTAssertEqual(fields["challenge_token"] as? String, "challenge")
                XCTAssertEqual(fields["code"] as? String, "123456")
                XCTAssertEqual(fields["trust_device"] as? Bool, false)
                XCTAssertNil(fields["password"])
                reply(#"{"token":"fixture-token","user":{"username":"tester"}}"#)
            }
            return
        }
        if device == "cookies" {
            XCTAssertNil(auth)
            XCTAssertEqual(cookie, "session=token")
        } else {
            XCTAssertEqual(auth, "Bearer fixture-token")
            XCTAssertNil(cookie)
        }
        switch url.path {
        case "/auth/me": reply(#"{"user":{"username":"tester"}}"#)
        case "/auth/logout": reply("", 204)
        case "/redirect": reply("", 302, extra: ["Location": "https://elsewhere.example/"])
        case "/expired": reply("", 401)
        case "/art": reply("image")
        case "/libraries":
            reply(#"[{"id":8,"name":"영화","type":"movies"},{"id":9,"name":"드라마","type":"shows"},{"id":10,"type":"book"},{"id":11,"type":"tv","remote":true},{"id":12,"type":"tv","spoiler_enabled":true}]"#)
        case "/continue-watching":
            XCTAssertEqual(parameter("limit"), "30")
            reply(#"{"items":[{"id":99,"metadata_item_id":24,"library_view_id":9,"view_item_id":501,"item_type":"episode","season_number":1,"episode_number":1,"poster_url":"/poster","thumb_url":"/still","show_title":"시리즈","part_id":91,"position_ms":65000},{"id":25,"library_view_id":9,"remote":true},{"id":26,"library_view_id":9,"item_type":"episode","position_ms":0},{"id":27,"library_view_id":9,"completed":true}]}"#)
        case "/libraries/9/shows":
            reply(#"[{"id":15,"title":"시리즈","view_item_id":515}]"#)
        case "/libraries/8/movies":
            XCTAssertEqual(parameter("sort"), "added")
            reply(#"[{"id":14,"title":"영화","view_item_id":514},{"id":15,"title":"다른 영화"}]"#)
        case "/libraries/8/movies/14":
            XCTAssertEqual(parameter("fields"), "full")
            reply(#"{"id":14,"summary":"작품 설명","duration_sec":3600}"#)
        case "/libraries/9/shows/15/seasons":
            XCTAssertEqual(parameter("platform"), "mobile")
            reply(#"[{"id":40,"logical_season_no":1}]"#)
        case "/libraries/9/shows/15/seasons/40/episodes":
            XCTAssertEqual(parameter("limit"), "100")
            if parameter("offset") == "0" {
                let rows = (1...100).map { #"{"id":\#($0),"index_":\#($0),"view_item_id":\#($0+500)}"# }
                reply("[" + rows.joined(separator: ",") + "]")
            } else {
                XCTAssertEqual(parameter("offset"), "100")
                reply(#"[{"id":101,"index_":101,"view_item_id":601}]"#)
            }
        case "/playback/progress":
            if device == "files" {
                reply(#"{"14":{"position_ms":5000,"part_id":94},"15":{"position_ms":8000,"part_id":95},"16":{"position_ms":9000,"library_view_id":55}}"#)
            } else if parameter("library_view_id") == "8" {
                reply(#"{"14":{"position_ms":75500}}"#)
            } else if parameter("item_ids") == "101" {
                reply(#"{"items":[{"metadata_item_id":101,"completed":true,"position_ms":1240}]}"#)
            } else {
                XCTAssertEqual(parameter("item_ids")?.split(separator: ",").count, 100)
                reply(#"{"progress":{"1":{"position_ms":3000}}}"#)
            }
        case "/search":
            XCTAssertEqual(parameter("q"), "인턴")
            if device == "older" { reply("{}", 404) }
            else {
                reply(#"[{"id":1,"title":"무관","library_view_id":8},{"id":2,"title":"인턴 이야기","library_view_id":8},{"id":3,"title":"인턴","library_view_id":8},{"id":4,"title":"인턴","library_view_id":12}]"#)
            }
        case "/libraries/8/search": reply(#"[{"id":3,"title":"인턴"}]"#)
        case "/libraries/9/search": reply("[]")
        case "/playback/versions":
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(body()["metadata_item_id"] as? Int, 14)
            if device == "conflict" {
                reply(#"{"options":[{"metadata_item_id":13,"part_id":93},{"metadata_item_id":14,"part_id":93}]}"#)
            } else {
                reply(#"{"options":[{"metadata_item_id":13,"part_id":93},{"metadata_item_id":14,"part_id":94}]}"#)
            }
        case "/continue-watching/14/watch-state":
            XCTAssertEqual(request.httpMethod, "PUT")
            let fields = body()
            XCTAssertEqual(fields["part_id"] as? Int, 94)
            XCTAssertEqual(fields["view_item_id"] as? Int, 514)
            XCTAssertEqual(fields["library_view_id"] as? Int, 8)
            XCTAssertNotNil(fields["watched"] as? Bool)
            reply(fields["watched"] as? Bool == true ? #"{"ok":true,"watched":true}"# : #"{"ok":true,"watched":false}"#)
        default:
            XCTFail("Unexpected API request")
            reply("{}", 404)
        }
    }
}
