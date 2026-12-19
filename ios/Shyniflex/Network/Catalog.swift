import Foundation

private typealias Record = [String: Any]

private extension Dictionary where Key == String, Value == Any {
    func text(_ keys: String...) -> String? {
        for key in keys {
            if let value = (self[key] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
               !value.isEmpty { return value }
        }
        return nil
    }

    func integer(_ keys: String...) -> Int? {
        for key in keys {
            if let number = self[key] as? NSNumber, String(cString: number.objCType) != "c",
               let value = Int(number.stringValue) { return value }
            if let string = self[key] as? String, let value = Int(string) { return value }
        }
        return nil
    }

    func positive(_ key: String) -> Int? {
        guard let value = integer(key), value > 0 else { return nil }
        return value
    }

    func flag(_ key: String) -> Bool? {
        if let value = self[key] as? Bool { return value }
        switch text(key)?.lowercased() {
        case "1", "true": return true
        case "0", "false": return false
        default: return nil
        }
    }

    func rows(_ keys: String...) throws -> [Record] {
        for key in keys {
            if let rows = self[key] as? [Record] { return rows }
        }
        throw ShyniError.invalidResponse
    }

    var isPublicLocal: Bool {
        for key in ["remote", "spoiler_enabled", "is_spoiler"] {
            if self[key] != nil, !(self[key] is NSNull), flag(key) != false { return false }
        }
        return text("federated_id") == nil && !(self["federated_id"] is NSNumber)
    }

    var watchedState: Bool? {
        flag("completed") ?? flag("watched") ?? (text("state") == "completed" ? true : nil)
    }

    var duration: Int? {
        if let value = positive("duration_ms") { return value }
        if let value = self["duration_sec"], let seconds = Double(String(describing: value)),
           seconds > 0, seconds < Double(Int.max) / 1_000 { return Int(seconds * 1_000) }
        return nil
    }

    var originalLanguage: String? {
        let extra = self["extra"] as? Record
        let language = text("original_language", "originalLanguage") ?? extra?.text("original_language", "originalLanguage")
        if let language {
            let lower = language.lowercased().replacingOccurrences(of: "_", with: "-")
            return ["한국어", "korean", "조선말"].contains(lower) ? "ko" : lower
        }
        return nil
    }

    func media(library: Int, fallback: String, previous: Media? = nil, continuing: Bool = false) -> Media? {
        guard library > 0, isPublicLocal else { return nil }
        if let view = self["library_view_id"], !(view is NSNull), positive("library_view_id") != library {
            return nil
        }
        let type: String
        switch text("item_type", "type", "metadata_type") ?? integer("metadata_type").map(String.init) ?? fallback {
        case "1", "movie": type = "movie"
        case "2", "show", "tv": type = "show"
        case "3", "season": type = "season"
        case "4", "episode": type = "episode"
        default: return nil
        }
        // Continue rows can have their own history ID. It must never become a playback ID.
        let primary = continuing ? "metadata_item_id" : "id"
        let alternate = continuing ? "id" : "metadata_item_id"
        if self[primary] != nil, !(self[primary] is NSNull), positive(primary) == nil { return nil }
        guard let id = positive(primary) ?? positive(alternate) ?? previous?.id else { return nil }
        let season = integer("season_number") ??
            (type == "season" ? integer("logical_season_no", "base_season_no", "index_") : nil)
        let defaultTitle = type == "season" ? season.map { "시즌 \($0)" } ?? "시즌" : "제목 없음"
        let title = text("title", "name") ?? previous?.title ?? defaultTitle
        var item = Media(id: id, libraryID: library, title: title, type: type)
        item.viewItemID = positive("view_item_id") ?? previous?.viewItemID
        item.showID = positive("show_id") ?? previous?.showID
        if item.playable, item.viewItemID != nil {
            item.partID = positive("part_id")
            if item.partID == nil, self["part_id"] == nil, previous?.id == id,
               previous?.viewItemID == item.viewItemID { item.partID = previous?.partID }
        }
        item.showTitle = text("show_title") ?? previous?.showTitle
        item.summary = text("summary", "overview") ?? previous?.summary ?? ""
        let artwork = continuing ? text("poster_url", "show_thumb_url", "thumb_url") :
            text("thumb_url", "still_url", "thumbnail_url", "poster_url", "show_thumb_url")
        item.poster = artwork ?? previous?.poster
        item.backdrop = text("art_url", "backdrop_url", "show_art_url") ?? previous?.backdrop
        item.year = integer("year", "production_year") ?? previous?.year
        item.season = season ?? previous?.season
        item.episode = integer("episode_number") ?? (type == "episode" ? integer("index_") : nil) ?? previous?.episode
        item.durationMS = duration ?? previous?.durationMS ?? 0
        item.watched = watchedState ?? previous?.watched ?? false
        item.resumeMS = item.watched ? 0 : Swift.max(0, integer("position_ms") ?? previous?.resumeMS ?? 0)
        item.language = originalLanguage ?? previous?.language
        return item
    }
}

private extension Array where Element == Media {
    func uniqueItems() -> [Media] {
        var seen = Set<String>()
        return filter { seen.insert($0.key).inserted }
    }
}

extension ShyniClient {
    func libraries() async throws -> [Library] {
        let data = try await json("/libraries")
        let rows = try data.rows("items", "libraries", "views")
        var seen = Set<Int>()
        return rows.compactMap { row in
            guard row.isPublicLocal, let id = row.positive("id") ?? row.positive("library_view_id") else { return nil }
            let type: String
            switch row.text("type", "content_type") {
            case "movie", "movies": type = "movie"
            case "tv", "shows", "show": type = "tv"
            default: return nil
            }
            guard seen.insert(id).inserted else { return nil }
            return Library(id: id, title: row.text("name", "title") ?? "라이브러리 \(id)", type: type)
        }
    }

