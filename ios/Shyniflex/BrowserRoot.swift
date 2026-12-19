import SwiftUI
import ImageIO

struct PlayRequest: Identifiable {
    let id = UUID()
    let item: Media
    let startMS: Int
    let quality: VideoQuality
}

@MainActor
final class BrowserStore: ObservableObject {
    let client: ShyniClient
    @Published var libraries: [Library] = []
    @Published var continuing: [Media] = []
    @Published var rows: [Int: [Media]] = [:]
    @Published var loading = false
    @Published var failure: String?
    @Published var alert: String?
    @Published var player: PlayRequest?
    @Published var revision = 0
    @Published var expired = false
    @AppStorage("cellular480") var cellular480 = true
    @AppStorage("videoQuality") var preferred = VideoQuality.original.rawValue

    private var generation = UUID()
    private let artwork = NSCache<NSString, UIImage>()
    private var cellular: () -> Bool = { false }
    private var marking = Set<String>()

    init(client: ShyniClient) {
        self.client = client
        artwork.totalCostLimit = 48 * 1024 * 1024
    }

    func connect(to account: AccountStore) {
        cellular = { [weak account] in account?.onCellular == true }
    }

    func play(_ item: Media, beginning: Bool = false) {
        guard item.playable, player == nil else { return }
        let quality = cellular480 && cellular() ? .low : VideoQuality(rawValue: preferred) ?? .original
        player = PlayRequest(item: item, startMS: beginning || item.watched ? 0 : item.resumeMS, quality: quality)
    }

    func failureText(_ error: Error) -> String {
        if case ShyniError.unauthorized = error { expired = true }
        return errorText(error)
    }

    func refresh() async {
        let current = UUID()
        generation = current
        loading = true
        failure = nil
        defer { if current == generation { loading = false } }
        async let continued = client.continueWatching()
        do {
            let result = try await client.libraries()
            guard current == generation, !Task.isCancelled else { return }
            libraries = result
            let allowed = Set(result.map(\.id))
            rows = rows.filter { allowed.contains($0.key) }
            continuing = continuing.filter { allowed.contains($0.libraryID) }
            do {
                let items = try await continued
                guard current == generation, !Task.isCancelled else { return }
                continuing = items.filter { allowed.contains($0.libraryID) }
            } catch {
                guard current == generation, !Task.isCancelled else { return }
                failure = "계속 시청 · " + failureText(error)
            }

            // Keep the server responsive while filling independent rows as they arrive.
            let client = self.client
            await withTaskGroup(of: (Int, Result<[Media], Error>).self) { group in
                var iterator = result.makeIterator()
                for _ in 0..<min(3, result.count) {
                    if let library = iterator.next() {
                        group.addTask { await Self.shelf(client, library) }
                    }
                }
                for await (id, outcome) in group {
                    guard generation == current, !Task.isCancelled else { group.cancelAll(); return }
                    switch outcome {
                    case .success(let items): rows[id] = items
                    case .failure(let error): failure = failureText(error)
                    }
                    if let library = iterator.next() { group.addTask { await Self.shelf(client, library) } }
                }
            }
        } catch {
            guard current == generation, !Task.isCancelled else { return }
            failure = failureText(error)
        }
    }

    nonisolated private static func shelf(_ client: ShyniClient, _ library: Library) async -> (Int, Result<[Media], Error>) {
        do { return (library.id, .success(try await client.recent(library))) }
        catch { return (library.id, .failure(error)) }
    }

    func refreshProgress() async {
        let token = generation
        do {
            let items = try await client.continueWatching()
            guard !Task.isCancelled, token == generation else { return }
            let ids = Set(libraries.map(\.id))
            continuing = items.filter { ids.contains($0.libraryID) }
        } catch {
            guard !Task.isCancelled, token == generation else { return }
            failure = "계속 시청 · " + failureText(error)
        }
    }

    func changeWatch(_ item: Media) {
        guard item.playable, marking.insert(item.key).inserted else { return }
        Task {
            defer { marking.remove(item.key) }
            do {
                try await client.setWatched(item, watched: !item.watched)
                continuing.removeAll { $0.libraryID == item.libraryID && $0.id == item.id && $0.type == item.type }
                revision += 1
                await refresh()
            } catch { alert = failureText(error) }
        }
    }

