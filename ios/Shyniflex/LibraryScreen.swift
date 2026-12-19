import SwiftUI

struct LibraryScreen: View {
    @EnvironmentObject var store: BrowserStore

    var body: some View {
        List {
            if store.libraries.isEmpty {
                if store.loading { ProgressView() }
                else {
                    RetryMessage(message: store.failure ?? "표시할 라이브러리가 없습니다.") { await store.refresh() }
                }
            }
            ForEach(store.libraries) { library in
                NavigationLink(value: library) {
                    HStack(spacing: 16) {
                        ZStack {
                            RoundedRectangle(cornerRadius: 13).fill(Color.cinemaGold.opacity(0.13))
                            Image(systemName: library.type == "tv" ? "tv" : "film").foregroundColor(.cinemaGold)
                        }.frame(width: 48, height: 48)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(library.title).font(.headline)
                            Text(library.type == "tv" ? "시리즈" : "영화").foregroundStyle(.secondary).font(.caption)
                        }
                    }.padding(.vertical, 5)
                }.listRowBackground(Color.theater)
            }
        }
        .listStyle(.plain).scrollContentBackground(.hidden).background(Color.theater)
        .navigationTitle("라이브러리")
        .refreshable { await store.refresh() }
    }
}

struct MediaGrid: View {
    let items: [Media]
    @Environment(\.horizontalSizeClass) private var size
    var body: some View {
        let columns = [GridItem(.adaptive(minimum: size == .regular ? 132 : 100), spacing: 12, alignment: .top)]
        LazyVGrid(columns: columns, alignment: .leading, spacing: 19) {
            ForEach(items, id: \.key) { item in
                NavigationLink(value: item) { Poster(item: item) }
                    .buttonStyle(.plain)
                    .contextMenu { WatchMenu(item: item) }
            }
        }.padding(.horizontal, 16)
    }
}

struct CollectionScreen: View {
    let library: Library
    @EnvironmentObject var store: BrowserStore
    @State private var entries: [Media] = []
    @State private var busy = true
    @State private var failure: String?
    @State private var filter = ""
    @State private var focus: String?
    @State private var request = UUID()

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 20) {
                let current = store.continuing.filter { $0.libraryID == library.id }
                if filter.isEmpty, !current.isEmpty {
                    ContinueShelf(items: current, focus: $focus)
                }
                if busy { ProgressView().frame(maxWidth: .infinity).padding() }
                if let failure { RetryMessage(message: failure, retry: load) }
                let visible = filter.isEmpty ? entries : entries.filter { $0.title.localizedCaseInsensitiveContains(filter) }
                if !busy, failure == nil, visible.isEmpty {
                    Text("표시할 작품이 없습니다.").foregroundStyle(.secondary).padding()
                }
                if !visible.isEmpty {
                    ShelfTitle(title: "\(visible.count)편").padding(.horizontal, 18)
                    MediaGrid(items: visible)
                }
            }.padding(.vertical)
        }.background(Color.theater).navigationTitle(library.title).navigationBarTitleDisplayMode(.inline)
            .searchable(text: $filter, prompt: "이 라이브러리에서 검색")
            .task(id: store.revision) { await load() }
            .refreshable { await load() }
    }

    private func load() async {
        let id = UUID()
        request = id; busy = true; failure = nil
        defer { if request == id { busy = false } }
        do {
            let loaded = try await store.client.items(library)
            guard id == request, !Task.isCancelled else { return }
            entries = loaded
            busy = false
            if library.type == "movie" {
                let first = Array(loaded.prefix(100))
                if let progress = try? await store.client.withProgress(first),
                   id == request, !Task.isCancelled, progress.count == first.count {
                    entries.replaceSubrange(0..<first.count, with: progress)
                }
            }
        } catch {
            guard id == request, !Task.isCancelled else { return }
            failure = store.failureText(error)
        }
    }
}

struct SearchScreen: View {
    @EnvironmentObject var store: BrowserStore
    @State private var query = ""
    @State private var results: [Media] = []
    @State private var pending = false
    @State private var failure: String?

    var body: some View {
        ScrollView {
            if query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                VStack(spacing: 14) {
                    Image(systemName: "magnifyingglass").font(.system(size: 45, weight: .light))
                    Text("영화나 시리즈 제목을 입력하세요.").font(.subheadline)
                }.foregroundStyle(.secondary).padding(.top, 96)
            } else if pending || store.libraries.isEmpty && store.loading {
                ProgressView().padding(.top, 55)
            } else if let failure {
                RetryMessage(message: failure, retry: search)
            } else if results.isEmpty {
                Text("검색 결과가 없습니다.").foregroundStyle(.secondary).padding(.top, 72)
            } else {
                MediaGrid(items: results).padding(.vertical, 14)
            }
        }
        .frame(maxWidth: .infinity)
        .background(Color.theater).navigationTitle("검색")
        .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "제목 검색")
        .scrollDismissesKeyboard(.interactively)
        .task(id: QueryKey(text: query, libraries: store.libraries, revision: store.revision)) { await search() }
    }

    struct QueryKey: Equatable { var text: String; var libraries: [Library]; var revision: Int }

    private func search() async {
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        pending = !text.isEmpty
        results = []; failure = nil
        guard !text.isEmpty else { return }
        defer { if !Task.isCancelled { pending = false } }
        do {
            try await Task.sleep(nanoseconds: 320_000_000)
            let hits = try await store.client.search(text, libraries: store.libraries)
            guard !Task.isCancelled else { return }
            results = hits
            if let updated = try? await store.client.withProgress(Array(hits.prefix(80))),
               !Task.isCancelled, updated.count == min(80, hits.count) {
                results = updated + hits.dropFirst(updated.count)
            }
        } catch {
            if !Task.isCancelled { failure = store.failureText(error) }
        }
    }
}
