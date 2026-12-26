import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct ActorRootView: View {
    @ObservedObject var client: ActorClient
    @State private var selectedTab: Int = 2 // Keypad default
    @State private var dialNumber: String = ""
    @State private var pendingSmsAddress: String? = nil
    @State private var isKeypadExpanded: Bool = true
    @State private var isInsideSmsThread: Bool = false

    private func selectTab(_ index: Int) {
        if index == 2 && selectedTab == 2 {
            CallHaptics.controlTap()
            withAnimation(.easeInOut(duration: 0.2)) {
                isKeypadExpanded.toggle()
            }
            return
        }
        guard selectedTab != index else { return }
        CallHaptics.controlTap()
        selectedTab = index
        if index == 0 {
            client.markRecentsSeen()
            client.syncCallLog()
        } else if index == 3 {
            client.syncMessages()
        } else if index == 5 {
            client.requestDeviceState()
        }
        if index != 3 {
            isInsideSmsThread = false
        }
    }

    var body: some View {
        ZStack {
            Group {
                if client.isIncomingRinging {
                    IosIncomingCallScreen(client: client)
                } else if client.isInCall {
                    IosInCallScreen(client: client)
                } else if !client.isBound {
                    IosPairingScreen(client: client)
                } else {
                    VStack(spacing: 0) {
                        ZStack {
                            switch selectedTab {
                            case 0:
                                IosRecentsView(client: client) { number, slot in
                                    client.selectSimSlot(slot)
                                    dialNumber = number
                                    client.placeCall(number)
                                }
                            case 1:
                                IosContactsView(
                                    client: client,
                                    onCall: { number in
                                        dialNumber = number
                                        client.placeCall(number)
                                    },
                                    onMessage: { number in
                                        pendingSmsAddress = number
                                        selectTab(3)
                                    }
                                )
                            case 3:
                                IosMessagesView(
                                    client: client,
                                    openAddress: $pendingSmsAddress,
                                    isInThread: $isInsideSmsThread
                                )
                            case 4:
                                IosSettingsView(client: client)
                            case 5:
                                IosControlView(client: client)
                            default:
                                IosKeypadView(
                                    client: client,
                                    dialNumber: $dialNumber,
                                    isKeypadExpanded: $isKeypadExpanded,
                                    onMessage: { number in
                                        pendingSmsAddress = number
                                        selectTab(3)
                                    }
                                )
                            }
                        }
                        .frame(maxWidth: .infinity, maxHeight: .infinity)

                        if !(selectedTab == 3 && isInsideSmsThread) {
                            ActorBottomTabBar(
                                selectedTab: selectedTab,
                                isKeypadExpanded: isKeypadExpanded,
                                missedBadge: client.missedCallsCount,
                                messagesBadge: client.unreadMessagesCount,
                                activeColor: client.appAccentTheme.color,
                                onSelect: selectTab
                            )
                        }
                    }
                    .onChange(of: client.requestedTab) { next in
                        if let next {
                            selectTab(next)
                            client.requestedTab = nil
                        }
                    }
                }
            }

            if client.isBound && !client.isInCall && !client.isIncomingRinging,
               let bubble = client.activeReplyBubble {
                VStack {
                    IosReplyBubbleOverlay(
                        bubble: bubble,
                        onExpandReply: {
                            client.pauseReplyBubbleAutoDismiss()
                        },
                        onSendReply: { text in
                            client.sendQuickReply(bubble: bubble, text: text)
                        },
                        onOpenThread: {
                            let target = bubble.address
                            client.dismissReplyBubble()
                            selectTab(3)
                            client.requestedThreadAddress = target
                        },
                        onCopyOtp: { code in
                            client.copyOtp(code)
                        },
                        onDismiss: {
                            client.dismissReplyBubble()
                        }
                    )
                    .id(bubble.id)
                    .padding(.horizontal, 12)
                    .padding(.top, 8)
                    Spacer()
                }
                .transition(.move(edge: .top).combined(with: .opacity))
                .zIndex(20)
            }

            if let ussd = client.ussdSession {
                IosUssdOverlay(
                    session: ussd,
                    onReply: { reply in
                        client.sendUssdReply(reply)
                    },
                    onDismiss: {
                        client.dismissUssdDialog()
                    }
                )
            }
        }
        .animation(.spring(response: 0.34, dampingFraction: 0.86), value: client.activeReplyBubble?.id)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background((client.isInCall ? Color(red: 0.07, green: 0.11, blue: 0.18) : Color(.systemBackground)).ignoresSafeArea())
        .onChange(of: client.callState) { next in
            if next == .idle {
                dialNumber = ""
            }
        }
    }
}

struct IosReplyBubbleOverlay: View {
    let bubble: IncomingReplyBubble
    let onExpandReply: () -> Void
    let onSendReply: (String) -> Void
    let onOpenThread: () -> Void
    let onCopyOtp: (String) -> Void
    let onDismiss: () -> Void

    @State private var isReplying = false
    @State private var draft = ""
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 10) {
                RoundedRectangle(cornerRadius: 12)
                    .fill(
                        LinearGradient(
                            colors: bubble.otpCode != nil
                                ? [Color(red: 0.05, green: 0.56, blue: 0.34), Color(red: 0.02, green: 0.38, blue: 0.24)]
                                : [Color(red: 0.30, green: 0.87, blue: 0.44), Color(red: 0.12, green: 0.72, blue: 0.30)],
                            startPoint: .top,
                            endPoint: .bottom
                        )
                    )
                    .frame(width: 40, height: 40)
                    .overlay(
                        Image(systemName: bubble.otpCode != nil ? "lock.shield.fill" : "message.fill")
                            .font(.system(size: 18, weight: .bold))
                            .foregroundColor(.white)
                    )

                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(bubble.otpBrand ?? bubble.senderDisplay)
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.primary)
                            .lineLimit(1)
                        Text("SIM \(bubble.simSlot + 1)")
                            .font(.caption2.weight(.medium))
                            .foregroundColor(.secondary)
                    }
                    Text(bubble.body)
                        .font(.footnote)
                        .foregroundColor(.secondary)
                        .lineLimit(2)
                }
                Spacer(minLength: 4)
                Button(action: onDismiss) {
                    Image(systemName: "xmark")
                        .font(.caption.bold())
                        .foregroundColor(.secondary)
                        .padding(6)
                }
                .accessibilityLabel("Dismiss message bubble")
            }

            HStack(spacing: 8) {
                if let code = bubble.otpCode {
                    Button {
                        onCopyOtp(code)
                        copied = true
                    } label: {
                        Label(copied ? "Copied \(code)" : "Copy \(code)", systemImage: copied ? "checkmark.circle.fill" : "doc.on.doc")
                            .font(.caption.monospacedDigit().weight(.semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(Color(red: 0.08, green: 0.56, blue: 0.30))
                            .cornerRadius(14)
                    }
                }

                Button {
                    withAnimation(.easeOut(duration: 0.18)) {
                        isReplying.toggle()
                    }
                    if isReplying { onExpandReply() }
                } label: {
                    Label("Reply", systemImage: "arrowshape.turn.up.left.fill")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(Color(red: 0.08, green: 0.50, blue: 0.24))
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(Color(red: 0.20, green: 0.78, blue: 0.35).opacity(0.16))
                        .cornerRadius(14)
                }

                Button(action: onOpenThread) {
                    Text("Open")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.primary)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(Color(.secondarySystemBackground))
                        .cornerRadius(14)
                }
                Spacer()
            }

            if isReplying {
                HStack(spacing: 8) {
                    TextField("Reply to \(bubble.senderDisplay)...", text: $draft)
                        .font(.subheadline)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(Color(.secondarySystemBackground))
                        .cornerRadius(18)
                    Button {
                        let text = draft
                        draft = ""
                        onSendReply(text)
                    } label: {
                        Image(systemName: "arrow.up.circle.fill")
                            .font(.system(size: 30))
                            .foregroundColor(Color(red: 0.16, green: 0.76, blue: 0.32))
                    }
                    .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
        .padding(12)
        .background(Color(.systemBackground))
        .cornerRadius(20)
        .overlay(
            RoundedRectangle(cornerRadius: 20)
                .stroke(Color(red: 0.20, green: 0.78, blue: 0.35).opacity(0.32), lineWidth: 1)
        )
        .shadow(color: Color.black.opacity(0.14), radius: 14, x: 0, y: 6)
        .gesture(
            DragGesture(minimumDistance: 20)
                .onEnded { value in
                    if value.translation.height < -24 {
                        onDismiss()
                    }
                }
        )
    }
}

struct IosUssdOverlay: View {
    let session: UssdSessionState
    let onReply: (String) -> Void
    let onDismiss: () -> Void
    @State private var replyText: String = ""
    @FocusState private var replyFocused: Bool

    private var isInteractiveMenu: Bool {
        session.status == "menu" || session.canReply
    }

    var body: some View {
        ZStack {
            Color.black.opacity(0.55)
                .ignoresSafeArea()

            VStack(spacing: 14) {
                if session.status == "running" {
                    ProgressView()
                        .tint(.white)
                        .scaleEffect(1.2)
                    Text("Running USSD Code")
                        .font(.headline)
                        .foregroundColor(.white)
                } else if isInteractiveMenu {
                    Text("USSD Menu")
                        .font(.headline)
                        .foregroundColor(.white)
                } else {
                    Text(session.status == "error" ? "USSD Error" : "Carrier Response")
                        .font(.headline)
                        .foregroundColor(session.status == "error" ? Color(red: 1.0, green: 0.45, blue: 0.42) : .white)
                }

                Text("\(session.code) · SIM \(session.simSlot + 1)")
                    .font(.caption.monospaced())
                    .foregroundColor(Color(white: 0.72))

                ScrollView {
                    Text(session.message)
                        .font(.body)
                        .foregroundColor(.white)
                        .multilineTextAlignment(isInteractiveMenu ? .leading : .center)
                        .frame(maxWidth: .infinity, alignment: isInteractiveMenu ? .leading : .center)
                        .padding(.horizontal, 4)
                }
                .frame(maxHeight: 240)

                if isInteractiveMenu {
                    HStack(spacing: 8) {
                        TextField("Enter reply (e.g. 1)", text: $replyText)
                            .textFieldStyle(.plain)
                            .keyboardType(.default)
                            .submitLabel(.send)
                            .focused($replyFocused)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 10)
                            .foregroundColor(.white)
                            .background(Color.white.opacity(0.12))
                            .cornerRadius(10)
                            .onSubmit {
                                let trimmed = replyText.trimmingCharacters(in: .whitespacesAndNewlines)
                                guard !trimmed.isEmpty else { return }
                                replyText = ""
                                onReply(trimmed)
                            }

                        Button {
                            let trimmed = replyText.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !trimmed.isEmpty else { return }
                            replyText = ""
                            onReply(trimmed)
                        } label: {
                            Text("Send")
                                .font(.headline)
                                .foregroundColor(.white)
                                .padding(.horizontal, 16)
                                .padding(.vertical, 10)
                                .background(Color(red: 0.20, green: 0.78, blue: 0.35))
                                .cornerRadius(10)
                        }
                        .disabled(replyText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    .onAppear {
                        replyText = ""
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
                            replyFocused = true
                        }
                    }
                }

                Button {
                    onDismiss()
                } label: {
                    Text(isInteractiveMenu ? "Cancel Session" : (session.status == "running" ? "Cancel" : "Dismiss"))
                        .font(.headline)
                        .foregroundColor(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                        .background(Color(white: 0.28))
                        .cornerRadius(12)
                }
            }
            .padding(22)
            .frame(maxWidth: 330)
            .background(Color(red: 0.15, green: 0.15, blue: 0.16))
            .cornerRadius(20)
            .shadow(color: .black.opacity(0.45), radius: 24, y: 10)
            .padding(.horizontal, 24)
        }
    }
}

/// Half-transparent frosted glass call backdrop inspired by iOS wallpaper translucency.
/// iOS restricts third-party apps from reading the user's private Home Screen wallpaper image,
/// so we pair soft ambient color orbs with a dark-tinted `.ultraThinMaterial` glass layer.
struct GlassCallBackground: View {
    var body: some View {
        ZStack {
            LinearGradient(
                colors: [
                    Color(red: 0.08, green: 0.16, blue: 0.28),
                    Color(red: 0.06, green: 0.10, blue: 0.18),
                    Color(red: 0.11, green: 0.09, blue: 0.20)
                ],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )

            Circle()
                .fill(Color(red: 0.15, green: 0.62, blue: 0.68).opacity(0.42))
                .frame(width: 340, height: 340)
                .offset(x: -110, y: -240)
                .blur(radius: 75)

            Circle()
                .fill(Color(red: 0.34, green: 0.42, blue: 0.88).opacity(0.38))
                .frame(width: 360, height: 360)
                .offset(x: 130, y: -90)
                .blur(radius: 85)

            Circle()
                .fill(Color(red: 0.16, green: 0.72, blue: 0.45).opacity(0.24))
                .frame(width: 300, height: 300)
                .offset(x: -80, y: 260)
                .blur(radius: 80)

            Rectangle()
                .fill(.ultraThinMaterial)
                .opacity(0.55)

            Color.black.opacity(0.18)
        }
        .ignoresSafeArea()
    }
}

private func callerInitials(for title: String) -> String {
    let words = title.split(separator: " ").prefix(2)
    let letters = words.compactMap { $0.first }.map { String($0).uppercased() }.joined()
    if !letters.isEmpty && letters.rangeOfCharacter(from: .letters) != nil {
        return letters
    }
    return "#"
}

struct IosIncomingCallScreen: View {
    @ObservedObject var client: ActorClient

    private var callerTitle: String {
        client.contactName(for: client.activeNumber) ?? (client.activeNumber.isEmpty ? "Unknown Caller" : client.activeNumber)
    }

    var body: some View {
        ZStack {
            GlassCallBackground()

            VStack {
                VStack(spacing: 14) {
                    Text("SIM \(client.selectedSimSlot + 1) · Incoming Call")
                        .font(.subheadline.weight(.medium))
                        .foregroundColor(.white.opacity(0.82))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 6)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.18), lineWidth: 1))

                    Circle()
                        .fill(.ultraThinMaterial)
                        .frame(width: 94, height: 94)
                        .overlay(
                            Text(callerInitials(for: callerTitle))
                                .font(.system(size: 36, weight: .light))
                                .foregroundColor(.white)
                        )
                        .overlay(Circle().stroke(Color.white.opacity(0.25), lineWidth: 1))
                        .padding(.top, 6)

                    if let name = client.contactName(for: client.activeNumber) {
                        Text(name)
                            .font(.system(size: 38, weight: .regular))
                            .foregroundColor(.white)
                            .multilineTextAlignment(.center)
                        Text(client.activeNumber)
                            .font(.title3)
                            .foregroundColor(.white.opacity(0.75))
                    } else {
                        Text(callerTitle)
                            .font(.system(size: 38, weight: .regular))
                            .foregroundColor(.white)
                            .multilineTextAlignment(.center)
                    }
                }
                .padding(.top, 68)
                .padding(.horizontal, 24)

                Spacer()

                if client.isRingerSilenced {
                    Label("Ringtone Silenced", systemImage: "bell.slash.fill")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white.opacity(0.9))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 7)
                        .background(.ultraThinMaterial, in: Capsule())
                        .padding(.bottom, 18)
                } else {
                    Button {
                        client.silenceIncomingRinger(notifyPeer: true)
                    } label: {
                        Label("Silence (or press Volume)", systemImage: "speaker.slash.fill")
                            .font(.caption.weight(.medium))
                            .foregroundColor(.white.opacity(0.85))
                            .padding(.horizontal, 14)
                            .padding(.vertical, 7)
                            .background(.ultraThinMaterial, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .padding(.bottom, 18)
                }

                HStack(spacing: 72) {
                    VStack(spacing: 10) {
                        Button {
                            client.rejectIncomingCall()
                        } label: {
                            Image(systemName: "phone.down.fill")
                                .font(.system(size: 32))
                                .foregroundColor(.white)
                                .frame(width: 82, height: 82)
                                .background(Color(red: 1.0, green: 0.23, blue: 0.19).opacity(0.92))
                                .clipShape(Circle())
                                .shadow(color: Color.red.opacity(0.35), radius: 14, y: 6)
                        }
                        Text("Decline")
                            .font(.subheadline.weight(.medium))
                            .foregroundColor(.white.opacity(0.9))
                    }

                    VStack(spacing: 10) {
                        Button {
                            client.answerIncomingCall()
                        } label: {
                            Image(systemName: "phone.fill")
                                .font(.system(size: 32))
                                .foregroundColor(.white)
                                .frame(width: 82, height: 82)
                                .background(Color(red: 0.20, green: 0.78, blue: 0.35).opacity(0.94))
                                .clipShape(Circle())
                                .shadow(color: Color.green.opacity(0.35), radius: 14, y: 6)
                        }
                        Text("Accept")
                            .font(.subheadline.weight(.medium))
                            .foregroundColor(.white.opacity(0.9))
                    }
                }
                .padding(.bottom, 64)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }
}