    func continueWatching() async throws -> [Media] {
        let data = try await json("/continue-watching", query: ["limit": "30"])
        let rows = try data.rows("items", "results")
        return rows.compactMap { row -> Media? in
            guard let view = row.positive("library_view_id"),
                  let item = row.media(library: view, fallback: "movie", continuing: true),
                  item.playable, !item.watched else { return nil }
            // A fresh next episode legitimately has a zero position.
            return item
        }.uniqueItems()
    }

    /// Shyni returns the whole sorted catalog. Limit conversion for home shelves and
    /// query watch history only for visible playable rows, never an entire library.
    private func catalog(_ library: Library, recentLimit: Int?) async throws -> [Media] {
        guard library.id > 0, ["tv", "movie"].contains(library.type) else { throw ShyniError.invalidResponse }
        let shows = library.type == "tv"
        let route = shows ? "shows" : "movies"
        let kind = shows ? "show" : "movie"
        let sort = recentLimit == nil ? "title" : (shows ? "latest_episode" : "added")
        let result = try await json("/libraries/\(library.id)/\(route)", query: [
            "sort": sort, "sort_dir": recentLimit == nil ? "asc" : "desc"
        ])
        let rows = try result.rows("items", "results", route)
        var items: [Media] = []
        var seen = Set<String>()
        for row in rows {
            if let recentLimit, items.count >= recentLimit { break }
            try Task.checkCancellation()
            guard let item = row.media(library: library.id, fallback: kind),
                  item.type == kind, seen.insert(item.key).inserted else { continue }
            items.append(item)
        }
        return items
    }

    func items(_ library: Library) async throws -> [Media] {
        try await catalog(library, recentLimit: nil)
    }

    func recent(_ library: Library, limit: Int = 16) async throws -> [Media] {
        guard limit > 0 else { return [] }
        let rows = try await catalog(library, recentLimit: limit)
        return try await withProgress(rows)
    }

