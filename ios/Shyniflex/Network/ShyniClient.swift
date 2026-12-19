import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

enum LoginChallenge: Error {
    case totp(String)
}

struct ShyniHTTPError: LocalizedError {
    let status: Int

    var errorDescription: String? {
        switch status {
        case 300..<400: return "서버 주소가 변경되었습니다. 최종 HTTPS 주소를 입력하세요."
        case 403: return "이 항목에 접근할 권한이 없습니다."
        case 404: return "서버에서 요청한 항목을 찾지 못했습니다."
        case 429: return "요청이 많습니다. 잠시 후 다시 시도하세요."
        case 500...599: return "서버에서 요청을 처리하지 못했습니다. (\(status))"
        default: return "요청을 처리할 수 없습니다. (\(status))"
        }
    }
}

/// A login body, session cookie or ticket must never be replayed at a redirect destination.
private final class BlockRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

/// One immutable account per client. Images and HTTP state are scoped to this instance.
final class ShyniClient: @unchecked Sendable {
    let session: Session
    private let http: URLSession
    private let artwork = NSCache<NSURL, NSData>()

    init(session: Session, configuration: URLSessionConfiguration = .ephemeral) {
        self.session = session
        let config = configuration.copy() as! URLSessionConfiguration
        config.httpShouldSetCookies = false
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 90
        config.httpMaximumConnectionsPerHost = 6
        http = URLSession(configuration: config, delegate: BlockRedirects(), delegateQueue: nil)
        artwork.totalCostLimit = 36 * 1024 * 1024
        artwork.countLimit = 200
    }

    deinit { http.invalidateAndCancel() }

    static func normalizedServer(_ input: String) throws -> URL {
        let raw = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty, !raw.contains("\\"),
              raw.rangeOfCharacter(from: .whitespacesAndNewlines) == nil,
              var parts = URLComponents(string: raw),
              parts.scheme?.lowercased() == "https", let host = parts.host, !host.isEmpty,
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
              parts.percentEncodedPath.isEmpty || parts.percentEncodedPath == "/",
              (1...65535).contains(parts.port ?? 443)
        else { throw ShyniError.invalidAddress }
        parts.scheme = "https"
        parts.path = ""
        guard let result = parts.url else { throw ShyniError.invalidAddress }
        return result
    }

    private func checkOrigin(_ target: URL) throws {
        let base = session.server
        guard base.scheme?.lowercased() == "https", base.host != nil,
              base.user == nil, base.password == nil,
              target.scheme?.lowercased() == "https", target.host?.lowercased() == base.host?.lowercased(),
              (target.port ?? 443) == (base.port ?? 443),
              target.user == nil, target.password == nil, target.fragment == nil
        else { throw ShyniError.invalidAddress }
    }

    func url(_ path: String, query: [String: String] = [:]) throws -> URL {
        guard !path.isEmpty, !path.contains("\\"),
              let target = URL(string: path, relativeTo: session.server)?.absoluteURL
        else { throw ShyniError.invalidAddress }
        try checkOrigin(target)
        guard !query.isEmpty else { return target }
        guard var parts = URLComponents(url: target, resolvingAgainstBaseURL: false) else {
            throw ShyniError.invalidAddress
        }
        // Keep existing ticket query bytes intact. Encode literal '+' as %2B for form parsers.
        var suffix = URLComponents()
        suffix.queryItems = query.keys.sorted().map { URLQueryItem(name: $0, value: query[$0]) }
        let encoded = suffix.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        parts.percentEncodedQuery = [parts.percentEncodedQuery, encoded].compactMap { $0 }
            .filter { !$0.isEmpty }.joined(separator: "&")
        guard let result = parts.url else { throw ShyniError.invalidAddress }
        return result
    }

    private static func validHeader(_ value: String) -> Bool {
        !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            value.rangeOfCharacter(from: .controlCharacters) == nil
    }

    private func request(_ url: URL, authenticated: Bool, accept: String) throws -> URLRequest {
        try checkOrigin(url)
        guard Self.validHeader(session.deviceID) else { throw ShyniError.invalidResponse }
        var request = URLRequest(url: url)
        request.setValue(accept, forHTTPHeaderField: "Accept")
        request.setValue(session.deviceID, forHTTPHeaderField: "X-Device-Id")
        if authenticated {
            let token = session.token
            guard Self.validHeader(token) else { throw ShyniError.unauthorized }
            if token.hasPrefix("cookie:") {
                let cookie = String(token.dropFirst("cookie:".count))
                guard Self.validHeader(cookie) else { throw ShyniError.unauthorized }
                request.setValue(cookie, forHTTPHeaderField: "Cookie")
            } else {
                request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            }
        }
        return request
    }