struct AndroidSignalBarsView: View {
    let bars: Int
    let networkType: String
    let activeColor: Color

    var body: some View {
        HStack(alignment: .bottom, spacing: 3) {
            if !networkType.isEmpty {
                Text(networkType)
                    .font(.system(size: 9, weight: .bold))
                    .foregroundColor(bars > 0 ? activeColor : Color.gray.opacity(0.6))
            }
            HStack(alignment: .bottom, spacing: 2) {
                ForEach(1...4, id: \.self) { level in
                    RoundedRectangle(cornerRadius: 1)
                        .fill(level <= bars ? activeColor : Color.gray.opacity(0.28))
                        .frame(width: 3, height: CGFloat(4 + level * 3))
                }
            }
            .frame(height: 16, alignment: .bottom)
        }
    }
}

struct IosPairingScreen: View {
    @ObservedObject var client: ActorClient
    @State private var passcode = ""
    @State private var showManualIp = false
    @State private var showConfigImporter = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Connect to Actual Phone")
                            .font(.title.bold())
                        Text(client.statusDetail)
                            .font(.subheadline)
                            .foregroundColor(client.connectionState == .foundNeedsPasscode ? .green : .secondary)
                    }

                    if let error = client.errorBanner {
                        Text(error)
                            .font(.footnote)
                            .foregroundColor(.red)
                            .padding(12)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(Color.red.opacity(0.08))
                            .cornerRadius(12)
                    }

                    VStack(alignment: .leading, spacing: 14) {
                        Text("Enter the 6-digit passcode shown on your Actual phone over Wi-Fi or Hotspot. You only need to do this once.")
                            .font(.footnote)
                            .foregroundColor(.secondary)

                        TextField("000000", text: $passcode)
                            .keyboardType(.numberPad)
                            .multilineTextAlignment(.center)
                            .font(.system(size: 28, weight: .semibold, design: .monospaced))
                            .padding()
                            .background(Color(.secondarySystemBackground))
                            .cornerRadius(14)
                            .onChange(of: passcode) { newValue in
                                passcode = String(newValue.filter(\.isNumber).prefix(6))
                            }

                        Button {
                            client.submitPasscode(passcode)
                        } label: {
                            Text("Bind Phones")
                                .font(.headline)
                                .foregroundColor(.white)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 14)
                                .background(Color(red: 0.20, green: 0.78, blue: 0.35))
                                .cornerRadius(14)
                        }

                        Button {
                            client.startDiscovery()
                        } label: {
                            Text("Search Wi-Fi / Hotspot Again")
                                .font(.subheadline.weight(.medium))
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 10)
                        }
                        .buttonStyle(.bordered)
                    }
                    .padding(18)
                    .background(Color(.systemBackground))
                    .cornerRadius(18)
                    .shadow(color: .black.opacity(0.05), radius: 8, y: 2)

                    DisclosureGroup("Actual Phone Address (Optional)", isExpanded: $showManualIp) {
                        VStack(spacing: 10) {
                            TextField("192.168.43.1", text: $client.manualHostIp)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled(true)
                                .textFieldStyle(.roundedBorder)
                            Button("Connect to Address") {
                                client.connectWithManualIp(client.manualHostIp)
                            }
                            .buttonStyle(.borderedProminent)
                        }
                        .padding(.top, 8)
                    }
                    .font(.footnote)

                    VStack(alignment: .leading, spacing: 10) {
                        Label("Reinstalled Phone App? Restore Connection", systemImage: "folder.badge.gearshape")
                            .font(.subheadline.weight(.semibold))
                        Text("If you saved a connection backup file before uninstalling, pick it once to reconnect automatically without a new passcode.")
                            .font(.caption)
                            .foregroundColor(.secondary)

                        Button {
                            showConfigImporter = true
                        } label: {
                            Label("Restore from Backup File", systemImage: "square.and.arrow.down.on.square")
                                .font(.subheadline.weight(.semibold))
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 10)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(Color(red: 0.20, green: 0.78, blue: 0.35))

                        Button {
                            let pasted = UIPasteboard.general.string ?? ""
                            client.importPeerConfigJson(pasted)
                        } label: {
                            Label("Restore from Clipboard Text", systemImage: "doc.on.clipboard")
                                .font(.caption.weight(.medium))
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                    }
                    .padding(16)
                    .background(Color(.systemBackground))
                    .cornerRadius(16)
                    .shadow(color: .black.opacity(0.04), radius: 6, y: 2)
                    .fileImporter(
                        isPresented: $showConfigImporter,
                        allowedContentTypes: [.json],
                        allowsMultipleSelection: false
                    ) { result in
                        switch result {
                        case .success(let urls):
                            if let first = urls.first {
                                _ = client.importPeerConfigFile(url: first)
                            }
                        case .failure(let error):
                            client.errorBanner = "Could not open backup file: \(error.localizedDescription)"
                        }
                    }
                }
                .padding(24)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Color(.systemGroupedBackground).ignoresSafeArea())
            .navigationTitle("Phone")
            .navigationBarTitleDisplayMode(.inline)
        }
    }
}

struct IosKeypadView: View {
    @ObservedObject var client: ActorClient
    @Binding var dialNumber: String
    @Binding var isKeypadExpanded: Bool
    var onMessage: (String) -> Void = { _ in }

    private let rows: [[(String, String)]] = [
        [("1", ""), ("2", "ABC"), ("3", "DEF")],
        [("4", "GHI"), ("5", "JKL"), ("6", "MNO")],
        [("7", "PQRS"), ("8", "TUV"), ("9", "WXYZ")],
        [("*", ""), ("0", "+"), ("#", "")]
    ]

    private var t9Matches: [ContactEntry] {
        let q = dialNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty, !EmergencyGuard.isUssdCode(q) else { return [] }
        var pool: [ContactEntry] = client.contacts
        var seen = Set(pool.map { ActorClient.phoneMatchKey($0.phone) })
        for rec in client.recents {
            let key = ActorClient.phoneMatchKey(rec.number)
            if !key.isEmpty && !seen.contains(key) {
                seen.insert(key)
                pool.append(ContactEntry(id: "rec-\(key)", name: client.contactName(for: rec.number) ?? rec.number, phone: rec.number))
            }
        }
        return pool.compactMap { entry -> (Int, ContactEntry)? in
            guard let score = T9SearchHelper.matchScore(query: q, name: entry.name, phone: entry.phone) else { return nil }
            return (score, entry)
        }
        .sorted { a, b in
            if a.0 != b.0 { return a.0 < b.0 }
            return a.1.name.localizedCaseInsensitiveCompare(b.1.name) == .orderedAscending
        }
        .prefix(20)
        .map { $0.1 }
    }

