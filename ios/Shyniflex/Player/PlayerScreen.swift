import AVFoundation
import Combine
import SwiftUI
import UIKit

private let playerGold = Color(red: 1, green: 0.74, blue: 0.34)

/// Use AVPlayerLayer directly so that transport controls, subtitle choice, and the
/// progress clock all have one owner, including during a server-side HLS seek.
private final class VideoSurface: UIView {
    override class var layerClass: AnyClass { AVPlayerLayer.self }
    var video: AVPlayerLayer { layer as! AVPlayerLayer }
}

private struct VideoCanvas: UIViewRepresentable {
    let player: AVPlayer
    let fill: Bool

    func makeUIView(context: Context) -> VideoSurface {
        let view = VideoSurface()
        view.backgroundColor = .black
        view.video.player = player
        return view
    }

    func updateUIView(_ view: VideoSurface, context: Context) {
        if view.video.player !== player { view.video.player = player }
        view.video.videoGravity = fill ? .resizeAspectFill : .resizeAspect
    }

    static func dismantleUIView(_ view: VideoSurface, coordinator: ()) {
        view.video.player = nil
    }
}

@MainActor
struct PlayerScreen: View {
    @StateObject private var playback: CinemaPlayback
    @Environment(\.scenePhase) private var phase
    let onClose: () -> Void
    @State private var settings = false
    @State private var fill = false
    @State private var controls = true
    @State private var preview: Double?
    @State private var activity = 0
    @State private var skipDirection = 0
    @State private var skipID = 0

    init(client: ShyniClient, item: Media, startMS: Int, quality: VideoQuality, onClose: @escaping () -> Void) {
        _playback = StateObject(wrappedValue: CinemaPlayback(client: client, item: item, startMS: startMS, quality: quality))
        self.onClose = onClose
    }

    var body: some View {
        GeometryReader { area in
            ZStack {
                Color.black.ignoresSafeArea()
                VideoCanvas(player: playback.player, fill: fill)
                    .ignoresSafeArea().allowsHitTesting(false)
                HLSCorrection(picture: playback.picture, captions: playback.captions, fill: fill)
                    .ignoresSafeArea().allowsHitTesting(false)
                videoTap(width: area.size.width)
                CaptionOverlay(model: playback.captions, raised: controls)
                    .allowsHitTesting(false)
                if playback.closing {
                    ProgressView().tint(.white)
                } else if let error = playback.failure {
                    failureView(error)
                } else {
                    if controls { controlPanel.transition(.opacity) }
                    if playback.loading { ProgressView().tint(.white).scaleEffect(1.25) }
                    if skipDirection != 0 {
                        skipFeedback.padding(.horizontal, 22).allowsHitTesting(false)
                    }
                }
            }
        }
        .tint(playerGold)
        .foregroundStyle(.white)
        .buttonStyle(.plain)
        .preferredColorScheme(.dark)
        .statusBarHidden()
        .interactiveDismissDisabled()
        .sheet(isPresented: $settings) {
            PlaybackSettings(playback: playback, captions: playback.captions)
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
        }
        .task { await playback.run() }
        .task(id: activity) {
            guard controls, !settings, !UIAccessibility.isVoiceOverRunning else { return }
            do { try await Task.sleep(nanoseconds: 4_000_000_000) } catch { return }
            if playback.playing && !playback.loading && preview == nil {
                withAnimation(.easeOut(duration: 0.2)) { controls = false }
            }
        }
        .task(id: skipID) {
            guard skipDirection != 0 else { return }
            do { try await Task.sleep(nanoseconds: 700_000_000) } catch { return }
            skipDirection = 0
        }
        .onChange(of: settings) { _ in activity += 1 }
        .onChange(of: playback.loading) { _ in activity += 1 }
        .onChange(of: phase) { value in
            if value == .background { pause() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { note in
            if let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
               AVAudioSession.InterruptionType(rawValue: raw) == .began { pause() }
        }
        .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemDidPlayToEndTime)
            .receive(on: DispatchQueue.main)) { note in
                playback.reachedEnd(note.object as? AVPlayerItem, onClose: onClose)
            }
        .onReceive(NotificationCenter.default.publisher(for: .AVPlayerItemFailedToPlayToEndTime)
            .receive(on: DispatchQueue.main)) { note in
                playback.failedToEnd(note.object as? AVPlayerItem)
            }
        .onDisappear { if !settings { playback.releasePlayer() } }
    }

    private func pause() {
        playback.pause()
        controls = true
        activity += 1
    }

