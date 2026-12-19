import SwiftUI
import Security
import Network

enum SessionKeychain {
    private static var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: Bundle.main.bundleIdentifier ?? "io.mirr.shyniflex.ios",
         kSecAttrAccount as String: "shyni-session"]
    }

    static func read() -> Session? {
        var attributes = query
        attributes[kSecReturnData as String] = true
        attributes[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(attributes as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data, let session = try? JSONDecoder().decode(Session.self, from: data),
              session.server.scheme == "https", session.server.host != nil, !session.token.isEmpty else { return nil }
        return session
    }

    static func save(_ session: Session) throws {
        let values = [kSecValueData as String: try JSONEncoder().encode(session),
                      kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly] as [String: Any]
        var status = SecItemUpdate(query as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            status = SecItemAdd(query.merging(values) { _, new in new } as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw ShyniError.server("키체인에 로그인 정보를 저장할 수 없습니다.") }
    }

    static func remove() {
        SecItemDelete(query as CFDictionary)
    }
}

func errorText(_ error: Error) -> String {
    if let error = error as? ShyniError { return error.localizedDescription }
    if let error = error as? ShyniHTTPError { return error.localizedDescription }
    if let error = error as? URLError {
        switch error.code {
        case .timedOut: return "서버 응답이 늦습니다. 잠시 후 다시 시도해 주세요."
        case .serverCertificateUntrusted, .secureConnectionFailed, .serverCertificateHasBadDate:
            return "서버의 HTTPS 인증서를 확인해 주세요."
        default: return "서버에 연결할 수 없습니다. 주소와 네트워크를 확인해 주세요."
        }
    }
    return "요청을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."
}

@MainActor
final class AccountStore: ObservableObject {
    @Published private(set) var client: ShyniClient?
    @Published var notice: String?
    private let monitor = NWPathMonitor()
    private var deviceID = UUID().uuidString.lowercased()

    init() {
        if let session = SessionKeychain.read() {
            deviceID = session.deviceID
            client = ShyniClient(session: session)
        }
        monitor.start(queue: DispatchQueue(label: "io.mirr.shyniflex.network"))
    }

    deinit { monitor.cancel() }

    var onCellular: Bool { monitor.currentPath.usesInterfaceType(.cellular) }

    func login(server: String, username: String, password: String, challenge: String?, code: String?) async throws {
        let session = try await ShyniClient.login(server: server, username: username,
            password: password, deviceID: deviceID, deviceName: UIDevice.current.model + " · Shyniflex",
            challenge: challenge, code: code)
        try Task.checkCancellation()
        do { try SessionKeychain.save(session) }
        catch {
            try? await ShyniClient(session: session).logout()
            throw error
        }
        notice = nil
        client = ShyniClient(session: session)
    }

    func expire(_ source: ShyniClient) {
        guard client === source else { return }
        SessionKeychain.remove()
        client = nil
        notice = "로그인이 만료됐습니다. 다시 로그인해 주세요."
    }

    func signOut() {
        let previous = client
        SessionKeychain.remove()
        client = nil
        notice = nil
        Task { try? await previous?.logout() }
    }
}