    var body: some View {
        VStack(spacing: 8) {
            HStack(spacing: 8) {
                ForEach(client.simSlots) { sim in
                    let selected = sim.slotIndex == client.selectedSimSlot
                    Button {
                        client.selectSimSlot(sim.slotIndex)
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(sim.label)
                                    .font(.caption.bold())
                                    .foregroundColor(selected ? Color(red: 0.08, green: 0.50, blue: 0.24) : .primary)
                                Text(sim.carrier)
                                    .font(.caption2)
                                    .lineLimit(1)
                                    .foregroundColor(sim.ready ? .secondary : .gray)
                            }
                            Spacer()
                            AndroidSignalBarsView(
                                bars: sim.signalBars,
                                networkType: sim.networkType ?? "",
                                activeColor: sim.ready ? (selected ? Color(red: 0.20, green: 0.78, blue: 0.35) : .primary) : .gray
                            )
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(selected ? Color(red: 0.92, green: 0.99, blue: 0.95) : Color(.secondarySystemBackground))
                        .overlay(
                            RoundedRectangle(cornerRadius: 12)
                                .stroke(selected ? Color(red: 0.20, green: 0.78, blue: 0.35) : Color.clear, lineWidth: 1.5)
                        )
                        .cornerRadius(12)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 8)

            if client.connectionState != .connected {
                Text(client.statusDetail)
                    .font(.caption)
                    .foregroundColor(.orange)
                    .padding(.horizontal, 16)
            }

            if let error = client.errorBanner {
                Text(error)
                    .font(.caption)
                    .foregroundColor(.red)
                    .padding(.horizontal, 16)
            }

            // Live T9 & number prefix search results (Android-style)
            if !t9Matches.isEmpty {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(t9Matches) { entry in
                            HStack(spacing: 10) {
                                Button {
                                    dialNumber = entry.phone
                                    client.placeCall(entry.phone)
                                } label: {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(entry.name)
                                            .font(.subheadline.weight(.semibold))
                                            .foregroundColor(.primary)
                                        Text(entry.phone)
                                            .font(.caption)
                                            .foregroundColor(.secondary)
                                    }
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                }
                                .buttonStyle(.plain)

                                Button {
                                    onMessage(entry.phone)
                                } label: {
                                    Image(systemName: "message.fill")
                                        .font(.caption)
                                        .foregroundColor(Color(red: 0.08, green: 0.50, blue: 0.24))
                                        .frame(width: 32, height: 32)
                                        .background(Color(red: 0.92, green: 0.99, blue: 0.95))
                                        .clipShape(Circle())
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel("Message \(entry.name)")

                                Button {
                                    client.placeCall(entry.phone)
                                } label: {
                                    Image(systemName: "phone.fill")
                                        .font(.caption)
                                        .foregroundColor(.white)
                                        .frame(width: 32, height: 32)
                                        .background(Color(red: 0.20, green: 0.78, blue: 0.35))
                                        .clipShape(Circle())
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel("Call \(entry.name)")
                            }
                            .padding(.horizontal, 16)
                            .padding(.vertical, 8)
                            Divider().padding(.leading, 16)
                        }
                    }
                }
                .frame(maxHeight: isKeypadExpanded ? 148 : .infinity)
            } else {
                Spacer(minLength: 6)
            }

            if !dialNumber.isEmpty {
                VStack(spacing: 4) {
                    if let name = client.contactName(for: dialNumber) {
                        Text(name)
                            .font(.subheadline.weight(.medium))
                            .foregroundColor(Color(red: 0.20, green: 0.78, blue: 0.35))
                    }
                    HStack(spacing: 10) {
                        Text(dialNumber)
                            .font(.system(size: dialNumber.count > 12 ? 26 : 34, weight: .regular))
                            .lineLimit(1)
                            .minimumScaleFactor(0.5)
                            .frame(maxWidth: .infinity)
                    }
                    .padding(.horizontal, 20)

                    HStack(spacing: 14) {
                        Text(EmergencyGuard.isUssdCode(dialNumber) ? "USSD code · \(selectedSimLabel)" : "Via \(selectedSimLabel)")
                            .font(.caption2)
                            .foregroundColor(.secondary)
                        if !EmergencyGuard.isUssdCode(dialNumber) {
                            Button {
                                onMessage(dialNumber)
                            } label: {
                                Label("Send Message", systemImage: "message.fill")
                                    .font(.caption.weight(.semibold))
                                    .foregroundColor(Color(red: 0.08, green: 0.50, blue: 0.24))
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
                .padding(.vertical, 4)
            } else if isKeypadExpanded {
                Spacer(minLength: 8)
            }

            if isKeypadExpanded {
                VStack(spacing: 12) {
                    ForEach(0..<rows.count, id: \.self) { rowIdx in
                        HStack(spacing: 24) {
                            ForEach(rows[rowIdx], id: \.0) { digit, letters in
                                Button {
                                    client.errorBanner = nil
                                    CallHaptics.controlTap()
                                    dialNumber += digit
                                } label: {
                                    VStack(spacing: 0) {
                                        Text(digit)
                                            .font(.system(size: 32, weight: .regular))
                                            .foregroundColor(.black)
                                        if !letters.isEmpty {
                                            Text(letters)
                                                .font(.system(size: 10, weight: .bold))
                                                .tracking(1.4)
                                                .foregroundColor(Color(.darkGray))
                                        }
                                    }
                                    .frame(width: 78, height: 78)
                                    .background(Color(red: 0.90, green: 0.90, blue: 0.92))
                                    .clipShape(Circle())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
            }

            HStack(spacing: 24) {
                Color.clear
                    .frame(width: 78, height: 78)

                Button {
                    client.placeCall(dialNumber)
                } label: {
                    Image(systemName: "phone.fill")
                        .font(.system(size: 30))
                        .foregroundColor(.white)
                        .frame(width: 78, height: 78)
                        .background(client.canPlaceCalls ? client.appAccentTheme.color : Color.gray.opacity(0.45))
                        .clipShape(Circle())
                }
                .buttonStyle(.plain)
                .disabled(client.connectionState != .connected || !client.isSocketAlive || client.callState != .idle)

                DialpadBackspaceButton(dialNumber: $dialNumber)
            }
            .padding(.top, 2)
            .padding(.bottom, 14)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(.systemBackground).ignoresSafeArea(edges: .top))
    }

    private var selectedSimLabel: String {
        if let sim = client.simSlots.first(where: { $0.slotIndex == client.selectedSimSlot }) {
            return "\(sim.label) · \(sim.carrier)"
        }
        return "SIM \(client.selectedSimSlot + 1)"
    }
}

private struct DialpadBackspaceButton: View {
    @Binding var dialNumber: String

    @State private var isPressed: Bool = false
    @State private var eraseTask: Task<Void, Never>? = nil

    var body: some View {
        Image(systemName: "delete.left.fill")
            .font(.system(size: 24))
            .foregroundColor(Color(.systemGray))
            .frame(width: 78, height: 78)
            .contentShape(Circle())
            .scaleEffect(isPressed ? 0.88 : 1.0)
            .opacity(dialNumber.isEmpty ? 0.25 : (isPressed ? 0.72 : 1.0))
            .animation(.easeOut(duration: 0.1), value: isPressed)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in
                        guard !isPressed else { return }
                        isPressed = true
                        eraseOneCharacter(haptic: true)
                        startAcceleratingErase()
                    }
                    .onEnded { _ in
                        stopErasing()
                    }
            )
            .onDisappear {
                stopErasing()
            }
            .accessibilityLabel("Backspace (hold to erase faster)")
    }

    private func eraseOneCharacter(haptic: Bool) {
        guard !dialNumber.isEmpty else { return }
        dialNumber.removeLast()
        if haptic {
            CallHaptics.controlTap()
        }
    }

    private func startAcceleratingErase() {
        eraseTask?.cancel()
        eraseTask = Task {
            let startedAt = Date()
            try? await Task.sleep(nanoseconds: 340_000_000)
            while !Task.isCancelled {
                let elapsed = Date().timeIntervalSince(startedAt)
                let delayNs: UInt64
                if elapsed < 0.9 {
                    delayNs = 110_000_000
                } else if elapsed < 1.8 {
                    delayNs = 60_000_000
                } else {
                    delayNs = 32_000_000
                }
                let remaining = await MainActor.run { () -> Bool in
                    guard self.isPressed, !self.dialNumber.isEmpty else { return false }
                    self.dialNumber.removeLast()
                    CallHaptics.controlTap()
                    return !self.dialNumber.isEmpty
                }
                if !remaining { break }
                try? await Task.sleep(nanoseconds: delayNs)
            }
        }
    }

    private func stopErasing() {
        isPressed = false
        eraseTask?.cancel()
        eraseTask = nil
    }
}

/// Reliable 6-tab bottom bar replacing SwiftUI's UITabBarController wrapper so all tabs
/// (including Settings and Control) stay directly reachable with zero delegate hijacking.
private struct ActorBottomTabBar: View {
    let selectedTab: Int
    let isKeypadExpanded: Bool
    let missedBadge: Int
    let messagesBadge: Int
    var activeColor: Color = Color(red: 0.20, green: 0.78, blue: 0.35)
    let onSelect: (Int) -> Void

    private struct TabItemMeta {
        let index: Int
        let title: String
        let icon: String
        let badge: Int
    }

    private var items: [TabItemMeta] {
        [
            TabItemMeta(index: 0, title: "Recents", icon: "clock.fill", badge: missedBadge),
            TabItemMeta(index: 1, title: "Contacts", icon: "person.crop.circle.fill", badge: 0),
            TabItemMeta(index: 2, title: "Keypad", icon: isKeypadExpanded ? "circle.grid.3x3.fill" : "chevron.up.circle.fill", badge: 0),
            TabItemMeta(index: 3, title: "Messages", icon: "message.fill", badge: messagesBadge),
            TabItemMeta(index: 4, title: "Settings", icon: "gearshape.fill", badge: 0),
            TabItemMeta(index: 5, title: "Control", icon: "slider.horizontal.3", badge: 0)
        ]
    }

    var body: some View {
        VStack(spacing: 0) {
            Divider()
            HStack(spacing: 0) {
                ForEach(items, id: \.index) { item in
                    let isSelected = selectedTab == item.index
                    Button {
                        onSelect(item.index)
                    } label: {
                        VStack(spacing: 3) {
                            ZStack(alignment: .topTrailing) {
                                Image(systemName: item.icon)
                                    .font(.system(size: 19, weight: isSelected ? .semibold : .regular))
                                    .frame(height: 22)

                                if item.badge > 0 {
                                    Text(item.badge > 99 ? "99+" : "\(item.badge)")
                                        .font(.system(size: 9, weight: .bold))
                                        .foregroundColor(.white)
                                        .padding(.horizontal, 4)
                                        .padding(.vertical, 1)
                                        .background(Color.red)
                                        .clipShape(Capsule())
                                        .offset(x: 10, y: -4)
                                }
                            }
                            Text(item.title)
                                .font(.system(size: 10, weight: isSelected ? .semibold : .medium))
                                .lineLimit(1)
                                .minimumScaleFactor(0.8)
                        }
                        .foregroundColor(isSelected ? activeColor : Color(.secondaryLabel))
                        .frame(maxWidth: .infinity)
                        .padding(.top, 7)
                        .padding(.bottom, 5)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(item.title)
                }
            }
            .background(Color(.systemBackground).ignoresSafeArea(edges: .bottom))
        }
    }
}

struct IosInCallScreen: View {
    @ObservedObject var client: ActorClient
    @State private var showKeypad = false
    @State private var dtmfDigits = ""

    private let keypadRows: [[String]] = [
        ["1", "2", "3"],
        ["4", "5", "6"],
        ["7", "8", "9"],
        ["*", "0", "#"]
    ]

    private var callerTitle: String {
        client.contactName(for: client.activeNumber) ?? (client.activeNumber.isEmpty ? "Calling..." : client.activeNumber)
    }

    var body: some View {
        ZStack {
            GlassCallBackground()

            VStack {
                VStack(spacing: 8) {
                    Text("SIM \(client.selectedSimSlot + 1)")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white.opacity(0.82))
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.18), lineWidth: 1))

                    if let name = client.contactName(for: client.activeNumber) {
                        Text(name)
                            .font(.system(size: 36, weight: .regular))
                            .foregroundColor(.white)
                            .multilineTextAlignment(.center)
                        Text(client.activeNumber)
                            .font(.subheadline)
                            .foregroundColor(.white.opacity(0.75))
                    } else {
                        Text(callerTitle)
                            .font(.system(size: 36, weight: .regular))
                            .foregroundColor(.white)
                            .multilineTextAlignment(.center)
                    }

                    Text(statusText)
                        .font(.system(size: 18, weight: .medium, design: .rounded))
                        .foregroundColor(.white.opacity(0.82))

                    if let audioNote = client.audioStatusNote, !audioNote.isEmpty {
                        VStack(spacing: 8) {
                            Text(audioNote)
                                .font(.caption.weight(.medium))
                                .foregroundColor(.white.opacity(0.78))
                                .multilineTextAlignment(.center)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 5)
                                .background(.ultraThinMaterial, in: Capsule())
                                .overlay(Capsule().stroke(Color.white.opacity(0.16), lineWidth: 1))
                            if client.micPermissionDenied {
                                Button {
                                    if let url = URL(string: UIApplication.openSettingsURLString) {
                                        UIApplication.shared.open(url)
                                    }
                                } label: {
                                    Label("Open Settings", systemImage: "gear")
                                        .font(.caption.bold())
                                        .foregroundColor(.black)
                                        .padding(.horizontal, 12)
                                        .padding(.vertical, 6)
                                        .background(Color(red: 0.20, green: 0.78, blue: 0.35), in: Capsule())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.top, 4)
                    }
                }
                .padding(.top, 58)
                .padding(.horizontal, 24)

                Spacer()

                if let waiting = client.waitingNumber, !waiting.isEmpty {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Call Waiting")
                                .font(.caption2.bold())
                                .foregroundColor(.white.opacity(0.78))
                            Text(client.contactName(for: waiting) ?? waiting)
                                .font(.subheadline.weight(.semibold))
                                .foregroundColor(.white)
                        }
                        Spacer()
                        Button("Decline") {
                            client.rejectWaitingCall()
                        }
                        .font(.caption.bold())
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(Color.red.opacity(0.85))
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                        Button("Hold & Answer") {
                            client.swapCalls()
                        }
                        .font(.caption.bold())
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(Color.green.opacity(0.9))
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                    }
                    .padding(12)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16))
                    .padding(.horizontal, 20)
                    .padding(.bottom, 10)
                }

                if showKeypad {
                    VStack(spacing: 12) {
                        if !dtmfDigits.isEmpty {
                            Text(dtmfDigits)
                                .font(.title2.monospaced())
                                .foregroundColor(.white)
                                .lineLimit(1)
                                .padding(.bottom, 4)
                        }
                        ForEach(keypadRows, id: \.self) { row in
                            HStack(spacing: 26) {
                                ForEach(row, id: \.self) { digit in
                                    Button {
                                        dtmfDigits.append(digit)
                                        client.sendDtmf(digit)
                                    } label: {
                                        Text(digit)
                                            .font(.system(size: 28, weight: .regular))
                                            .foregroundColor(.white)
                                            .frame(width: 72, height: 72)
                                            .background(.ultraThinMaterial)
                                            .clipShape(Circle())
                                            .overlay(Circle().stroke(Color.white.opacity(0.20), lineWidth: 1))
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                    .padding(.bottom, 16)
                } else {
                    VStack(spacing: 20) {
                        HStack(spacing: 30) {
                            glassCallButton(
                                systemName: client.muted ? "mic.slash.fill" : "mic.fill",
                                label: "mute",
                                isActive: client.muted
                            ) {
                                client.toggleMute()
                            }

                            glassCallButton(
                                systemName: "circle.grid.3x3.fill",
                                label: "keypad",
                                isActive: false
                            ) {
                                withAnimation(.easeInOut(duration: 0.2)) {
                                    showKeypad = true
                                }
                            }

                            glassCallButton(
                                systemName: "speaker.wave.3.fill",
                                label: "speaker",
                                isActive: client.speakerOn
                            ) {
                                client.toggleSpeaker()
                            }
                        }
                        HStack(spacing: 30) {
                            glassCallButton(
                                systemName: client.isOnHold ? "play.fill" : "pause.fill",
                                label: client.isOnHold ? "resume" : "hold",
                                isActive: client.isOnHold
                            ) {
                                client.toggleHold()
                            }

                            glassCallButton(
                                systemName: client.isRecording ? "record.circle.fill" : "record.circle",
                                label: client.isRecording ? "recording" : "record",
                                isActive: client.isRecording
                            ) {
                                client.toggleRecording()
                            }

                            glassCallButton(
                                systemName: "arrow.triangle.swap",
                                label: "swap",
                                isActive: false
                            ) {
                                client.swapCalls()
                            }
                        }
                    }
                    .padding(.horizontal, 24)
                }

                Spacer()

                HStack(spacing: 48) {
                    if showKeypad {
                        Color.clear.frame(width: 64, height: 64)
                    }

                    Button {
                        client.hangupCall(bypassDebounce: true)
                    } label: {
                        Image(systemName: "phone.down.fill")
                            .font(.system(size: 32))
                            .foregroundColor(.white)
                            .frame(width: 82, height: 82)
                            .background(Color(red: 1.0, green: 0.23, blue: 0.19).opacity(0.94))
                            .clipShape(Circle())
                            .shadow(color: Color.red.opacity(0.35), radius: 14, y: 6)
                    }

                    if showKeypad {
                        Button("Hide") {
                            withAnimation(.easeInOut(duration: 0.2)) {
                                showKeypad = false
                            }
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(.white)
                        .frame(width: 64, height: 64)
                    }
                }
                .padding(.bottom, 54)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    @ViewBuilder
    private func glassCallButton(systemName: String, label: String, isActive: Bool, action: @escaping () -> Void) -> some View {
        VStack(spacing: 8) {
            Button(action: action) {
                Image(systemName: systemName)
                    .font(.system(size: 26))
                    .foregroundColor(isActive ? .black : .white)
                    .frame(width: 76, height: 76)
                    .background(isActive ? AnyShapeStyle(Color.white.opacity(0.92)) : AnyShapeStyle(.ultraThinMaterial))
                    .clipShape(Circle())
                    .overlay(Circle().stroke(Color.white.opacity(isActive ? 0.5 : 0.22), lineWidth: 1))
            }
            .buttonStyle(.plain)
            Text(label)
                .font(.caption.weight(.medium))
                .foregroundColor(.white.opacity(0.9))
        }
    }

    private var statusText: String {
        switch client.callState {
        case .dialing:
            return "calling..."
        case .ringing:
            return "ringing..."
        case .active:
            if client.isOnHold { return "on hold" }
            let mins = client.callDurationSec / 60
            let secs = client.callDurationSec % 60
            let prefix = client.isRecording ? "REC · " : ""
            return "\(prefix)\(String(format: "%02d:%02d", mins, secs))"
        default:
            return "call ended"
        }
    }
}

struct IosRecentsView: View {
    @ObservedObject var client: ActorClient
    let onRedial: (String, Int) -> Void
    @State private var filterMode: Int = 0 // 0 = All, 1 = Missed

    private var displayedRecents: [RecentCallEntry] {
        if filterMode == 1 {
            return client.recents.filter { $0.callType == "missed" || $0.callType == "rejected" }
        }
        return client.recents
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("Filter", selection: $filterMode) {
                    Text("All").tag(0)
                    Text("Missed").tag(1)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 16)
                .padding(.vertical, 8)

                List {
                    if displayedRecents.isEmpty {
                        Text(filterMode == 1 ? "No Missed Calls" : "No Recent Calls")
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(displayedRecents) { entry in
                            let isMissed = entry.callType == "missed" || entry.callType == "rejected"
                            Button {
                                onRedial(entry.number, entry.simSlot)
                            } label: {
                                HStack(spacing: 10) {
                                    Image(systemName: iconName(for: entry.callType))
                                        .font(.caption.bold())
                                        .foregroundColor(isMissed ? .red : .secondary)
                                        .frame(width: 18)
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(client.contactName(for: entry.number) ?? entry.number)
                                            .font(.headline)
                                            .foregroundColor(isMissed ? .red : .primary)
                                        Text("\(labelFor(entry.callType)) · SIM \(entry.simSlot + 1) · \(entry.durationSec)s · \(entry.timestamp)")
                                            .font(.caption)
                                            .foregroundColor(.secondary)
                                    }
                                    Spacer()
                                    Image(systemName: "phone.fill")
                                        .foregroundColor(Color(red: 0.20, green: 0.78, blue: 0.35))
                                }
                            }
                        }
                    }
                }
                .listStyle(.plain)
            }
            .navigationTitle("Recents")
            .onAppear {
                client.markRecentsSeen()
                client.syncCallLog()
            }
        }
    }

    private func iconName(for type: String?) -> String {
        switch type {
        case "incoming": return "phone.arrow.down.left.fill"
        case "missed", "rejected": return "phone.down.fill"
        default: return "phone.arrow.up.right.fill"
        }
    }

    private func labelFor(_ type: String?) -> String {
        switch type {
        case "incoming": return "Incoming"
        case "missed": return "Missed"
        case "rejected": return "Declined"
        default: return "Outgoing"
        }
    }
}

struct IosContactsView: View {
    @ObservedObject var client: ActorClient
    let onCall: (String) -> Void
    let onMessage: (String) -> Void

    @State private var searchText = ""
    @State private var showAddSheet = false
    @State private var newName = ""
    @State private var newPhone = ""

    private var filteredContacts: [ContactEntry] {
        let q = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return client.contacts }
        return client.contacts.filter {
            $0.name.localizedCaseInsensitiveContains(q) || $0.phone.contains(q)
        }
    }

    var body: some View {
        NavigationStack {
            List {
                Section("All Contacts (\(filteredContacts.count))") {
                    if filteredContacts.isEmpty {
                        Text("No contacts yet. Tap + above or open Settings → Contacts to sync or import.")
                            .font(.footnote)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(filteredContacts) { contact in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(contact.name)
                                        .font(.headline)
                                    Text(contact.phone)
                                        .font(.caption)
                                        .foregroundColor(.secondary)
                                }
                                Spacer()
                                Button {
                                    onMessage(contact.phone)
                                } label: {
                                    Image(systemName: "message.fill")
                                        .foregroundColor(.blue)
                                        .padding(8)
                                }
                                .buttonStyle(.plain)

                                Button {
                                    onCall(contact.phone)
                                } label: {
                                    Image(systemName: "phone.fill")
                                        .foregroundColor(Color(red: 0.20, green: 0.78, blue: 0.35))
                                        .padding(8)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
            }
            .searchable(text: $searchText, prompt: "Search Contacts")
            .navigationTitle("Contacts")
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button {
                        showAddSheet = true
                    } label: {
                        Image(systemName: "plus")
                    }
                }
            }
            .sheet(isPresented: $showAddSheet) {
                NavigationStack {
                    Form {
                        TextField("Full Name", text: $newName)
                        TextField("Phone Number", text: $newPhone)
                            .keyboardType(.phonePad)
                    }
                    .navigationTitle("New Contact")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Cancel") { showAddSheet = false }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("Save") {
                                client.addContact(name: newName, phone: newPhone)
                                newName = ""
                                newPhone = ""
                                showAddSheet = false
                            }
                            .disabled(newName.trimmingCharacters(in: .whitespaces).isEmpty || newPhone.trimmingCharacters(in: .whitespaces).isEmpty)
                        }
                    }
                }
            }
        }
    }
}

private struct SmsThread: Identifiable {
    let id: String
    let address: String
    let latest: SmsMessageEntry
}

struct IosMessagesView: View {
    @ObservedObject var client: ActorClient
    @Binding var openAddress: String?
    @Binding var isInThread: Bool

    @State private var searchText = ""
    @State private var showOtpOnly = false
    @State private var copiedOtpId: String? = nil
    @State private var navPath: [String] = []

    private var allThreads: [SmsThread] {
        var latestByKey: [String: SmsMessageEntry] = [:]
        for msg in client.smsMessages {
            let key = ActorClient.threadMatchKey(msg.address)
            if let existing = latestByKey[key] {
                if msg.timestamp >= existing.timestamp {
                    latestByKey[key] = msg
                }
            } else {
                latestByKey[key] = msg
            }
        }
        return latestByKey
            .sorted { a, b in
                let pinnedA = client.isThreadPinned(address: a.value.address)
                let pinnedB = client.isThreadPinned(address: b.value.address)
                if pinnedA != pinnedB {
                    return pinnedA
                }
                return a.value.timestamp > b.value.timestamp
            }
            .map { SmsThread(id: $0.key, address: $0.value.address, latest: $0.value) }
    }

    private func threadContainsOtp(_ thread: SmsThread) -> Bool {
        client.smsMessages.contains { msg in
            ActorClient.threadMatchKey(msg.address) == thread.id &&
            msg.direction != "out" &&
            OtpExtractor.extractCode(from: msg.body, sender: msg.address) != nil
        }
    }

    private var filteredThreads: [SmsThread] {
        let base = showOtpOnly ? allThreads.filter { threadContainsOtp($0) } : allThreads
        let q = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return base }
        return base.filter { thread in
            let name = client.contactName(for: thread.address) ?? ""
            if thread.address.localizedCaseInsensitiveContains(q) || name.localizedCaseInsensitiveContains(q) {
                return true
            }
            return client.smsMessages.contains { msg in
                ActorClient.threadMatchKey(msg.address) == thread.id &&
                msg.body.localizedCaseInsensitiveContains(q)
            }
        }
    }

    private func applyPendingNavigation() {
        if client.requestedOtpFilter {
            showOtpOnly = true
            client.requestedOtpFilter = false
        }
        if client.requestedCompose {
            let target = (client.requestedThreadAddress ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            client.requestedCompose = false
            client.requestedThreadAddress = nil
            navPath = [target.isEmpty ? "__NEW__" : target]
        } else if let target = client.requestedThreadAddress, !target.isEmpty {
            client.requestedThreadAddress = nil
            navPath = [target]
        }
    }

    var body: some View {
        NavigationStack(path: $navPath) {
            VStack(spacing: 0) {
                if let otp = client.latestOtp {
                    HStack(spacing: 10) {
                        Image(systemName: "lock.shield.fill")
                            .font(.title3)
                            .foregroundColor(client.appAccentTheme.deepColor)
                        VStack(alignment: .leading, spacing: 1) {
                            HStack(spacing: 6) {
                                Text("\(otp.brand) OTP")
                                    .font(.caption.weight(.semibold))
                                    .foregroundColor(.primary)
                                Text(otp.code)
                                    .font(.subheadline.monospacedDigit().bold())
                                    .foregroundColor(client.appAccentTheme.deepColor)
                            }
                            Text(copiedOtpId == otp.id || otp.copiedAutomatically ? "Copied to clipboard — ready to paste" : "Tap Copy to paste into your banking app")
                                .font(.caption2)
                                .foregroundColor(.secondary)
                        }
                        Spacer()
                        Button(copiedOtpId == otp.id ? "Copied" : "Copy") {
                            client.copyOtp(otp.code)
                            copiedOtpId = otp.id
                        }
                        .font(.caption.bold())
                        .buttonStyle(.borderedProminent)
                        .tint(client.appAccentTheme.color)
                        Button {
                            client.dismissLatestOtp()
                        } label: {
                            Image(systemName: "xmark")
                                .font(.caption.bold())
                                .foregroundColor(.secondary)
                                .padding(4)
                        }
                        .accessibilityLabel("Dismiss OTP banner")
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(Color(.secondarySystemBackground))
                    .overlay(alignment: .bottom) {
                        Divider()
                    }
                }
                List {
                    if filteredThreads.isEmpty {
                        VStack(alignment: .leading, spacing: 6) {
                            Text(showOtpOnly ? "No Verification Codes" : (searchText.isEmpty ? "No Synced Messages" : "No Matching Messages"))
                                .font(.headline)
                            Text(showOtpOnly ? "Incoming JazzCash, Easypaisa, and banking OTPs will appear here." : (searchText.isEmpty ? "All sent and received texts sync automatically from your Actual phone." : "Try another name, phone number, or word."))
                                .font(.caption)
                                .foregroundColor(.secondary)
                        }
                        .padding(.vertical, 8)
                    } else {
                        ForEach(filteredThreads) { thread in
                            let hasLatestOtp = thread.latest.direction != "out" && OtpExtractor.extractCode(from: thread.latest.body, sender: thread.latest.address) != nil
                            let isPinned = client.isThreadPinned(address: thread.address)
                            let isUnread = client.isThreadUnread(address: thread.address)
                            NavigationLink(value: thread.address) {
                                HStack(alignment: .center, spacing: 12) {
                                    Circle()
                                        .fill(client.appAccentTheme.color.opacity(isUnread ? 0.28 : 0.18))
                                        .frame(width: 40, height: 40)
                                        .overlay(
                                            Image(systemName: hasLatestOtp ? "key.fill" : (thread.latest.direction == "out" ? "arrow.up.right" : "arrow.down.left"))
                                                .font(.caption.bold())
                                                .foregroundColor(client.appAccentTheme.deepColor)
                                        )
                                    VStack(alignment: .leading, spacing: 3) {
                                        HStack(spacing: 5) {
                                            Text(client.contactName(for: thread.address) ?? thread.address)
                                                .font(isUnread ? .headline.weight(.bold) : .headline)
                                                .foregroundColor(.primary)
                                                .lineLimit(1)
                                            if isPinned {
                                                Image(systemName: "pin.fill")
                                                    .font(.system(size: 11, weight: .semibold))
                                                    .foregroundColor(client.appAccentTheme.deepColor)
                                            }
                                            if hasLatestOtp {
                                                Text("OTP")
                                                    .font(.system(size: 10, weight: .bold))
                                                    .foregroundColor(client.appAccentTheme.deepColor)
                                                    .padding(.horizontal, 5)
                                                    .padding(.vertical, 1)
                                                    .background(client.appAccentTheme.color.opacity(0.18))
                                                    .cornerRadius(4)
                                            }
                                            Spacer()
                                            Text("SIM \(thread.latest.simSlot + 1)")
                                                .font(.caption2)
                                                .foregroundColor(isUnread ? client.appAccentTheme.deepColor : .secondary)
                                        }
                                        Text("\(thread.latest.direction == "out" ? "You: " : "")\(thread.latest.body)")
                                            .font(isUnread ? .subheadline.weight(.medium) : .subheadline)
                                            .foregroundColor(isUnread ? .primary : .secondary)
                                            .lineLimit(2)
                                    }
                                }
                                .overlay(alignment: .leading) {
                                    if isUnread {
                                        Circle()
                                            .fill(client.appAccentTheme.color)
                                            .frame(width: 8, height: 8)
                                            .offset(x: -11)
                                    }
                                }
                                .padding(.vertical, 2)
                            }
                            .listRowInsets(EdgeInsets(top: 10, leading: 16, bottom: 10, trailing: 16))
                            .listRowBackground(isUnread ? client.appAccentTheme.color.opacity(0.09) : Color.clear)
                            .swipeActions(edge: .leading, allowsFullSwipe: true) {
                                Button {
                                    client.togglePinThread(address: thread.address)
                                } label: {
                                    Label(isPinned ? "Unpin" : "Pin", systemImage: isPinned ? "pin.slash.fill" : "pin.fill")
                                }
                                .tint(client.appAccentTheme.color)
                            }
                            .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                                Button {
                                    if isUnread {
                                        client.markThreadRead(address: thread.address)
                                    } else {
                                        client.markThreadUnread(address: thread.address)
                                    }
                                } label: {
                                    Label(isUnread ? "Mark Read" : "Mark Unread", systemImage: isUnread ? "envelope.open.fill" : "envelope.badge.fill")
                                }
                                .tint(isUnread ? client.appAccentTheme.deepColor : .blue)
                            }
                            .contextMenu {
                                Button {
                                    if isUnread {
                                        client.markThreadRead(address: thread.address)
                                    } else {
                                        client.markThreadUnread(address: thread.address)
                                    }
                                } label: {
                                    Label(isUnread ? "Mark as Read" : "Mark as Unread", systemImage: isUnread ? "envelope.open" : "envelope.badge")
                                }
                                Button {
                                    client.togglePinThread(address: thread.address)
                                } label: {
                                    Label(isPinned ? "Unpin Chat" : "Pin Chat", systemImage: isPinned ? "pin.slash" : "pin")
                                }
                            }
                        }
                    }
                }
                .listStyle(.plain)
                .scrollDismissesKeyboard(.interactively)

                // Persistent bottom search bar (iOS Messages style)
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .foregroundColor(.secondary)
                    TextField("Search number, contact, or message", text: $searchText)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled(true)
                    if !searchText.isEmpty {
                        Button {
                            searchText = ""
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundColor(.secondary)
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(Color(.secondarySystemBackground))
                .cornerRadius(12)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(Color(.systemBackground))
            }
            .navigationTitle("Messages")
            .navigationDestination(for: String.self) { address in
                IosSmsThreadView(client: client, address: address)
            }
            .onAppear {
                client.syncMessages()
                applyPendingNavigation()
                isInThread = !navPath.isEmpty
            }
            .onChange(of: navPath) { nextPath in
                isInThread = !nextPath.isEmpty
            }
            .onChange(of: client.requestedCompose) { next in
                if next {
                    applyPendingNavigation()
                }
            }
            .onChange(of: client.requestedOtpFilter) { next in
                if next {
                    applyPendingNavigation()
                }
            }
            .onChange(of: client.requestedThreadAddress) { next in
                if next != nil {
                    applyPendingNavigation()
                }
            }
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Menu {
                        Button {
                            showOtpOnly = false
                        } label: {
                            Label("All Messages", systemImage: showOtpOnly ? "tray" : "checkmark")
                        }
                        Button {
                            showOtpOnly = true
                        } label: {
                            Label("Verification Codes", systemImage: showOtpOnly ? "checkmark" : "lock.shield")
                        }
                    } label: {
                        Image(systemName: showOtpOnly ? "line.3.horizontal.decrease.circle.fill" : "line.3.horizontal.decrease.circle")
                    }
                    .accessibilityLabel("Filter messages")
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button {
                        navPath = ["__NEW__"]
                    } label: {
                        Image(systemName: "square.and.pencil")
                    }
                    .accessibilityLabel("New Message")
                }
            }
            .onChange(of: openAddress) { next in
                if let next, !next.isEmpty {
                    navPath = [next]
                    openAddress = nil
                }
            }
        }
    }
}

private enum SmsDateFormatterHelper {
    private static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "h:mm a"
        return f
    }()

    private static let dayMonthFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "d/MM"
        return f
    }()

    private static let dayMonthYearFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "d/MM/yy"
        return f
    }()

    private static let weekdayFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "EEEE"
        return f
    }()