    func search(_ query: String, libraries: [Library]) async throws -> [Media] {
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !libraries.isEmpty else { return [] }
        let scopes = Dictionary(libraries.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        var matches = [(item: Media, rank: Int)]()
        let rank = TitleRank(text)
        func append(_ response: Record, library: Library? = nil) throws {
            for row in try response.rows("items", "results").prefix(200) {
                guard let view = library ?? row.positive("library_view_id").flatMap({ scopes[$0] }) else { continue }
                let kind = view.type == "tv" ? "show" : "movie"
                guard let item = row.media(library: view.id, fallback: kind), item.type == kind else { continue }
                matches.append((item, rank.score(row)))
            }
        }
        do {
            let result = try await json("/search", query: ["q": text, "types": "movie,tv", "limit": "200"])
            try append(result)
        } catch let error as ShyniHTTPError where [404, 405, 501].contains(error.status) {
            // Older servers expose only per-View search. Never enumerate unauthorized Views.
            for library in libraries {
                try Task.checkCancellation()
                let result = try await json("/libraries/\(library.id)/search", query: [
                    "q": text, "limit": "200", "metadata_type": library.type == "tv" ? "2" : "1"
                ])
                try append(result, library: library)
            }
        }
        let direct = matches.filter { $0.rank < 4 }
        return (direct.isEmpty ? matches : direct).sorted { $0.rank < $1.rank }
            .map { $0.item }.uniqueItems()
    }

    func detail(_ item: Media) async throws -> Media {
        guard item.id > 0, item.libraryID > 0 else { throw ShyniError.invalidResponse }
        var selected = item
        if item.type == "movie" || item.type == "show" {
            let path = "/libraries/\(item.libraryID)/\(item.type == "movie" ? "movies" : "shows")/\(item.id)"
            let response: Record
            do {
                response = try await json(path, query: ["fields": "full"])
            } catch let error as ShyniHTTPError where [400, 422].contains(error.status) {
                response = try await json(path)
            }
            guard let media = response.media(library: item.libraryID, fallback: item.type, previous: item),
                  media.type == item.type else { throw ShyniError.invalidResponse }
            selected = media
        } else if item.type == "episode", let showID = item.showID {
            // There is no GET /episodes/{id}. Resolve missing view IDs from the actual
            // season route, without guessing an episode's identity from its number.
            let series = Media(id: showID, libraryID: item.libraryID, title: item.displayTitle, type: "show")
            if item.viewItemID == nil, let number = item.season,
               let season = try await children(series).first(where: { $0.season == number }),
               let match = try await children(season).first(where: { $0.id == item.id }) {
                selected = match
            }
        }
        guard selected.playable else { return selected }
        let items = try await withProgress([selected])
        return items.first ?? selected
    }

    func children(_ item: Media) async throws -> [Media] {
        guard item.id > 0, item.libraryID > 0 else { throw ShyniError.invalidResponse }
        let root = "/libraries/\(item.libraryID)/shows"
        if item.type == "show" {
            let response = try await json("\(root)/\(item.id)/seasons", query: ["platform": "mobile"])
            return try response.rows("items", "seasons", "results").compactMap { row -> Media? in
                guard var season = row.media(library: item.libraryID, fallback: "season"),
                      season.type == "season" else { return nil }
                season.showID = item.id
                season.showTitle = season.showTitle ?? item.title
                season.language = season.language ?? item.language
                season.poster = season.poster ?? item.poster
                return season
            }.uniqueItems()
        }
        guard item.type == "season" else { return [] }
        guard let showID = item.showID, showID > 0 else { throw ShyniError.invalidResponse }
        var episodes: [Media] = []
        var seen = Set<String>()
        var offset = 0
        repeat {
            try Task.checkCancellation()
            let result = try await json("\(root)/\(showID)/seasons/\(item.id)/episodes",
                                        query: ["limit": "100", "offset": String(offset)])
            let rows = try result.rows("items", "episodes", "results")
            let previous = episodes.count
            for row in rows {
                guard var episode = row.media(library: item.libraryID, fallback: "episode"),
                      episode.type == "episode", seen.insert(episode.key).inserted else { continue }
                episode.showID = showID
                episode.showTitle = episode.showTitle ?? item.showTitle
                episode.season = episode.season ?? item.season
                episode.language = episode.language ?? item.language
                episodes.append(episode)
            }
            offset += rows.count
            if rows.count != 100 || episodes.count == previous { break }
        } while offset < 10_000
        return try await withProgress(episodes)
    }

    func withProgress(_ items: [Media]) async throws -> [Media] {
        var result = items
        let playable = items.indices.filter { items[$0].playable }
        let groups = Dictionary(grouping: playable, by: { items[$0].libraryID })
        for (libraryID, indices) in groups {
            for start in stride(from: 0, to: indices.count, by: 100) {
                try Task.checkCancellation()
                let batch = indices[start..<min(start + 100, indices.count)]
                let ids = batch.map { String(items[$0].id) }.joined(separator: ",")
                let response: Record
                do {
                    response = try await json("/playback/progress", query: [
                        "item_ids": ids, "library_view_id": String(libraryID)
                    ])
                } catch let error as ShyniHTTPError where error.status != 403 {
                    // A missing optional history batch should never hide playable episodes.
                    continue
                }
                var byID = response["progress"] as? Record ?? response
                let rows = response["items"] as? [Record] ?? response["progress"] as? [Record] ?? [response]
                for row in rows {
                    if let id = row.integer("metadata_item_id", "item_id", "id") { byID[String(id)] = row }
                }
                for index in batch {
                    let item = items[index]
                    let row = byID[String(item.id)] as? Record
                    if let row {
                        guard row.isPublicLocal else { continue }
                        if let id = row["metadata_item_id"], !(id is NSNull), row.positive("metadata_item_id") != item.id { continue }
                        if let view = row["library_view_id"], !(view is NSNull), row.positive("library_view_id") != libraryID { continue }
                        if let entry = row["view_item_id"], !(entry is NSNull), row.positive("view_item_id") != item.viewItemID { continue }
                    }
                    let watched = row?.watchedState ?? false
                    result[index].watched = watched
                    result[index].resumeMS = watched ? 0 : max(0, row?.integer("position_ms") ?? 0)
                    if let row, result[index].resumeMS > 0, let part = row["part_id"], !(part is NSNull) {
                        // Do not seek into one physical file with another file's timestamp.
                        guard let savedPart = row.positive("part_id"), item.viewItemID != nil,
                              item.partID == nil || item.partID == savedPart else {
                            result[index].resumeMS = 0
                            continue
                        }
                        result[index].partID = savedPart
                    }
                    if items[index].durationMS <= 0 { result[index].durationMS = row?.duration ?? 0 }
                }
            }
        }
        return result
    }

    func setWatched(_ item: Media, watched: Bool) async throws {
        guard item.playable, item.id > 0, item.libraryID > 0,
              let viewID = item.viewItemID, viewID > 0 else {
            throw ShyniError.server("시청 상태를 바꿀 영상을 다시 선택하세요.")
        }
        let versions = try await json("/playback/versions", method: "POST", body: [
            "metadata_item_id": item.id, "library_view_id": item.libraryID, "view_item_id": viewID,
            "platform": "mobile", "client_app": "ios", "device_id": session.deviceID
        ])
        // The physical metadata ID can differ from a merged movie's representative.
        let source = versions["source_info"] as? Record
        var candidates = versions["options"] as? [Record] ?? []
        if let source { candidates.append(source) }
        candidates = candidates.filter { $0.positive("part_id") != nil && $0.positive("metadata_item_id") != nil }
        let owners = Dictionary(grouping: candidates, by: { $0.positive("part_id") })
        let unambiguous = candidates.filter {
            Set(owners[$0.positive("part_id"), default: []].compactMap { $0.positive("metadata_item_id") }).count == 1
        }
        let exact = unambiguous.first { $0.positive("metadata_item_id") == item.id }
        let matching = unambiguous.filter { row in
            if item.type == "movie" { return true }
            guard let season = item.season, let episode = item.episode else { return false }
            return row.integer("season_number") == season && row.integer("episode_number") == episode
        }
        let preferred = matching.first { $0.positive("part_id") == source?.positive("part_id") }
        let fallback = Set(matching.compactMap { $0.positive("part_id") }).count == 1 ? matching.first : nil
        guard let file = exact ?? preferred ?? fallback, let id = file.positive("metadata_item_id"),
              let part = file.positive("part_id") else {
            throw ShyniError.server("시청 상태를 바꿀 파일을 식별할 수 없습니다.")
        }
        let reply = try await json("/continue-watching/\(id)/watch-state", method: "PUT", body: [
            "part_id": part, "watched": watched, "library_view_id": item.libraryID, "view_item_id": viewID
        ])
        guard reply.flag("ok") == true, reply.flag("watched") == watched else {
            throw ShyniError.server("시청 상태 변경을 확인하지 못했습니다. 새로고침해 주세요.")
        }
    }
}

/// Prefer exact and partial title matches, retaining the server's alias results if none match.
private struct TitleRank {
    private let needle: String
    private let initials: Bool
    private let terms: [String]

