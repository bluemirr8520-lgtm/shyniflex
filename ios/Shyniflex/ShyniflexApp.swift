import SwiftUI

@main
struct ShyniflexApp: App {
    @StateObject private var account = AccountStore()
    var body: some Scene {
        WindowGroup {
            Group {
                if let client = account.client {
                    BrowserRoot(client: client).id(ObjectIdentifier(client))
                } else {
                    LoginScreen()
                }
            }
            .environmentObject(account)
            .preferredColorScheme(.dark)
            .tint(.cinemaGold)
        }
    }
}

extension Color {
    static let cinemaGold = Color(red: 1, green: 0.741, blue: 0.341)
    static let theater = Color(red: 0.047, green: 0.052, blue: 0.074)
    static let panel = Color(red: 0.102, green: 0.11, blue: 0.145)
}

struct Brand: View {
    var size: CGFloat = 29
    var body: some View {
        HStack(spacing: 9) {
            Image("CloudPlay").resizable().scaledToFit()
                .frame(width: size, height: size)
                .clipShape(RoundedRectangle(cornerRadius: size * 0.26, style: .continuous))
                .accessibilityHidden(true)
            Text("Shyniflex").font(.system(size: size * 0.78, weight: .bold, design: .rounded))
                .tracking(-0.6).foregroundColor(.white)
        }
    }
}

struct GoldButton: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.headline).frame(maxWidth: .infinity).padding(.vertical, 15)
            .background(Color.cinemaGold, in: Capsule()).foregroundColor(.black)
            .opacity(configuration.isPressed ? 0.7 : 1)
    }
}

struct LoginScreen: View {
    @EnvironmentObject var account: AccountStore
    @State private var address = ""
    @State private var username = ""
    @State private var password = ""
    @State private var code = ""
    @State private var challenge: String?
    @State private var pending = false
    @State private var message: String?
    @State private var reveal = false
    @FocusState private var focused: Field?
    enum Field: Hashable { case server, user, password, otp }

    var body: some View {
        ZStack {
            Color.theater.ignoresSafeArea()
            RadialGradient(colors: [Color(red: 0.15, green: 0.25, blue: 0.38), .clear],
                center: .topLeading, startRadius: 0, endRadius: 520).ignoresSafeArea()
            GeometryReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: 0) {
                        Brand(size: 46).padding(.bottom, 50)
                        Text(challenge == nil ? "서버에 로그인" : "2단계 인증")
                            .font(.title2.bold()).padding(.bottom, 8)
                        Text(challenge == nil ? "이용 중인 Shyni 서버의 정보를 입력하세요." : "인증 앱에 표시된 일회용 코드를 입력하세요.")
                            .font(.subheadline).foregroundStyle(.secondary).padding(.bottom, 24)
                        VStack(spacing: 12) {
                            if challenge == nil {
                                input(icon: "server.rack") {
                                    TextField("서버 주소 (https://)", text: $address).keyboardType(.URL)
                                        .textContentType(.URL).focused($focused, equals: .server)
                                        .submitLabel(.next).onSubmit { focused = .user }
                                        .accessibilityIdentifier("server")
                                }
                                input(icon: "person") {
                                    TextField("아이디", text: $username).textContentType(.username)
                                        .focused($focused, equals: .user).submitLabel(.next)
                                        .onSubmit { focused = .password }.accessibilityIdentifier("username")
                                }
                                input(icon: "lock") {
                                    Group {
                                        if reveal { TextField("비밀번호", text: $password) }
                                        else { SecureField("비밀번호", text: $password) }
                                    }
                                    .textContentType(.password).focused($focused, equals: .password)
                                    .submitLabel(.go).onSubmit(submit)
                                    Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                                        .accessibilityLabel(reveal ? "비밀번호 가리기" : "비밀번호 보기").tint(.secondary)
                                }
                            } else {
                                input(icon: "number") {
                                    TextField("인증 코드", text: $code).textContentType(.oneTimeCode)
                                        .keyboardType(.numberPad).focused($focused, equals: .otp)
                                        .onSubmit(submit)
                                }
                            }
                        }.disabled(pending).textInputAutocapitalization(.never).autocorrectionDisabled()
                        if let explanation = message ?? account.notice {
                            Text(explanation).font(.subheadline).foregroundColor(.cinemaGold).padding(.top, 14)
                        }
                        Button(action: submit) {
                            if pending { ProgressView().tint(.black) }
                            else { Text(challenge == nil ? "로그인" : "인증하고 로그인") }
                        }.buttonStyle(GoldButton()).padding(.top, 24)
                            .disabled(!canSubmit).opacity(canSubmit || pending ? 1 : 0.55)
                        if challenge != nil {
                            Button("로그인 화면으로 돌아가기") {
                                challenge = nil; code = ""; message = nil
                            }.disabled(pending).frame(maxWidth: .infinity).padding(.top, 16)
                        }
                    }
                    .frame(maxWidth: 420).padding(26)
                    .frame(maxWidth: .infinity, minHeight: proxy.size.height)
                }.scrollDismissesKeyboard(.interactively)
            }
        }
    }

    private func input<Content: View>(icon: String, @ViewBuilder content: () -> Content) -> some View {
        HStack(spacing: 14) {
            Image(systemName: icon).frame(width: 22).foregroundStyle(.secondary)
            content()
        }.padding(.horizontal, 17).frame(minHeight: 56)
            .background(.white.opacity(0.065), in: RoundedRectangle(cornerRadius: 15))
            .overlay(RoundedRectangle(cornerRadius: 15).stroke(.white.opacity(0.09)))
    }

    private var canSubmit: Bool {
        !pending && (challenge != nil ? !code.isEmpty : !address.isEmpty && !username.isEmpty && !password.isEmpty)
    }

    private func submit() {
        guard canSubmit else { return }
        focused = nil; pending = true; message = nil; account.notice = nil
        Task {
            defer { pending = false }
            do {
                try await account.login(server: address, username: username, password: password, challenge: challenge, code: code)
                password = ""; code = ""
            } catch LoginChallenge.totp(let value) {
                challenge = value; password = ""; code = ""; focused = .otp
            } catch { message = errorText(error) }
        }
    }
}