    static func date(from timestamp: Int64) -> Date {
        let seconds = abs(timestamp) > 10_000_000_000 ? Double(timestamp) / 1000.0 : Double(timestamp)
        return Date(timeIntervalSince1970: seconds)
    }

    static func separatorTitle(for timestamp: Int64, now: Date = Date()) -> String {
        let msgDate = date(from: timestamp)
        let cal = Calendar.current
        if cal.isDate(msgDate, inSameDayAs: now) {
            return "Today"
        }
        if let yesterday = cal.date(byAdding: .day, value: -1, to: now),
           cal.isDate(msgDate, inSameDayAs: yesterday) {
            return "Yesterday"
        }
        if let weekAgo = cal.date(byAdding: .day, value: -6, to: cal.startOfDay(for: now)),
           msgDate >= weekAgo {
            return weekdayFormatter.string(from: msgDate)
        }
        if cal.component(.year, from: msgDate) == cal.component(.year, from: now) {
            return dayMonthFormatter.string(from: msgDate)
        }
        return dayMonthYearFormatter.string(from: msgDate)
    }

    static func messageTimestamp(for timestamp: Int64, now: Date = Date()) -> String {
        let msgDate = date(from: timestamp)
        let cal = Calendar.current
        let timeStr = timeFormatter.string(from: msgDate)
        if cal.isDate(msgDate, inSameDayAs: now) {
            return timeStr
        }
        if cal.component(.year, from: msgDate) == cal.component(.year, from: now) {
            return "\(dayMonthFormatter.string(from: msgDate)) · \(timeStr)"
        }
        return "\(dayMonthYearFormatter.string(from: msgDate)) · \(timeStr)"
    }
}