    private func videoTap(width: CGFloat) -> some View {
        Color.clear.contentShape(Rectangle())
            .gesture(SpatialTapGesture(count: 2).onEnded { tap in
                let direction = tap.location.x < width * 0.5 ? -1 : 1
                skip(direction)
            }.exclusively(before: TapGesture().onEnded {
                withAnimation(.easeOut(duration: 0.15)) { controls.toggle() }
                activity += 1
            }))
            .accessibilityHidden(true)
    }

    private func skip(_ direction: Int) {
        guard playback.ready, !playback.loading else { return }
        playback.seek(playback.positionMS + direction * 10_000)
        skipDirection = direction
        skipID += 1
        activity += 1
    }

    private var skipFeedback: some View {
        HStack {
            if skipDirection > 0 { Spacer() }
            HStack(spacing: 6) {
                if skipDirection < 0 { Image(systemName: "backward.fill") }
                Text("10초").font(.callout.bold())
                if skipDirection > 0 { Image(systemName: "forward.fill") }
            }
            .padding(.vertical, 12).padding(.horizontal, 16)
            .background(.black.opacity(0.7), in: Capsule())
            if skipDirection < 0 { Spacer() }
        }
    }

    private var controlPanel: some View {
        ZStack {
            LinearGradient(colors: [.black.opacity(0.8), .clear, .clear, .black.opacity(0.88)],
                           startPoint: .top, endPoint: .bottom)
                .ignoresSafeArea()
                .allowsHitTesting(false)
            VStack(spacing: 0) {
                HStack(spacing: 10) {
                    control("chevron.down", label: "재생 닫기") { playback.close(onClose) }
                    VStack(alignment: .leading, spacing: 4) {
                        Text(playback.item.displayTitle).font(.headline).lineLimit(1)
                        Text([playback.item.episodeLabel, playback.quality.title]
                            .filter { !$0.isEmpty }.joined(separator: "   ·   "))
                            .font(.caption.weight(.semibold)).foregroundStyle(playerGold)
                    }
                    Spacer(minLength: 0)
                    control(fill ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right",
                            label: fill ? "원래 비율로 맞추기" : "화면 채우기") {
                        fill.toggle()
                        activity += 1
                    }
                    control("slider.horizontal.3", label: "재생 설정") { settings = true }
                }
                Spacer(minLength: 0)
                timeline
            }
            .padding(.horizontal, 14).padding(.vertical, 8)
            if playback.ready && !playback.loading {
                HStack(spacing: 28) {
                    control("gobackward.10", label: "10초 뒤로", size: 26) { skip(-1) }
                    Button {
                        playback.toggle()
                        activity += 1
                    } label: {
                        Image(systemName: playback.playing ? "pause.fill" : "play.fill")
                            .font(.system(size: 26, weight: .bold))
                            .frame(width: 62, height: 62)
                            .foregroundStyle(.black)
                            .background(playerGold, in: Circle())
                    }
                    .accessibilityLabel(playback.playing ? "일시 정지" : "재생")
                    control("goforward.10", label: "10초 앞으로", size: 26) { skip(1) }
                }
            }
        }
    }

    private func control(_ symbol: String, label: String, size: CGFloat = 18, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.system(size: size, weight: .semibold))
                .frame(width: 44, height: 44)
                .background(.black.opacity(0.5), in: Circle())
        }
        .accessibilityLabel(label)
    }

    private var timeline: some View {
        let total = Double(max(1, playback.durationMS))
        return VStack(spacing: 0) {
            if playback.savingFailed {
                Text("시청 기록을 저장하지 못했습니다. 다시 시도합니다.")
                    .font(.footnote).foregroundStyle(playerGold)
            }
            HStack {
                Text(PlaybackClock.timeLabel(Int(preview ?? Double(playback.positionMS))))
                Spacer()
                Button { settings = true } label: {
                        Label(String(format: "%.3g×", playback.speed), systemImage: "captions.bubble")
                        .font(.callout.weight(.medium))
                        .padding(.horizontal, 12).frame(height: 44)
                }.accessibilityLabel("자막과 배속 설정")
                Spacer()
                Text(playback.durationMS > 0 ? PlaybackClock.timeLabel(playback.durationMS) : "--:--")
            }
            .font(.caption.weight(.semibold)).monospacedDigit()
            Slider(value: Binding(
                get: { min(total, preview ?? Double(playback.positionMS)) },
                set: { preview = $0 }
            ), in: 0...total, onEditingChanged: { editing in
                if !editing, let position = preview {
                    playback.seek(Int(position))
                    preview = nil
                }
                activity += 1
            })
            .disabled(!playback.ready || playback.durationMS <= 0)
            .accessibilityLabel("재생 위치")
        }.padding(.horizontal, 6)
    }

    private func failureView(_ message: String) -> some View {
        VStack(spacing: 14) {
            Image(systemName: "exclamationmark.circle").font(.largeTitle).foregroundStyle(playerGold)
            Text(message).multilineTextAlignment(.center).font(.headline)
            Button("현재 위치에서 다시 재생") { playback.retry() }
                .buttonStyle(.borderedProminent).foregroundStyle(.black)
            if playback.quality != .medium {
                Button("720p 변환으로 재생") { playback.retry(.medium) }
                    .buttonStyle(.bordered)
            }
            Button("목록으로 돌아가기") { playback.close(onClose) }.frame(minHeight: 44)
        }
        .padding(22).frame(maxWidth: 500)
    }
}

