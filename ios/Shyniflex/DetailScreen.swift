import SwiftUI

struct DetailScreen: View {
    @EnvironmentObject private var store: BrowserStore
    @Environment(\.horizontalSizeClass) private var size
    let initial: Media
    @State private var detail: Media?
    @State private var seasons: [Media] = []
    @State private var selectedID: Int?
    @State private var episodes: [Media] = []
    @State private var busy = false
    @State private var error: String?
    @State private var request = UUID()

    private var item: Media { detail ?? initial }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 18) {
                header
                if item.playable { controls(item).padding(.horizontal, 18) }
                if !item.summary.isEmpty {
                    Text(item.summary).font(.subheadline).foregroundStyle(.secondary)
                        .lineSpacing(5).padding(.horizontal, 18).textSelection(.enabled)
                }
                if !seasons.isEmpty { seasonPicker }
                if busy { ProgressView().padding().frame(maxWidth: .infinity) }
                if let error { RetryMessage(message: error, retry: reload) }
                if !busy, !item.playable, error == nil, episodes.isEmpty {
                    Text("현재 볼 수 있는 회차가 없습니다.").foregroundStyle(.secondary).padding()
                }
                ForEach(episodes, id: \.key) { episode in
                    Button { store.play(episode) } label: { EpisodeCell(item: episode) }
                        .buttonStyle(.plain).contextMenu { WatchMenu(item: episode) }
                        .padding(.horizontal, 18)
                }
            }.padding(.bottom, 28)
        }
        .background(Color.theater)
        .toolbar(.visible, for: .navigationBar)
        .navigationBarTitleDisplayMode(.inline)
        .task(id: store.revision) { await reload() }
        .refreshable { await reload() }
    }

    private var header: some View {
        ZStack(alignment: .bottomLeading) {
            Artwork(path: item.backdrop ?? item.poster ?? initial.poster, big: true)
            LinearGradient(colors: [.clear, Color.theater.opacity(0.32), .theater], startPoint: .top, endPoint: .bottom)
            VStack(alignment: .leading, spacing: 7) {
                Text(item.displayTitle).font(.largeTitle.bold()).lineLimit(2).minimumScaleFactor(0.7)
                if item.displayTitle != item.title {
                    Text(item.title).font(.headline).lineLimit(2)
                }
                if !item.descriptor.isEmpty { Text(item.descriptor).font(.subheadline).foregroundColor(.cinemaGold) }
            }.padding(.horizontal, 18)
        }.frame(height: size == .regular ? 410 : 320)
    }

    private func controls(_ movie: Media) -> some View {
        VStack(spacing: 12) {
            if movie.canResume {
                ProgressView(value: movie.fraction).tint(.cinemaGold)
            }
            HStack(spacing: 12) {
                Button { store.play(movie) } label: {
                    Label(movie.canResume ? "이어보기  " + movie.remaining : (movie.watched ? "다시 재생" : "재생"), systemImage: "play.fill")
                        .lineLimit(1).minimumScaleFactor(0.8)
                }.buttonStyle(GoldButton())
                Menu { WatchMenu(item: movie) } label: {
                    Image(systemName: "ellipsis").font(.title3.weight(.semibold))
                        .frame(width: 50, height: 50).background(Color.panel, in: Circle())
                }.accessibilityLabel("재생 및 시청 상태")
            }
        }
    }

    private var seasonPicker: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                ForEach(seasons) { season in
                    let active = selectedID == season.id
                    Button(season.season.map { $0 == 0 ? "스페셜" : "시즌 \($0)" } ?? season.title) {
                        guard !active else { return }
                        selectedID = season.id
                        Task { await loadEpisodes(season) }
                    }
                    .font(.subheadline.weight(.semibold)).padding(.horizontal, 17).frame(height: 42)
                    .background(active ? Color.cinemaGold : Color.panel, in: Capsule())
                    .foregroundColor(active ? .black : .white)
                }
            }.padding(.horizontal, 18)
        }
    }

    private func reload() async {
        let id = UUID()
        request = id; busy = true; error = nil
        defer { if id == request { busy = false } }
        do {
            let current = try await store.client.detail(initial)
            guard id == request, !Task.isCancelled else { return }
            detail = current
            if current.type == "show" {
                let result = try await store.client.children(current)
                guard id == request, !Task.isCancelled else { return }
                seasons = result
                let last = store.continuing.first { $0.libraryID == current.libraryID && $0.showID == current.id }
                let next = result.first { $0.id == selectedID }
                    ?? result.first { last?.season != nil && $0.season == last?.season }
                    ?? result.first { ($0.season ?? 1) > 0 } ?? result.first
                if let next {
                    selectedID = next.id
                    await loadEpisodes(next)
                } else { episodes = [] }
            } else if current.type == "season" { await loadEpisodes(current) }
        } catch {
            if id == request && !Task.isCancelled { self.error = store.failureText(error) }
        }
    }

    private func loadEpisodes(_ season: Media) async {
        if item.type == "show" && selectedID != season.id { return }
        let id = UUID()
        request = id; busy = true; error = nil; episodes = []
        defer { if id == request { busy = false } }
        do {
            let items = try await store.client.children(season)
            guard id == request, !Task.isCancelled else { return }
            episodes = items
        } catch {
            if id == request && !Task.isCancelled { self.error = store.failureText(error) }
        }
    }
}

private struct EpisodeCell: View {
    let item: Media
    @Environment(\.horizontalSizeClass) private var size
    var body: some View {
        HStack(spacing: 14) {
            Artwork(path: item.poster ?? item.backdrop)
                .aspectRatio(16.0 / 9, contentMode: .fit).frame(width: size == .regular ? 192 : 128)
                .overlay { Image(systemName: "play.circle.fill").font(.title2).foregroundStyle(.white).shadow(radius: 6) }
                .overlay(alignment: .bottom) {
                    if item.canResume { ProgressView(value: item.fraction).tint(.cinemaGold) }
                }
                .clipShape(RoundedRectangle(cornerRadius: 10))
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(item.episodeLabel).font(.caption.bold()).foregroundColor(.cinemaGold)
                    if item.watched {
                        Image(systemName: "checkmark.circle.fill").foregroundColor(.cinemaGold).accessibilityLabel("보았음")
                    }
                }
                Text(item.title).lineLimit(2).font(.subheadline.weight(.semibold))
                if item.canResume || item.durationMS > 0 {
                    Text(item.canResume ? item.remaining : "\(item.durationMS / 60_000)분")
                        .font(.caption).foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 0)
        }.contentShape(Rectangle())
    }
}
