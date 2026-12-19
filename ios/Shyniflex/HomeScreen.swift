import SwiftUI

struct Artwork: View {
    @EnvironmentObject private var store: BrowserStore
    let path: String?
    var big = false
    @State private var loaded: (String, UIImage)?

    var body: some View {
        GeometryReader { box in
            ZStack {
                LinearGradient(colors: [.panel, Color(red: 0.095, green: 0.15, blue: 0.21)], startPoint: .top, endPoint: .bottomTrailing)
                if let loaded, loaded.0 == path {
                    Image(uiImage: loaded.1).resizable().scaledToFill()
                        .frame(width: box.size.width, height: box.size.height).clipped()
                } else if !big {
                    Image(systemName: "film").font(.title).foregroundStyle(.white.opacity(0.25))
                }
            }
            .frame(width: box.size.width, height: box.size.height)
        }
        .accessibilityHidden(true)
        .task(id: path) {
            guard let path, !path.isEmpty else { loaded = nil; return }
            let image = await store.picture(path, pixels: big ? 1600 : 480)
            if !Task.isCancelled { loaded = image.map { (path, $0) } }
        }
    }
}

struct Poster: View {
    let item: Media
    var selected = false
    var landscape = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Artwork(path: item.poster ?? item.backdrop)
                .aspectRatio(landscape ? 1.65 : 0.68, contentMode: .fit)
                .overlay(alignment: .topTrailing) {
                    if item.watched {
                        Image(systemName: "checkmark.circle.fill").symbolRenderingMode(.palette)
                            .foregroundStyle(Color.black, Color.cinemaGold)
                            .font(.headline).padding(6).accessibilityLabel("보았음")
                    }
                }
                .overlay(alignment: .bottom) {
                    if item.canResume {
                        ProgressView(value: item.fraction).tint(.cinemaGold).background(.black.opacity(0.6))
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(selected ? Color.cinemaGold : .white.opacity(0.08), lineWidth: selected ? 2 : 1))
            Text(item.displayTitle).font(.subheadline.weight(.semibold)).lineLimit(1)
            Text(caption).foregroundStyle(.secondary).font(.caption).lineLimit(1)
        }
        .multilineTextAlignment(.leading)
        .contentShape(Rectangle())
    }

    var caption: String {
        let label = [item.episodeLabel, item.remaining].filter { !$0.isEmpty }.joined(separator: "  ·  ")
        if !label.isEmpty { return label }
        return item.year.map(String.init) ?? (item.type == "show" ? "시리즈" : "영화")
    }
}

struct WatchMenu: View {
    @EnvironmentObject var store: BrowserStore
    let item: Media

    var body: some View {
        if item.playable {
            Button { store.play(item, beginning: true) } label: { Label("처음부터 보기", systemImage: "backward.end.fill") }
            Button { store.changeWatch(item) } label: {
                Label(item.watched ? "보지 않음" : "보았음", systemImage: item.watched ? "eye.slash" : "checkmark.circle")
            }
        }
    }
}

struct ShelfTitle: View {
    let title: String
    var body: some View {
        HStack(spacing: 9) {
            Capsule().fill(Color.cinemaGold).frame(width: 3, height: 17)
            Text(title).font(.headline).foregroundColor(.white).lineLimit(1)
        }
    }
}

private struct Hero: View {
    let item: Media
    @EnvironmentObject var store: BrowserStore

    var body: some View {
        ZStack(alignment: .bottomLeading) {
            Artwork(path: item.backdrop ?? item.poster, big: true)
            LinearGradient(stops: [
                .init(color: .black.opacity(0.45), location: 0),
                .init(color: .clear, location: 0.24),
                .init(color: .black.opacity(0.3), location: 0.48),
                .init(color: .theater, location: 1)
            ], startPoint: .top, endPoint: .bottom)
            VStack(alignment: .leading, spacing: 10) {
                if !item.descriptor.isEmpty {
                    Text(item.descriptor).font(.caption.weight(.semibold)).foregroundColor(.cinemaGold)
                }
                Text(item.displayTitle).font(.system(size: 32, weight: .bold)).lineLimit(2).minimumScaleFactor(0.72)
                if !item.summary.isEmpty {
                    Text(item.summary).font(.subheadline).foregroundColor(.white.opacity(0.82)).lineLimit(2)
                }
                HStack(spacing: 14) {
                    if item.playable {
                        Button { store.play(item) } label: {
                            Label(item.canResume ? "이어보기" : "재생", systemImage: "play.fill")
                                .font(.subheadline.bold()).foregroundColor(.black)
                                .padding(.horizontal, 22).frame(height: 44).background(Color.cinemaGold, in: Capsule())
                        }
                    }
                    NavigationLink(value: item) {
                        Label("상세 정보", systemImage: "info.circle").font(.subheadline.weight(.medium))
                            .padding(.horizontal, 17).frame(height: 44).background(.white.opacity(0.14), in: Capsule())
                    }.foregroundStyle(.white)
                }.padding(.top, 5)
            }.frame(maxWidth: 560, alignment: .leading)
                .padding(.horizontal, 20).padding(.bottom, 28)
        }.clipped()
    }
}