@MainActor
private struct CaptionOverlay: View {
    @ObservedObject var model: PlaybackCaptions
    let raised: Bool

    var body: some View {
        VStack {
            Spacer()
            if !model.text.isEmpty {
                Text(verbatim: model.text)
                    .font(.system(size: CGFloat(model.fontSize), weight: .semibold))
                    .multilineTextAlignment(.center)
                    .lineLimit(5)
                    .minimumScaleFactor(0.7)
                    .shadow(color: .black, radius: 2)
                    .padding(.horizontal, 8).padding(.vertical, 4)
                    .background(.black.opacity(0.45), in: RoundedRectangle(cornerRadius: 6))
            }
        }
        .padding(.horizontal, 16)
        .padding(.bottom, raised ? 95 : 22)
    }
}

@MainActor
private struct PlaybackSettings: View {
    @ObservedObject var playback: CinemaPlayback
    @ObservedObject var captions: PlaybackCaptions
    @Environment(\.dismiss) private var dismiss
    private let speeds: [Float] = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2]

    var body: some View {
        NavigationStack {
            List {
                Section("재생") {
                    Picker("화질", selection: Binding(get: { playback.quality }, set: playback.changeQuality)) {
                        ForEach(VideoQuality.allCases) { option in
                            Text(option.title).tag(option)
                        }
                    }.pickerStyle(.segmented)
                    Picker("재생 속도", selection: Binding(get: { playback.speed }, set: playback.setSpeed)) {
                        ForEach(speeds, id: \.self) { speed in
                            Text(String(format: "%.3g×", speed)).tag(speed)
                        }
                    }
                }
                PictureOptions(picture: playback.picture, showingEmbedded: captions.showingEmbedded)
                if captions.spoken.count > 1 {
                    Section("음성") {
                        ForEach(captions.spoken.indices, id: \.self) { index in
                            choice(captions.spoken[index].displayName, selected: captions.selectedAudio == index) {
                                captions.chooseAudio(index)
                            }
                        }
                    }
                }
                subtitleOptions
                if captions.canAdjust {
                    Section("자막 표시") {
                        Stepper("크기 \(Int(captions.fontSize))", value: $captions.fontSize, in: 14...40, step: 1)
                        Stepper(String(format: "자막 지연 %+.1f초", Double(captions.delayMS) / 1000),
                                value: $captions.delayMS, in: -10_000...10_000, step: 100)
                    }
                }
            }
            .navigationTitle("재생 설정")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("완료") { dismiss() } }
            }
        }
        .tint(playerGold)
        .preferredColorScheme(.dark)
    }

    private var subtitleOptions: some View {
        Section("자막") {
            choice("한국어 자동", selected: captions.selection == .automatic) { captions.choose(.automatic) }
            choice("자막 끄기", selected: captions.selection == .off) { captions.choose(.off) }
            ForEach(captions.embedded.indices, id: \.self) { index in
                choice(captions.embedded[index].displayName + " · 내장", selected: captions.selection == .embedded(index)) {
                    captions.choose(.embedded(index))
                }
            }
            ForEach(captions.external) { track in
                choice(track.title + " · 서버", selected: captions.selection == .external(track.id)) {
                    captions.choose(.external(track.id))
                }
            }
            if captions.lookingUp || captions.loading { ProgressView("자막을 불러오는 중") }
            if let warning = captions.warning {
                Text(warning).font(.footnote)
                if captions.external.isEmpty { Button("자막 목록 다시 확인") { captions.lookupExternal() } }
            }
        }
    }

    private func choice(_ label: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Text(label).foregroundStyle(.white)
                Spacer()
                if selected { Image(systemName: "checkmark").foregroundStyle(playerGold) }
            }
            .contentShape(Rectangle())
        }
        .accessibilityValue(selected ? "선택됨" : "")
    }
}
