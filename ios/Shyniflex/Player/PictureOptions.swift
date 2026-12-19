import SwiftUI

@MainActor
struct PictureOptions: View {
    @ObservedObject var picture: PlaybackPicture
    let showingEmbedded: Bool
    @State private var naming = false
    @State private var name = ""
    @State private var deleting = false

    var body: some View {
        Section("영상 보정") {
            Menu {
                ForEach(PlaybackPicture.presets.map { $0.name }, id: \.self) { preset($0) }
                if !picture.custom.isEmpty {
                    Section("내 프리셋") {
                        ForEach(picture.custom.keys.sorted(), id: \.self) { preset($0) }
                    }
                }
            } label: {
                HStack {
                    Text("프리셋").foregroundStyle(.white)
                    Spacer()
                    Text(picture.selected ?? "직접 조정")
                    Image(systemName: "chevron.up.chevron.down").font(.caption)
                }
            }
            adjustment("명암", value: picture.tuning.contrast, limits: -50...50) {
                picture.adjust(PictureTuning($0, picture.tuning.sharpness))
            }
            adjustment("선명도", value: picture.tuning.sharpness, limits: 0...50) {
                picture.adjust(PictureTuning(picture.tuning.contrast, $0))
            }
            if let warning = picture.warning {
                Text(warning).font(.footnote)
            } else if showingEmbedded && picture.hlsItem != nil {
                Text("변환 영상의 내장 자막을 표시하는 동안 보정을 잠시 끕니다.").font(.footnote)
            }
            HStack(spacing: 16) {
                Button("현재 값 저장") { name = ""; naming = true }
                if let selected = picture.selected, picture.custom[selected] != nil {
                    Button("삭제", role: .destructive) { deleting = true }
                        .confirmationDialog("‘\(selected)’ 프리셋을 삭제할까요?", isPresented: $deleting,
                                            titleVisibility: .visible) {
                            Button("삭제", role: .destructive) { picture.remove(selected) }
                        }
                }
                Spacer()
                Button("초기화") { picture.select("원본") }
            }
            .buttonStyle(.borderless)
            .alert("내 프리셋 저장", isPresented: $naming) {
                TextField("프리셋 이름", text: $name)
                Button("취소", role: .cancel) {}
                Button("저장") { picture.save(name) }.disabled(!picture.canSave(name))
            } message: {
                Text("사용하지 않은 이름을 24자 이내로 입력하세요.")
            }
        }
    }

    private func preset(_ name: String) -> some View {
        Button { picture.select(name) } label: {
            if picture.selected == name { Label(name, systemImage: "checkmark") }
            else { Text(name) }
        }
    }

    private func adjustment(_ title: String, value: Int, limits: ClosedRange<Double>,
                            set: @escaping (Int) -> Void) -> some View {
        HStack(spacing: 12) {
            Text(title).frame(minWidth: 52, alignment: .leading)
            Slider(value: Binding(get: { Double(value) }, set: { set(Int($0.rounded())) }),
                   in: limits, step: 1)
                .accessibilityLabel(title)
                .accessibilityValue(String(value))
            Text(String(value)).monospacedDigit().frame(minWidth: 32, alignment: .trailing)
        }
    }
}