    init(_ query: String) {
        let value = Self.normalized(query)
        needle = value
        initials = value.unicodeScalars.allSatisfy { (0x1100...0x1112).contains($0.value) }
        terms = query.components(separatedBy: CharacterSet.alphanumerics.inverted)
            .map(Self.normalized).filter { !$0.isEmpty }
    }

    private static func normalized(_ value: String) -> String {
        let text = value.precomposedStringWithCompatibilityMapping.lowercased()
        return text.components(separatedBy: CharacterSet.alphanumerics.inverted).joined()
    }

    func score(_ row: Record) -> Int {
        guard !needle.isEmpty else { return 0 }
        let fields = ["title", "original_title", "sort_title", "metadata_code"]
            .compactMap { row.text($0) }.map(Self.normalized)
        if fields.contains(needle) { return 0 }
        if fields.contains(where: { $0.hasPrefix(needle) }) { return 1 }
        if fields.contains(where: { $0.contains(needle) }) { return 2 }
        if terms.count > 1 && fields.contains(where: { field in terms.allSatisfy { field.contains($0) } }) { return 3 }
        if initials {
            for field in fields {
                var consonants = ""
                for scalar in field.unicodeScalars {
                    let code = scalar.value
                    if (0xAC00...0xD7A3).contains(code), let initial = UnicodeScalar(0x1100 + (code - 0xAC00) / 588) {
                        consonants.unicodeScalars.append(initial)
                    } else {
                        consonants.unicodeScalars.append(scalar)
                    }
                }
                if consonants.range(of: needle, options: .literal) != nil { return 3 }
            }
        }
        return 4
    }
}