    private func fetch(_ request: URLRequest, limit: Int) async throws -> (Data, HTTPURLResponse) {
        try Task.checkCancellation()
        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await http.data(for: request)
        } catch {
            if Task.isCancelled || (error as? URLError)?.code == .cancelled { throw CancellationError() }
            throw ShyniError.server("서버에 연결할 수 없습니다. 주소와 네트워크를 확인하세요.")
        }
        try Task.checkCancellation()
        guard let httpResponse = response as? HTTPURLResponse, let finalURL = response.url else {
            throw ShyniError.invalidResponse
        }
        try checkOrigin(finalURL)
        if httpResponse.statusCode == 401 { throw ShyniError.unauthorized }
        guard (200..<300).contains(httpResponse.statusCode) else {
            throw ShyniHTTPError(status: httpResponse.statusCode)
        }
        guard data.count <= limit else { throw ShyniError.server("서버 응답이 너무 큽니다.") }
        return (data, httpResponse)
    }

    func data(_ url: URL, authenticated: Bool, limit: Int) async throws -> Data {
        try await fetch(request(url, authenticated: authenticated, accept: "*/*"), limit: limit).0
    }

    func image(_ path: String) async throws -> Data {
        let target = try url(path)
        if let cached = artwork.object(forKey: target as NSURL) { return cached as Data }
        let request = try request(target, authenticated: true, accept: "image/*")
        let (data, _) = try await fetch(request, limit: 12 * 1024 * 1024)
        guard !data.isEmpty else { throw ShyniError.invalidResponse }
        artwork.setObject(data as NSData, forKey: target as NSURL, cost: data.count)
        return data
    }

    private func requestJSON(_ path: String, method: String, query: [String: String],
                             body: [String: Any]?, authenticated: Bool) async throws -> ([String: Any], HTTPURLResponse) {
        var request = try request(url(path, query: query), authenticated: authenticated, accept: "application/json")
        request.httpMethod = method
        if let body {
            guard JSONSerialization.isValidJSONObject(body) else { throw ShyniError.invalidResponse }
            request.httpBody = try JSONSerialization.data(withJSONObject: body)
            request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await fetch(request, limit: 16 * 1024 * 1024)
        if data.isEmpty && method != "GET" { return ([:], response) }
        let root = try? JSONSerialization.jsonObject(with: data)
        if let row = root as? [String: Any] { return (row, response) }
        if let array = root as? [Any] { return (["items": array], response) }
        throw ShyniError.invalidResponse
    }

    @discardableResult
    func json(_ path: String, method: String = "GET", query: [String: String] = [:],
              body: [String: Any]? = nil, authenticated: Bool = true) async throws -> [String: Any] {
        try await requestJSON(path, method: method, query: query, body: body, authenticated: authenticated).0
    }

    static func login(server: String, username: String, password: String, deviceID: String,
                      deviceName: String = "Shyniflex iOS", challenge: String? = nil, code: String? = nil,
                      configuration: URLSessionConfiguration = .ephemeral) async throws -> Session {
        let origin = try normalizedServer(server)
        let name = username.trimmingCharacters(in: .whitespacesAndNewlines)
        let client = ShyniClient(session: Session(server: origin, token: "", username: name, deviceID: deviceID),
                                 configuration: configuration)
        let path: String
        let body: [String: Any]
        if let challenge {
            guard !challenge.isEmpty, let code = code?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !code.isEmpty else { throw ShyniError.otpRequired }
            path = "/auth/login/totp"
            body = ["challenge_token": challenge, "code": code, "trust_device": false]
        } else {
            guard !name.isEmpty, !password.isEmpty else {
                throw ShyniError.server("아이디와 비밀번호를 입력하세요.")
            }
            path = "/auth/login"
            body = ["username": name, "password": password, "app_name": "shyniflex",
                    "device_name": String(deviceName.prefix(200))]
        }
        let (row, response) = try await client.requestJSON(path, method: "POST", query: [:], body: body,
                                                          authenticated: false)
        if row["require_totp"] as? Bool == true {
            guard let challenge = row["challenge_token"] as? String, !challenge.isEmpty else {
                throw ShyniError.invalidResponse
            }
            throw LoginChallenge.totp(challenge)
        }
        let token: String
        if let value = row["token"] as? String, validHeader(value), !value.hasPrefix("cookie:") {
            token = value
        } else if let fields = response.allHeaderFields as? [String: String] {
            // Some servers send only an HttpOnly session. Restrict it to the same HTTPS origin
            // and root path, and keep it in the app's own credential store, never the shared jar.
            let cookies = HTTPCookie.cookies(withResponseHeaderFields: fields, for: origin).filter {
                let domain = $0.domain.trimmingCharacters(in: CharacterSet(charactersIn: ".")).lowercased()
                let host = origin.host?.lowercased() ?? ""
                return (domain == host || host.hasSuffix("." + domain)) && $0.path == "/" &&
                    ($0.expiresDate ?? .distantFuture) > Date() && !$0.value.isEmpty
            }
            let value = cookies.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
            guard validHeader(value) else { throw ShyniError.invalidResponse }
            token = "cookie:" + value
        } else {
            throw ShyniError.invalidResponse
        }
        return Session(server: origin, token: token, username: userName(row) ?? name, deviceID: deviceID)
    }

    private static func userName(_ row: [String: Any]) -> String? {
        let user = row["user"] as? [String: Any] ?? row
        return user["username"] as? String ?? user["name"] as? String ?? user["display_name"] as? String
    }

    func me() async throws -> String {
        let result = try await json("/auth/me")
        guard let name = Self.userName(result) ?? (result["user"] != nil ? session.username : nil) else {
            throw ShyniError.invalidResponse
        }
        return name
    }

    func logout() async throws {
        defer { artwork.removeAllObjects() }
        try await json("/auth/logout", method: "POST", body: [:])
    }
}