private struct CardPositions: PreferenceKey {
    static var defaultValue: [String: CGFloat] = [:]
    static func reduce(value: inout [String: CGFloat], nextValue: () -> [String: CGFloat]) {
        value.merge(nextValue(), uniquingKeysWith: { _, new in new })
    }
}

struct ContinueShelf: View {
    let items: [Media]
    @Binding var focus: String?
    @EnvironmentObject private var store: BrowserStore
    @Environment(\.horizontalSizeClass) var size
    @Namespace private var space

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            ShelfTitle(title: "계속 시청").padding(.horizontal, 18)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: 13) {
                    ForEach(items, id: \.key) { item in
                        Button { store.play(item) } label: {
                            Poster(item: item, selected: focus == item.key || (focus == nil && items.first?.key == item.key), landscape: true)
                                .frame(width: size == .regular ? 250 : 202)
                        }
                        .buttonStyle(.plain)
                        .contextMenu { WatchMenu(item: item) }
                        .background(GeometryReader { box in
                            Color.clear.preference(key: CardPositions.self, value: [item.key: box.frame(in: .named(space)).minX])
                        })
                    }
                }.padding(.horizontal, 18)
            }.coordinateSpace(name: space)
            .onPreferenceChange(CardPositions.self) { values in
                if let key = values.min(by: { abs($0.value - 18) < abs($1.value - 18) })?.key, key != focus {
                    focus = key
                }
            }
        }
    }
}

struct HomeScreen: View {
    @EnvironmentObject private var store: BrowserStore
    @State private var focus: String?
    @Environment(\.horizontalSizeClass) private var size

    private var heroItems: [Media] {
        if !store.continuing.isEmpty { return store.continuing }
        return Array(store.libraries.compactMap { store.rows[$0.id]?.first }.prefix(6))
    }

    private var page: Binding<String> {
        Binding(get: {
            if let focus, heroItems.contains(where: { $0.key == focus }) { return focus }
            return heroItems.first?.key ?? ""
        }, set: { focus = $0 })
    }

    var body: some View {
        ScrollViewReader { _ in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 22) {
                    if !heroItems.isEmpty {
                        ZStack(alignment: .topLeading) {
                            TabView(selection: page) {
                                ForEach(heroItems, id: \.key) { item in
                                    Hero(item: item).tag(item.key)
                                }
                            }
                            .tabViewStyle(.page(indexDisplayMode: .never))
                            .frame(height: size == .regular ? 450 : 390)
                            Brand().padding(18)
                        }.padding(.bottom, -22)
                    } else {
                        Brand().padding(.horizontal, 18).padding(.top, 12)
                    }
                    if let reason = store.failure {
                        RetryMessage(message: reason) { await store.refresh() }
                    }
                    if !store.continuing.isEmpty {
                        ScrollViewReader { reader in
                            ContinueShelf(items: store.continuing, focus: $focus)
                                .onChange(of: store.continuing.first?.key) { value in
                                    focus = value
                                    if let value { reader.scrollTo(value, anchor: .leading) }
                                }
                        }
                    }
                    ForEach(store.libraries) { library in
                        if let row = store.rows[library.id], !row.isEmpty {
                            VStack(alignment: .leading, spacing: 12) {
                                NavigationLink(value: library) {
                                    HStack {
                                        ShelfTitle(title: "최근 추가 · \(library.title)")
                                        Spacer()
                                        Image(systemName: "chevron.right").font(.caption.bold()).foregroundStyle(.secondary)
                                    }.padding(.horizontal, 18)
                                }
                                ScrollView(.horizontal, showsIndicators: false) {
                                    LazyHStack(alignment: .top, spacing: 13) {
                                        ForEach(row, id: \.key) { item in
                                            NavigationLink(value: item) {
                                                Poster(item: item).frame(width: size == .regular ? 148 : 114)
                                            }.buttonStyle(.plain).contextMenu { WatchMenu(item: item) }
                                        }
                                    }.padding(.horizontal, 18)
                                }
                            }
                        }
                    }
                    if store.loading { ProgressView().frame(maxWidth: .infinity).padding(28) }
                    else if heroItems.isEmpty && store.failure == nil {
                        RetryMessage(message: "표시할 작품이 없습니다.") { await store.refresh() }
                    }
                }.padding(.bottom, 20)
            }.refreshable { await store.refresh() }
        }.background(Color.theater).toolbar(.hidden, for: .navigationBar)
    }
}

struct RetryMessage: View {
    let message: String
    let retry: () async -> Void

    var body: some View {
        VStack(spacing: 12) {
            Text(message).font(.subheadline).foregroundStyle(.secondary).multilineTextAlignment(.center)
            Button("다시 불러오기") { Task { await retry() } }
        }.padding().frame(maxWidth: .infinity)
    }
}