    func picture(_ path: String, pixels: Int) async -> UIImage? {
        let key = "\(pixels)|\(path)" as NSString
        if let cached = artwork.object(forKey: key) { return cached }
        guard let data = try? await client.image(path), !Task.isCancelled else { return nil }
        let image = await Task.detached(priority: .utility) { () -> UIImage? in
            guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: pixels,
                kCGImageSourceShouldCacheImmediately: true
            ]
            guard let result = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
            return UIImage(cgImage: result)
        }.value
        if let image, let bitmap = image.cgImage {
            artwork.setObject(image, forKey: key, cost: bitmap.bytesPerRow * bitmap.height)
        }
        return image
    }
}

struct BrowserRoot: View {
    @EnvironmentObject private var account: AccountStore
    @Environment(\.scenePhase) private var phase
    @StateObject private var store: BrowserStore

    init(client: ShyniClient) {
        _store = StateObject(wrappedValue: BrowserStore(client: client))
    }

    var body: some View {
        TabView {
            stack { HomeScreen() }.tabItem { Label("홈", systemImage: "house.fill") }
            stack { LibraryScreen() }.tabItem { Label("라이브러리", systemImage: "square.grid.2x2.fill") }
            stack { SearchScreen() }.tabItem { Label("검색", systemImage: "magnifyingglass") }
            stack { PreferencesScreen() }.tabItem { Label("더보기", systemImage: "ellipsis") }
        }
        .environmentObject(store)
        .task {
            store.connect(to: account)
            await store.refresh()
        }
        .onChange(of: phase) { value in
            if value == .active, !store.loading, store.player == nil {
                Task { await store.refreshProgress() }
            }
        }
        .onChange(of: store.expired) { if $0 { account.expire(store.client) } }
        .fullScreenCover(item: $store.player, onDismiss: {
            store.revision += 1
            Task { await store.refresh() }
        }) { request in
            PlayerScreen(client: store.client, item: request.item, startMS: request.startMS,
                         quality: request.quality, onClose: { store.player = nil })
                .interactiveDismissDisabled()
        }
        .alert("요청을 완료하지 못했습니다", isPresented: Binding(
            get: { store.alert != nil }, set: { if !$0 { store.alert = nil } })
        ) { Button("확인") {} } message: { Text(store.alert ?? "") }
    }

    private func stack<Screen: View>(@ViewBuilder content: () -> Screen) -> some View {
        NavigationStack {
            content()
                .navigationDestination(for: Media.self) { item in DetailScreen(initial: item) }
                .navigationDestination(for: Library.self) { library in CollectionScreen(library: library) }
        }
    }
}

struct PreferencesScreen: View {
    @EnvironmentObject var account: AccountStore
    @EnvironmentObject var store: BrowserStore
    @State private var signingOut = false

    var body: some View {
        List {
            Section("계정") {
                Label(store.client.session.username, systemImage: "person.crop.circle.fill")
                Label(store.client.session.server.absoluteString, systemImage: "server.rack")
                    .font(.subheadline).foregroundStyle(.secondary)
            }
            Section {
                Picker("기본 재생 화질", selection: $store.preferred) {
                    ForEach(VideoQuality.allCases) { quality in Text(quality.title).tag(quality.rawValue) }
                }
                Toggle("모바일 데이터에서 480p 사용", isOn: $store.cellular480)
            } header: { Text("재생") } footer: {
                Text("해상도를 선택하면 Shyni 서버에서 영상을 변환합니다. 재생 화면에서도 바꿀 수 있습니다.")
            }
            Section {
                LabeledContent("Shyniflex", value: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "")
                Button("로그아웃", role: .destructive) { signingOut = true }
            }
        }
        .navigationTitle("더보기").scrollContentBackground(.hidden).background(Color.theater)
        .confirmationDialog("이 기기에서 로그아웃할까요?", isPresented: $signingOut, titleVisibility: .visible) {
            Button("로그아웃", role: .destructive, action: account.signOut)
            Button("취소", role: .cancel) {}
        }
    }
}