private enum SmsDateFormatterHelper {
    private static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "h:mm a"
        return f
    }()

    private static let dayMonthFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "d/MM"
        return f
    }()

    private static let dayMonthYearFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "d/MM/yy"
        return f
    }()

    private static let weekdayFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "EEEE"
        return f
    }()

    static func date(from timestamp: Int64) -> Date {
        let seconds = abs(timestamp) > 10_000_000_000 ? Double(timestamp) / 1000.0 : Double(timestamp)
        return Date(timeIntervalSince1970: seconds)
    }

    static func separatorTitle(for timestamp: Int64, now: Date = Date()) -> String {
        let msgDate = date(from: timestamp)
        let cal = Calendar.current
        if cal.isDate(msgDate, inSameDayAs: now) {
            return "Today"
        }
        if let yesterday = cal.date(byAdding: .day, value: -1, to: now),
           cal.isDate(msgDate, inSameDayAs: yesterday) {
            return "Yesterday"
        }
        if let weekAgo = cal.date(byAdding: .day, value: -6, to: cal.startOfDay(for: now)),
           msgDate >= weekAgo {
            return weekdayFormatter.string(from: msgDate)
        }
        if cal.component(.year, from: msgDate) == cal.component(.year, from: now) {
            return dayMonthFormatter.string(from: msgDate)
        }
        return dayMonthYearFormatter.string(from: msgDate)
    }

    static func messageTimestamp(for timestamp: Int64, now: Date = Date()) -> String {
        let msgDate = date(from: timestamp)
        let cal = Calendar.current
        let timeStr = timeFormatter.string(from: msgDate)
        if cal.isDate(msgDate, inSameDayAs: now) {
            return timeStr
        }
        if cal.component(.year, from: msgDate) == cal.component(.year, from: now) {
            return "\(dayMonthFormatter.string(from: msgDate)) · \(timeStr)"
        }
        return "\(dayMonthYearFormatter.string(from: msgDate)) · \(timeStr)"
    }
}

struct IosSmsThreadView: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var client: ActorClient
    let address: String
    @State private var draft = ""
    @State private var recipientInput = ""
    @State private var resolvedAddress: String? = nil
    @State private var messageSimSlot: Int = 0
    @State private var didInitSim: Bool = false
    @State private var copiedMsgId: String? = nil
    @State private var replyingTo: SmsMessageEntry? = nil
    @State private var showEmojiTray: Bool = false
    @StateObject private var keyboardObserver = KeyboardHeightObserver()
    @FocusState private var composerFocused: Bool

    private var isNewCompose: Bool {
        address == "__NEW__" && resolvedAddress == nil
    }

    private var activeAddress: String {
        if let resolvedAddress, !resolvedAddress.isEmpty { return resolvedAddress }
        return address == "__NEW__" ? recipientInput : address
    }

    private var isDialable: Bool {
        let a = activeAddress
        return a.filter(\.isNumber).count >= 3 && !a.contains(where: { $0.isLetter })
    }

    private var threadMessages: [SmsMessageEntry] {
        if isNewCompose { return [] }
        let key = ActorClient.threadMatchKey(activeAddress)
        return client.smsMessages.filter {
            ActorClient.threadMatchKey($0.address) == key
        }
    }

    private var recipientSuggestions: [ContactEntry] {
        let q = recipientInput.trimmingCharacters(in: .whitespacesAndNewlines)
        let pool = client.contacts
        if q.isEmpty { return Array(pool.prefix(12)) }
        return pool.filter {
            $0.name.localizedCaseInsensitiveContains(q) || $0.phone.localizedCaseInsensitiveContains(q)
        }.prefix(12).map { $0 }
    }

    var body: some View {
        VStack(spacing: 0) {
            if isNewCompose {
                HStack(spacing: 8) {
                    Text("To:")
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(.secondary)
                    TextField("Name or phone number", text: $recipientInput)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled(true)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .background(Color(.secondarySystemBackground))
                Divider()
            }

            ScrollViewReader { proxy in
                VStack(spacing: 0) {
                    if !isNewCompose,
                       let pinnedId = client.pinnedMessageId(for: activeAddress),
                       let pinnedMsg = threadMessages.first(where: { $0.id == pinnedId }) {
                        HStack(spacing: 10) {
                            Image(systemName: "pin.fill")
                                .font(.caption.bold())
                                .foregroundColor(client.appAccentTheme.deepColor)
                            VStack(alignment: .leading, spacing: 1) {
                                Text("Pinned Message")
                                    .font(.caption2.bold())
                                    .foregroundColor(client.appAccentTheme.deepColor)
                                Text(pinnedMsg.body.trimmingCharacters(in: .whitespacesAndNewlines))
                                    .font(.caption)
                                    .foregroundColor(.primary)
                                    .lineLimit(1)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .contentShape(Rectangle())
                            .onTapGesture {
                                withAnimation(.easeOut(duration: 0.25)) {
                                    proxy.scrollTo(pinnedId, anchor: .center)
                                }
                            }
                            Button {
                                client.togglePinMessage(id: pinnedId, address: activeAddress)
                            } label: {
                                Image(systemName: "xmark")
                                    .font(.caption.bold())
                                    .foregroundColor(.secondary)
                                    .padding(6)
                            }
                            .accessibilityLabel("Unpin message")
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(client.appAccentTheme.color.opacity(0.10))
                        Divider()
                    }

                    ScrollView {
                    LazyVStack(spacing: 8) {
                        if isNewCompose && !recipientSuggestions.isEmpty && recipientInput.trimmingCharacters(in: .whitespaces).count < 11 {
                            ForEach(recipientSuggestions) { entry in
                                Button {
                                    recipientInput = entry.phone
                                    resolvedAddress = entry.phone
                                } label: {
                                    HStack {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(entry.name)
                                                .font(.subheadline.weight(.medium))
                                                .foregroundColor(.primary)
                                            Text(entry.phone)
                                                .font(.caption)
                                                .foregroundColor(.secondary)
                                        }
                                        Spacer()
                                    }
                                    .padding(.vertical, 6)
                                }
                                .buttonStyle(.plain)
                                Divider()
                            }
                        }

                        ForEach(Array(threadMessages.enumerated()), id: \.element.id) { index, msg in
                            let isFailed = msg.status == "failed"
                            let isSending = msg.status == "sending"
                            let isDelivered = msg.status == "delivered"
                            let otpCode = msg.direction != "out" ? OtpExtractor.extractCode(from: msg.body, sender: msg.address) : nil
                            let isIncoming = msg.direction != "out"
                            let isMsgPinned = !isNewCompose && client.pinnedMessageId(for: activeAddress) == msg.id
                            let msgDate = SmsDateFormatterHelper.date(from: msg.timestamp)
                            let prevDate = index > 0 ? SmsDateFormatterHelper.date(from: threadMessages[index - 1].timestamp) : nil
                            let showDayHeader = prevDate.map { !Calendar.current.isDate(msgDate, inSameDayAs: $0) } ?? true
                            let timeLabel = SmsDateFormatterHelper.messageTimestamp(for: msg.timestamp)

                            if showDayHeader {
                                HStack {
                                    Spacer(minLength: 0)
                                    Text(SmsDateFormatterHelper.separatorTitle(for: msg.timestamp))
                                        .font(.caption.weight(.semibold))
                                        .foregroundColor(.secondary)
                                        .padding(.vertical, 6)
                                    Spacer(minLength: 0)
                                }
                            }

                            SwipeToReplySmsRow(
                                enabled: true,
                                onSwipeReply: {
                                    withAnimation(.easeOut(duration: 0.18)) {
                                        replyingTo = msg
                                    }
                                    if !showEmojiTray {
                                        composerFocused = true
                                    }
                                }
                            ) {
                                HStack {
                                    if !isIncoming { Spacer(minLength: 48) }
                                    VStack(alignment: isIncoming ? .leading : .trailing, spacing: 4) {
                                        Text(msg.body)
                                            .font(.body)
                                            .foregroundColor(isIncoming ? .primary : .white)
                                            .padding(.horizontal, 14)
                                            .padding(.vertical, 9)
                                            .background(
                                                isIncoming
                                                    ? Color(.secondarySystemBackground)
                                                    : (isFailed ? Color.red : client.appAccentTheme.color)
                                            )
                                            .cornerRadius(18)
                                            .contextMenu {
                                                Button {
                                                    CallHaptics.controlTap()
                                                    withAnimation(.easeOut(duration: 0.18)) {
                                                        replyingTo = msg
                                                    }
                                                    if !showEmojiTray {
                                                        composerFocused = true
                                                    }
                                                } label: {
                                                    Label("Reply", systemImage: "arrowshape.turn.up.left")
                                                }
                                                if !isNewCompose {
                                                    Button {
                                                        client.togglePinMessage(id: msg.id, address: activeAddress)
                                                    } label: {
                                                        Label(isMsgPinned ? "Unpin Message" : "Pin Message", systemImage: isMsgPinned ? "pin.slash" : "pin")
                                                    }
                                                }
                                                Button(role: .destructive) {
                                                    client.deleteSms(msg)
                                                } label: {
                                                    Label("Delete Message", systemImage: "trash")
                                                }
                                            }

                                        if let code = otpCode {
                                            Button {
                                                client.copyOtp(code)
                                                copiedMsgId = msg.id
                                                DispatchQueue.main.asyncAfter(deadline: .now() + 2.0) {
                                                    if copiedMsgId == msg.id { copiedMsgId = nil }
                                                }
                                            } label: {
                                                HStack(spacing: 5) {
                                                    Image(systemName: copiedMsgId == msg.id ? "checkmark.circle.fill" : "doc.on.doc")
                                                        .font(.caption2.bold())
                                                    Text(copiedMsgId == msg.id ? "Copied \(code)" : "Copy Code: \(code)")
                                                        .font(.caption.monospacedDigit().weight(.semibold))
                                                }
                                                .foregroundColor(client.appAccentTheme.deepColor)
                                                .padding(.horizontal, 10)
                                                .padding(.vertical, 5)
                                                .background(client.appAccentTheme.color.opacity(0.14))
                                                .cornerRadius(12)
                                            }
                                            .buttonStyle(.plain)
                                        }

                                        HStack(spacing: 5) {
                                            if isMsgPinned {
                                                Image(systemName: "pin.fill")
                                                    .font(.system(size: 10, weight: .semibold))
                                                    .foregroundColor(client.appAccentTheme.deepColor)
                                            }
                                            if isFailed {
                                                Text("\(msg.error ?? "Not Delivered") · \(timeLabel)")
                                                    .font(.caption2.monospacedDigit())
                                                    .foregroundColor(.red)
                                                Button("Retry") {
                                                    client.retrySms(msg)
                                                }
                                                .font(.caption2.bold())
                                                .foregroundColor(.red)
                                            } else {
                                                let label = isIncoming
                                                    ? "Received"
                                                    : (isSending ? "Sending..." : (isDelivered ? "Delivered ✓✓" : "Sent ✓"))
                                                Text("\(label) · \(timeLabel) · SIM \(msg.simSlot + 1)")
                                                    .font(.caption2.monospacedDigit())
                                                    .foregroundColor(isDelivered ? client.appAccentTheme.deepColor : .secondary)
                                            }
                                        }
                                    }
                                    if isIncoming { Spacer(minLength: 48) }
                                }
                            }
                            .id(msg.id)
                        }
                    }
                    .padding(14)
                }
                .onAppear {
                    NotoEmojiStore.shared.prepareIfNeeded()
                    if !didInitSim {
                        messageSimSlot = client.selectedSimSlot
                        didInitSim = true
                    }
                    if !isNewCompose {
                        client.activeThreadKey = ActorClient.threadMatchKey(activeAddress)
                        client.markThreadRead(address: activeAddress)
                    }
                    if let last = threadMessages.last {
                        DispatchQueue.main.async {
                            proxy.scrollTo(last.id, anchor: .bottom)
                        }
                    }
                }
                .onDisappear {
                    replyingTo = nil
                    showEmojiTray = false
                    let resolved = ActorClient.threadMatchKey(activeAddress)
                    if client.activeThreadKey == resolved {
                        client.activeThreadKey = nil
                    }
                }
                .onChange(of: threadMessages.count) { _ in
                    if !isNewCompose && client.activeThreadKey == ActorClient.threadMatchKey(activeAddress) {
                        client.markThreadRead(address: activeAddress)
                    }
                    if let last = threadMessages.last {
                        withAnimation(.easeOut(duration: 0.2)) {
                            proxy.scrollTo(last.id, anchor: .bottom)
                        }
                    }
                }
                .onChange(of: showEmojiTray) { opened in
                    if opened, let last = threadMessages.last {
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) {
                            withAnimation(.easeOut(duration: 0.2)) {
                                proxy.scrollTo(last.id, anchor: .bottom)
                            }
                        }
                    }
                }
                .onChange(of: composerFocused) { focused in
                    if focused && showEmojiTray {
                        showEmojiTray = false
                    }
                }
                }
            }

            Divider()

            if let replyMsg = replyingTo {
                HStack(spacing: 10) {
                    RoundedRectangle(cornerRadius: 2)
                        .fill(Color(red: 0.20, green: 0.78, blue: 0.35))
                        .frame(width: 4, height: 38)

                    VStack(alignment: .leading, spacing: 2) {
                        Text(client.contactName(for: replyMsg.address) ?? replyMsg.address)
                            .font(.caption.bold())
                            .foregroundColor(Color(red: 0.08, green: 0.50, blue: 0.24))
                            .lineLimit(1)
                        Text(replyMsg.body.trimmingCharacters(in: .whitespacesAndNewlines))
                            .font(.caption)
                            .foregroundColor(.secondary)
                            .lineLimit(2)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)

                    Button {
                        CallHaptics.controlTap()
                        withAnimation(.easeOut(duration: 0.16)) {
                            replyingTo = nil
                        }
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .font(.system(size: 20))
                            .foregroundColor(Color(.systemGray3))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Cancel reply")
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(Color(.secondarySystemBackground))
                .cornerRadius(12)
                .padding(.horizontal, 12)
                .padding(.top, 8)
                .padding(.bottom, 2)
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }

            HStack(spacing: 8) {
                HStack(spacing: 6) {
                    Button {
                        CallHaptics.controlTap()
                        if showEmojiTray {
                            showEmojiTray = false
                            composerFocused = true
                        } else {
                            composerFocused = false
                            showEmojiTray = true
                        }
                    } label: {
                        Image(systemName: showEmojiTray ? "keyboard" : "face.smiling")
                            .font(.system(size: 21, weight: .regular))
                            .foregroundColor(showEmojiTray ? Color(red: 0.08, green: 0.50, blue: 0.24) : .secondary)
                            .frame(width: 28, height: 28)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(showEmojiTray ? "Show keyboard" : "Show emojis")

                    TextField("Message", text: $draft, axis: .vertical)
                        .lineLimit(1...5)
                        .focused($composerFocused)
                        .simultaneousGesture(
                            TapGesture().onEnded {
                                if showEmojiTray {
                                    showEmojiTray = false
                                    composerFocused = true
                                }
                            }
                        )

                    // In-chat SIM selector inside the right side of the text box before Send
                    Menu {
                        ForEach(client.simSlots) { sim in
                            Button {
                                messageSimSlot = sim.slotIndex
                            } label: {
                                Label("\(sim.label) · \(sim.carrier)", systemImage: messageSimSlot == sim.slotIndex ? "checkmark" : "simcard")
                            }
                        }
                    } label: {
                        HStack(spacing: 3) {
                            Image(systemName: "simcard.fill")
                                .font(.system(size: 12, weight: .semibold))
                            Text("SIM \(messageSimSlot + 1)")
                                .font(.caption2.bold())
                        }
                        .foregroundColor(Color(red: 0.08, green: 0.50, blue: 0.24))
                        .padding(.horizontal, 8)
                        .frame(height: 28)
                        .background(Color(red: 0.20, green: 0.78, blue: 0.35).opacity(0.16))
                        .clipShape(Capsule())
                    }
                    .accessibilityLabel("Select SIM card for message")
                }
                .padding(.leading, 10)
                .padding(.trailing, 8)
                .padding(.vertical, 7)
                .background(Color(.secondarySystemBackground))
                .cornerRadius(20)

                Button {
                    let cleaned = EmergencyGuard.sanitizeSmsRecipient(activeAddress)
                    let trimmedDraft = draft.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !cleaned.isEmpty, !trimmedDraft.isEmpty else { return }
                    let body: String
                    if let replyMsg = replyingTo {
                        body = SmsReplyFormatter.formatQuotedSmsBody(
                            quotedText: replyMsg.body,
                            replyText: trimmedDraft
                        )
                    } else {
                        body = draft
                    }
                    draft = ""
                    replyingTo = nil
                    if resolvedAddress == nil && address == "__NEW__" {
                        resolvedAddress = cleaned
                    }
                    client.sendSms(to: cleaned, body: body, simSlot: messageSimSlot)
                } label: {
                    Image(systemName: "arrow.up.circle.fill")
                        .font(.system(size: 32))
                        .foregroundColor(Color(red: 0.20, green: 0.78, blue: 0.35))
                }
                .disabled(EmergencyGuard.sanitizeSmsRecipient(activeAddress).isEmpty || draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(Color(.systemBackground))

            if showEmojiTray {
                WhatsAppAndroidEmojiTray(
                    trayHeight: keyboardObserver.trayContentHeight,
                    onInsertEmoji: { emoji in
                        draft.append(emoji)
                    },
                    onBackspace: {
                        if !draft.isEmpty {
                            draft.removeLast()
                        }
                    }
                )
            }
        }
        .navigationTitle(isNewCompose ? "New Message" : (client.contactName(for: activeAddress) ?? activeAddress))
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(true)
        .background(DisableInteractivePopGesture())
        .toolbar {
            ToolbarItem(placement: .navigationBarLeading) {
                Button {
                    dismiss()
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "chevron.left")
                            .font(.body.weight(.semibold))
                        Text("Messages")
                    }
                }
            }
            if !isNewCompose {
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    if isDialable {
                        Button {
                            client.placeCall(activeAddress)
                        } label: {
                            Image(systemName: "phone.fill")
                        }
                        .disabled(!client.canPlaceCalls)
                    }
                    Menu {
                        let pinned = client.isThreadPinned(address: activeAddress)
                        Button {
                            client.togglePinThread(address: activeAddress)
                        } label: {
                            Label(pinned ? "Unpin Chat" : "Pin Chat", systemImage: pinned ? "pin.slash" : "pin")
                        }
                        let blocked = client.isBlocked(activeAddress)
                        Button(role: blocked ? nil : .destructive) {
                            if blocked {
                                client.unblockNumber(activeAddress)
                            } else {
                                client.blockNumber(activeAddress)
                            }
                        } label: {
                            Label(blocked ? "Unblock Sender" : "Block Spam Sender", systemImage: blocked ? "checkmark.shield" : "hand.raised.fill")
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                }
            }
        }
    }
}

private struct DisableInteractivePopGesture: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> Controller {
        Controller()
    }

    func updateUIViewController(_ uiViewController: Controller, context: Context) {
        uiViewController.disableSwipeBack()
    }

    final class Controller: UIViewController {
        override func viewWillAppear(_ animated: Bool) {
            super.viewWillAppear(animated)
            disableSwipeBack()
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            disableSwipeBack()
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            navigationController?.interactivePopGestureRecognizer?.isEnabled = true
        }

        func disableSwipeBack() {
            navigationController?.interactivePopGestureRecognizer?.isEnabled = false
        }
    }
}

/// WhatsApp-style right-swipe row for incoming SMS messages.
/// Only engages on clearly horizontal right drags so vertical scrolling remains smooth.
private struct SwipeToReplySmsRow<Content: View>: View {
    let enabled: Bool
    let onSwipeReply: () -> Void
    @ViewBuilder let content: () -> Content

    @State private var dragOffset: CGFloat = 0
    @State private var didTriggerHaptic: Bool = false

    private let triggerThreshold: CGFloat = 54
    private let maxDrag: CGFloat = 76

    var body: some View {
        ZStack(alignment: .leading) {
            if enabled && dragOffset > 8 {
                let progress = min(1.0, dragOffset / triggerThreshold)
                ZStack {
                    Circle()
                        .fill(progress >= 1.0 ? Color(red: 0.20, green: 0.78, blue: 0.35) : Color(.secondarySystemBackground))
                        .frame(width: 30, height: 30)
                    Image(systemName: "arrowshape.turn.up.left.fill")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(progress >= 1.0 ? .white : .secondary)
                }
                .scaleEffect(0.65 + 0.35 * progress)
                .opacity(Double(progress))
                .padding(.leading, 4)
            }

            content()
                .offset(x: enabled ? dragOffset : 0)
        }
        .contentShape(Rectangle())
        .simultaneousGesture(
            DragGesture(minimumDistance: 24, coordinateSpace: .local)
                .onChanged { value in
                    guard enabled else { return }
                    let dx = value.translation.width
                    let dy = value.translation.height
                    // Strictly ignore vertical/diagonal scrolls and left swipes
                    guard dx > 0, dx > abs(dy) * 2.0 else {
                        if dragOffset > 0 && abs(dy) > abs(dx) {
                            withAnimation(.spring(response: 0.24, dampingFraction: 0.8)) {
                                dragOffset = 0
                            }
                            didTriggerHaptic = false
                        }
                        return
                    }
                    let resisted: CGFloat
                    if dx <= triggerThreshold {
                        resisted = dx
                    } else {
                        resisted = triggerThreshold + (dx - triggerThreshold) * 0.28
                    }
                    dragOffset = min(maxDrag, resisted)
                    if dragOffset >= triggerThreshold && !didTriggerHaptic {
                        didTriggerHaptic = true
                        CallHaptics.controlTap()
                    }
                }
                .onEnded { value in
                    guard enabled else { return }
                    let shouldReply = dragOffset >= triggerThreshold - 2 && value.translation.width > 0
                    withAnimation(.spring(response: 0.26, dampingFraction: 0.78)) {
                        dragOffset = 0
                    }
                    didTriggerHaptic = false
                    if shouldReply {
                        onSwipeReply()
                    }
                }
        )
    }
}

struct IosSettingsView: View {
    @ObservedObject var client: ActorClient
    @State private var showRingtoneImporter: Bool = false
    @State private var showConfigExporter: Bool = false
    @State private var showConfigImporter: Bool = false
    @State private var exportConfigDoc: PeerConfigDocument = PeerConfigDocument()

    var body: some View {
        NavigationStack {
            Form {
                Section("Paired Actual Phone") {
                    Text(client.connectionState == .connected ? "Connected and ready for calls & messages." : client.statusDetail)
                        .font(.footnote)
                        .foregroundColor(.secondary)

                    Button("Check Connection") {
                        client.startDiscovery()
                    }

                    Button("Unpair & Enter Different Passcode", role: .destructive) {
                        client.unpairPhones()
                    }
                }

                Section(header: Text("Appearance"), footer: Text("System follows your iPhone Day/Night schedule automatically. Live calls stay dark for night comfort.")) {
                    Picker("Theme Mode", selection: Binding(
                        get: { client.appThemeMode },
                        set: { client.setAppThemeMode($0) }
                    )) {
                        ForEach(AppThemeMode.allCases) { mode in
                            Text(mode.label).tag(mode)
                        }
                    }
                    .pickerStyle(.segmented)

                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Text("Accent Color")
                                .font(.subheadline)
                            Spacer()
                            Text(client.appAccentTheme.label)
                                .font(.caption)
                                .foregroundColor(.secondary)
                        }
                        HStack(spacing: 12) {
                            ForEach(AppAccentTheme.allCases) { theme in
                                let selected = client.appAccentTheme == theme
                                Button {
                                    CallHaptics.controlTap()
                                    client.setAppAccentTheme(theme)
                                } label: {
                                    Circle()
                                        .fill(theme.color)
                                        .frame(width: 30, height: 30)
                                        .overlay(
                                            Image(systemName: "checkmark")
                                                .font(.caption.bold())
                                                .foregroundColor(.white)
                                                .opacity(selected ? 1 : 0)
                                        )
                                        .overlay(
                                            Circle()
                                                .stroke(Color.primary.opacity(selected ? 0.55 : 0.12), lineWidth: selected ? 2.5 : 1)
                                        )
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel(theme.label)
                            }
                        }
                    }
                    .padding(.vertical, 4)
                }

                Section(header: Text("Contacts"), footer: Text("Contacts sync once automatically when you first pair. Tap \"Update Contacts\" anytime to add new contacts from your Actual phone without overwriting saved ones.")) {
                    Button {
                        client.importFromActualPhone()
                    } label: {
                        Label("Update Contacts from Actual Phone", systemImage: "arrow.triangle.2.circlepath")
                    }
                    Button {
                        client.importFromiPhoneContacts()
                    } label: {
                        Label("Import from iPhone Contacts", systemImage: "person.badge.plus")
                    }
                    Text(client.contactStatusMessage ?? "\(client.contacts.count) contacts saved.")
                        .font(.caption)
                        .foregroundColor(.secondary)
                }

                Section(header: Text("Calls & Lock Screen"), footer: Text("Shows the normal iPhone call screen even when locked, and keeps both phones connected over Wi-Fi while the screen is off.")) {
                    Toggle("Full-Screen Incoming Call", isOn: Binding(
                        get: { client.callKitEnabled },
                        set: { client.toggleCallKit($0) }
                    ))
                    Toggle("Stay Connected When Locked", isOn: Binding(
                        get: { client.keepAliveWhileLocked },
                        set: { client.toggleKeepAliveWhileLocked($0) }
                    ))
                    Button("Allow Notifications (Calls & Messages)") {
                        client.requestNotificationPermission()
                    }
                    Toggle("Reduce Echo", isOn: Binding(
                        get: { client.aecEnabled },
                        set: { client.toggleAec($0) }
                    ))
                    Toggle("Boosted Mic (Quiet Voice)", isOn: Binding(
                        get: { client.micBoostEnabled },
                        set: { client.toggleMicBoost($0) }
                    ))
                    Toggle("Button & Call Vibrations", isOn: Binding(
                        get: { client.callHapticsEnabled },
                        set: { client.toggleCallHaptics($0) }
                    ))
                }

                Section(header: Text("Ringtones & Vibrations"), footer: Text("Custom audio files (WAV, M4A, MP3, CAF) are automatically converted and trimmed to 28 seconds so they play cleanly on the iPhone Lock Screen, CallKit, and alerts.")) {
                    Picker("Call Ringtone", selection: Binding(
                        get: { client.ringtonePreset },
                        set: { client.setRingtonePreset($0) }
                    )) {
                        ForEach(RingtonePreset.allCases) { preset in
                            if preset != .custom || client.customRingtoneFileName != nil {
                                Text(preset == .custom ? (client.customRingtoneDisplayName ?? preset.label) : preset.label)
                                    .tag(preset)
                            }
                        }
                    }
                    HStack {
                        Button {
                            client.togglePreviewRingtone()
                        } label: {
                            Label(
                                client.isPreviewingRingtone ? "Stop Preview" : "Preview Ringtone",
                                systemImage: client.isPreviewingRingtone ? "stop.circle.fill" : "play.circle.fill"
                            )
                        }
                        Spacer()
                        Button {
                            showRingtoneImporter = true
                        } label: {
                            Label("Import Audio...", systemImage: "square.and.arrow.down")
                        }
                    }
                    if let customName = client.customRingtoneDisplayName {
                        HStack {
                            Text("Custom: \(customName)")
                                .font(.caption)
                                .foregroundColor(.secondary)
                            Spacer()
                            Button("Remove", role: .destructive) {
                                client.removeCustomRingtone()
                            }
                            .font(.caption)
                        }
                    }
                    Toggle("Vibrate for Incoming Call", isOn: Binding(
                        get: { client.vibrateForIncomingCall },
                        set: { client.toggleVibrateForIncomingCall($0) }
                    ))
                    if client.vibrateForIncomingCall {
                        Picker("Vibration Pattern", selection: Binding(
                            get: { client.incomingVibratePattern },
                            set: { client.setIncomingVibratePattern($0) }
                        )) {
                            ForEach(IncomingVibratePattern.allCases) { pattern in
                                Text(pattern.label).tag(pattern)
                            }
                        }
                        Button {
                            client.previewIncomingVibrate()
                        } label: {
                            Label("Test Vibration", systemImage: "waveform.path")
                        }
                    }
                    Picker("Message Tone", selection: Binding(
                        get: { client.smsTonePreset },
                        set: { client.setSmsTonePreset($0) }
                    )) {
                        ForEach(SmsTonePreset.allCases) { tone in
                            Text(tone.label).tag(tone)
                        }
                    }
                    Toggle("Vibrate for Messages", isOn: Binding(
                        get: { client.vibrateForIncomingSms },
                        set: { client.toggleVibrateForIncomingSms($0) }
                    ))
                    if let soundMsg = client.soundStatusMessage {
                        Text(soundMsg)
                            .font(.caption)
                            .foregroundColor(.green)
                    }
                }

                Section(header: Text("Banking & App OTPs"), footer: Text("iOS restricts the native \"From Messages\" keyboard bar strictly to Apple's system SMS app. With Auto-Copy enabled, incoming JazzCash, Easypaisa, and banking OTPs are copied immediately so you can paste them in one tap—or tap \"Copy Code\" right on the notification.")) {
                    Toggle("Auto-Copy Banking OTPs", isOn: Binding(
                        get: { client.autoCopyOtp },
                        set: { client.toggleAutoCopyOtp($0) }
                    ))
                }

                Section(header: Text("Messages Icon, Widget & Counter"), footer: Text("To add the live Messages widget: touch and hold your Home Screen, tap + → Phone, and choose the Small or Medium widget (or Lock Screen counter). For a separate green Messages icon via Apple Shortcuts, copy the link below and use \"Open URL\" → \"Add to Home Screen\".")) {
                    Picker("App Icon Badge", selection: Binding(
                        get: { client.badgeMode },
                        set: { client.setBadgeMode($0) }
                    )) {
                        ForEach(AppBadgeMode.allCases) { mode in
                            Text(mode.label).tag(mode)
                        }
                    }
                    Button("Copy Messages Shortcut Link") {
                        UIPasteboard.general.string = "simplecallphone://messages"
                        client.configStatusMessage = "Copied simplecallphone://messages"
                    }
                    Button("Copy New Message Shortcut Link") {
                        UIPasteboard.general.string = "simplecallphone://compose"
                        client.configStatusMessage = "Copied simplecallphone://compose"
                    }
                }

                Section(header: Text("Remembered Device & Config"), footer: Text("Saved automatically to iPhone Keychain. Save a backup file once to Files or iCloud Drive so uninstalling and reinstalling via SideStore never loses your connection.")) {
                    LabeledContent("Paired Device", value: client.peerDeviceName)
                    if !client.knownHostAddresses.isEmpty {
                        ForEach(client.knownHostAddresses, id: \.self) { addr in
                            Text(addr)
                                .font(.caption.monospaced())
                                .foregroundColor(.secondary)
                        }
                    } else {
                        Text("No saved addresses yet — connect once to remember automatically.")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    }

                    Button {
                        exportConfigDoc = PeerConfigDocument(text: client.exportPeerConfigJson())
                        showConfigExporter = true
                    } label: {
                        Label("Save Backup File (Files / iCloud)", systemImage: "square.and.arrow.up.on.square")
                    }
                    .fileExporter(
                        isPresented: $showConfigExporter,
                        document: exportConfigDoc,
                        contentType: .json,
                        defaultFilename: "Phone-Connection-Backup.json"
                    ) { result in
                        switch result {
                        case .success:
                            client.configStatusMessage = "Backup file saved. Keep it in Files/iCloud to restore after reinstall."
                        case .failure(let error):
                            client.configStatusMessage = "Could not save backup file: \(error.localizedDescription)"
                        }
                    }

                    Button {
                        showConfigImporter = true
                    } label: {
                        Label("Restore Backup File", systemImage: "square.and.arrow.down.on.square")
                    }
                    .fileImporter(
                        isPresented: $showConfigImporter,
                        allowedContentTypes: [.json],
                        allowsMultipleSelection: false
                    ) { result in
                        switch result {
                        case .success(let urls):
                            if let first = urls.first {
                                _ = client.importPeerConfigFile(url: first)
                            }
                        case .failure(let error):
                            client.configStatusMessage = "Could not open backup file: \(error.localizedDescription)"
                        }
                    }

                    Button("Copy Saved Peer Config") {
                        UIPasteboard.general.string = client.exportPeerConfigJson()
                        client.configStatusMessage = "Copied config to clipboard."
                    }
                    Button("Import Peer Config from Clipboard") {
                        let pasted = UIPasteboard.general.string ?? ""
                        client.importPeerConfigJson(pasted)
                    }
                    if let note = client.configStatusMessage {
                        Text(note)
                            .font(.caption)
                            .foregroundColor(.green)
                    }
                }

                Section("Call Recordings") {
                    Button("Refresh Recordings") {
                        client.refreshRecordings()
                    }
                    if client.recordings.isEmpty {
                        Text("No recordings saved yet. Tap Record during a call.")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(client.recordings) { rec in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(client.contactName(for: rec.number) ?? rec.number)
                                        .font(.subheadline.weight(.medium))
                                    Text("\(rec.durationSec)s · \(max(1, rec.sizeBytes / 1024)) KB")
                                        .font(.caption2)
                                        .foregroundColor(.secondary)
                                }
                                Spacer()
                                Button(role: .destructive) {
                                    client.deleteRecording(rec.id)
                                } label: {
                                    Image(systemName: "trash")
                                }
                            }
                        }
                    }
                }

                Section("Blocked Spam Numbers") {
                    if client.blockedNumbers.isEmpty {
                        Text("No blocked numbers.")
                            .font(.caption)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(client.blockedNumbers, id: \.self) { num in
                            HStack {
                                Text(num)
                                    .font(.subheadline)
                                Spacer()
                                Button("Unblock") {
                                    client.unblockNumber(num)
                                }
                                .font(.caption.bold())
                            }
                        }
                    }
                }

                Section("About") {
                    LabeledContent("App Name", value: "Phone")
                    LabeledContent("Version", value: "2.0.3")
                    LabeledContent("Android Bridge", value: client.discoveredHostIp ?? "Searching...")
                }
            }
            .navigationTitle("Settings")
            .fileImporter(
                isPresented: $showRingtoneImporter,
                allowedContentTypes: [.audio],
                allowsMultipleSelection: false
            ) { result in
                switch result {
                case .success(let urls):
                    if let first = urls.first {
                        client.importCustomRingtone(from: first)
                    }
                case .failure(let error):
                    client.soundStatusMessage = "Could not open file: \(error.localizedDescription)"
                }
            }
        }
    }
}
