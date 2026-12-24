import SwiftUI
import UIKit

/// Formats quoted SMS replies with Unicode Mathematical Sans-Serif Italic so modern Android
/// and iOS messaging apps display quoted context in italics over plain-text carrier SMS.
enum SmsReplyFormatter {
    static func toUnicodeItalic(_ text: String) -> String {
        var result = String.UnicodeScalarView()
        result.reserveCapacity(text.unicodeScalars.count)
        for scalar in text.unicodeScalars {
            let v = scalar.value
            if v >= 0x41 && v <= 0x5A {
                // 'A'...'Z' -> U+1D608...U+1D621 (Mathematical Sans-Serif Italic Capital)
                if let italic = UnicodeScalar(0x1D608 + (v - 0x41)) {
                    result.append(italic)
                    continue
                }
            } else if v >= 0x61 && v <= 0x7A {
                // 'a'...'z' -> U+1D622...U+1D63B (Mathematical Sans-Serif Italic Small)
                if let italic = UnicodeScalar(0x1D622 + (v - 0x61)) {
                    result.append(italic)
                    continue
                }
            }
            result.append(scalar)
        }
        return String(result)
    }

    static func formatQuotedSmsBody(quotedText: String, replyText: String) -> String {
        let cleanQuote = quotedText.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanReply = replyText.trimmingCharacters(in: .whitespacesAndNewlines)
        let italicQuote = toUnicodeItalic(cleanQuote)
        return "\u{201C}\(italicQuote)\u{201D}\n\n\(cleanReply)"
    }
}

struct NotoEmojiSkinVariant: Decodable, Identifiable, Hashable {
    let e: String
    let x: Int
    let y: Int

    var id: String { e }
}

struct NotoEmojiEntry: Decodable, Identifiable, Hashable {
    let e: String
    let c: Int
    let x: Int
    let y: Int
    let k: String
    let s: [NotoEmojiSkinVariant]?

    var id: String { e }
}

enum WhatsAppEmojiCategory: Int, CaseIterable, Identifiable {
    case recent = 0
    case smileysAndPeople = 1
    case animalsAndNature = 2
    case foodAndDrink = 3
    case activity = 4
    case travelAndPlaces = 5
    case objects = 6
    case symbols = 7
    case flags = 8

    var id: Int { rawValue }

    var title: String {
        switch self {
        case .recent: return "Frequently used"
        case .smileysAndPeople: return "Smileys & people"
        case .animalsAndNature: return "Animals & nature"
        case .foodAndDrink: return "Food & drink"
        case .activity: return "Activity"
        case .travelAndPlaces: return "Travel & places"
        case .objects: return "Objects"
        case .symbols: return "Symbols"
        case .flags: return "Flags"
        }
    }

    var systemImage: String {
        switch self {
        case .recent: return "clock"
        case .smileysAndPeople: return "face.smiling"
        case .animalsAndNature: return "pawprint"
        case .foodAndDrink: return "fork.knife"
        case .activity: return "sportscourt"
        case .travelAndPlaces: return "car.fill"
        case .objects: return "lightbulb"
        case .symbols: return "number"
        case .flags: return "flag"
        }
    }
}

/// Loads bundled WhatsApp/Apple-style emoji metadata and slices crisp 32x32 tiles
/// on demand from `whatsapp_emoji_sheet_32.png` (2108x2108, 34 px cell pitch with 1 px margin).
final class NotoEmojiStore: ObservableObject {
    static let shared = NotoEmojiStore()

    @Published private(set) var isReady: Bool = false
    @Published private(set) var allEntries: [NotoEmojiEntry] = []
    @Published private(set) var byCategory: [Int: [NotoEmojiEntry]] = [:]
    @Published private(set) var recentEmojis: [String] = []

    private var entriesByChar: [String: (x: Int, y: Int, base: NotoEmojiEntry?)] = [:]
    private var sheetCGImage: CGImage?
    private let sheetLock = NSLock()
    private let tileCache = NSCache<NSString, UIImage>()
    private var didStartLoad = false

    private static let recentsKey = "trrn.ios.notoEmojiRecents"
    private static let defaultRecents = [
        "😂", "❤️", "👍", "😭", "🙏", "🔥", "😊", "🥰",
        "😍", "🤣", "✨", "👌", "🤝", "🎉", "💯", "🙌"
    ]

    private init() {
        tileCache.countLimit = 900
        if let saved = UserDefaults.standard.stringArray(forKey: Self.recentsKey), !saved.isEmpty {
            recentEmojis = saved
        } else {
            recentEmojis = Self.defaultRecents
        }
    }

    func prepareIfNeeded() {
        sheetLock.lock()
        if didStartLoad {
            sheetLock.unlock()
            return
        }
        didStartLoad = true
        sheetLock.unlock()

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self else { return }

            var loadedEntries: [NotoEmojiEntry] = []
            if let jsonUrl = Bundle.main.url(forResource: "whatsapp_emoji_catalog", withExtension: "json"),
               let data = try? Data(contentsOf: jsonUrl),
               let decoded = try? JSONDecoder().decode([NotoEmojiEntry].self, from: data) {
                loadedEntries = decoded
            }

            var grouped: [Int: [NotoEmojiEntry]] = [:]
            var charMap: [String: (x: Int, y: Int, base: NotoEmojiEntry?)] = [:]
            for item in loadedEntries {
                grouped[item.c, default: []].append(item)
                charMap[item.e] = (item.x, item.y, item)
                if let skins = item.s {
                    for sv in skins {
                        charMap[sv.e] = (sv.x, sv.y, item)
                    }
                }
            }

            var cg: CGImage? = nil
            if let imgUrl = Bundle.main.url(forResource: "whatsapp_emoji_sheet_32", withExtension: "png"),
               let img = UIImage(contentsOfFile: imgUrl.path) {
                cg = img.cgImage
            }

            self.sheetLock.lock()
            self.sheetCGImage = cg
            self.entriesByChar = charMap
            self.sheetLock.unlock()

            DispatchQueue.main.async {
                self.allEntries = loadedEntries
                self.byCategory = grouped
                self.isReady = true
            }
        }
    }

    func recentTileList() -> [(emoji: String, x: Int, y: Int, base: NotoEmojiEntry?)] {
        sheetLock.lock()
        let map = entriesByChar
        sheetLock.unlock()
        return recentEmojis.map { ch in
            if let info = map[ch] {
                return (ch, info.x, info.y, info.base)
            }
            return (ch, 0, 0, nil)
        }
    }

    func recordRecent(_ emoji: String) {
        var next = recentEmojis.filter { $0 != emoji }
        next.insert(emoji, at: 0)
        if next.count > 40 {
            next = Array(next.prefix(40))
        }
        recentEmojis = next
        UserDefaults.standard.set(next, forKey: Self.recentsKey)
    }

    func image(sheetX: Int, sheetY: Int) -> UIImage? {
        let key = "\(sheetX)_\(sheetY)" as NSString
        if let cached = tileCache.object(forKey: key) {
            return cached
        }
        sheetLock.lock()
        let cg = sheetCGImage
        sheetLock.unlock()
        guard let cg else { return nil }

        let cropRect = CGRect(x: sheetX * 34 + 1, y: sheetY * 34 + 1, width: 32, height: 32)
        guard cropRect.maxX <= CGFloat(cg.width),
              cropRect.maxY <= CGFloat(cg.height),
              let cropped = cg.cropping(to: cropRect) else {
            return nil
        }
        let uiImage = UIImage(cgImage: cropped, scale: 1.0, orientation: .up)
        tileCache.setObject(uiImage, forKey: key)
        return uiImage
    }
}

private struct NotoEmojiGlyphView: View {
    let emoji: String
    let sheetX: Int
    let sheetY: Int
    var size: CGFloat = 30

    var body: some View {
        // Render directly via Apple CoreText color-emoji atlas at native Retina DPI
        // so emojis appear razor-sharp like WhatsApp without 32px bitmap upscaling blur.
        Text(emoji)
            .font(.system(size: size * 0.94))
            .minimumScaleFactor(0.7)
            .frame(width: size, height: size)
    }
}

/// Records the live iOS system keyboard height so swapping between keyboard and Android emoji
/// drawer preserves the exact composer position without layout jumps.
final class KeyboardHeightObserver: ObservableObject {
    @Published var keyboardHeight: CGFloat = 336

    private var observers: [NSObjectProtocol] = []

    init() {
        let center = NotificationCenter.default
        let handleFrame: (Notification) -> Void = { [weak self] note in
            guard let endFrame = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect else { return }
            let screenHeight = UIScreen.main.bounds.height
            // Record only when keyboard is actively resting on screen (not dismissing off-bottom)
            if endFrame.height > 140 && endFrame.minY < screenHeight - 20 {
                DispatchQueue.main.async {
                    self?.keyboardHeight = endFrame.height
                }
            }
        }

        observers.append(
            center.addObserver(forName: UIResponder.keyboardWillShowNotification, object: nil, queue: .main, using: handleFrame)
        )
        observers.append(
            center.addObserver(forName: UIResponder.keyboardWillChangeFrameNotification, object: nil, queue: .main, using: handleFrame)
        )
    }

    deinit {
        for obs in observers {
            NotificationCenter.default.removeObserver(obs)
        }
    }

    var bottomSafeAreaInset: CGFloat {
        UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .flatMap { $0.windows }
            .first(where: { $0.isKeyWindow })?
            .safeAreaInsets.bottom ?? 34
    }

    var trayContentHeight: CGFloat {
        max(248, keyboardHeight - bottomSafeAreaInset)
    }
}

/// Android WhatsApp-style Noto Color Emoji drawer matching the iOS keyboard footprint.
struct WhatsAppAndroidEmojiTray: View {
    @ObservedObject private var store = NotoEmojiStore.shared
    let trayHeight: CGFloat
    let onInsertEmoji: (String) -> Void
    let onBackspace: () -> Void

    @State private var selectedCategory: WhatsAppEmojiCategory = .smileysAndPeople
    @State private var isSearching: Bool = false
    @State private var searchQuery: String = ""
    @State private var skinToneAnchor: NotoEmojiEntry? = nil
    @FocusState private var searchFocused: Bool

    private let columns = Array(repeating: GridItem(.flexible(), spacing: 4), count: 8)
    private let whatsAppGreen = Color(red: 0.00, green: 0.66, blue: 0.52)

    private var displayedSearchEntries: [NotoEmojiEntry] {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty {
            return Array(store.allEntries.prefix(96))
        }
        let terms = q.split(separator: " ").map(String.init)
        return store.allEntries.filter { entry in
            terms.allSatisfy { entry.k.contains($0) || entry.e == $0 }
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            Divider()

            if isSearching {
                searchModeView
            } else {
                categoryModeView
            }
        }
        .frame(height: isSearching ? 126 : trayHeight)
        .background(Color(.secondarySystemBackground).ignoresSafeArea(edges: .bottom))
        .onAppear {
            store.prepareIfNeeded()
        }
    }

    @ViewBuilder
    private var categoryModeView: some View {
        // 1. WhatsApp category icon bar with active green underline (tap or swipe tabs below)
        HStack(spacing: 0) {
            ForEach(WhatsAppEmojiCategory.allCases) { cat in
                Button {
                    UIImpactFeedbackGenerator(style: .light).impactOccurred()
                    skinToneAnchor = nil
                    withAnimation(.easeInOut(duration: 0.2)) {
                        selectedCategory = cat
                    }
                } label: {
                    VStack(spacing: 6) {
                        Image(systemName: cat.systemImage)
                            .font(.system(size: 16, weight: selectedCategory == cat ? .semibold : .regular))
                            .foregroundColor(selectedCategory == cat ? whatsAppGreen : .secondary)
                            .frame(maxWidth: .infinity)
                            .padding(.top, 8)
                        Rectangle()
                            .fill(selectedCategory == cat ? whatsAppGreen : Color.clear)
                            .frame(height: 2.5)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(cat.title)
            }
        }
        .background(Color(.systemBackground).opacity(0.65))

        // 2. Swipeable emoji grids across categories + floating skin-tone selector strip
        ZStack(alignment: .bottom) {
            if !store.isReady {
                VStack(spacing: 8) {
                    ProgressView()
                    Text("Loading Emojis...")
                        .font(.caption)
                        .foregroundColor(.secondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                TabView(selection: $selectedCategory) {
                    ForEach(WhatsAppEmojiCategory.allCases) { cat in
                        ScrollView {
                            VStack(alignment: .leading, spacing: 8) {
                                Text(cat.title)
                                    .font(.caption.weight(.semibold))
                                    .foregroundColor(.secondary)
                                    .padding(.horizontal, 12)
                                    .padding(.top, 8)

                                if cat == .recent {
                                    let recents = store.recentTileList()
                                    if recents.isEmpty {
                                        Text("Tap any emoji to build your Recent list.")
                                            .font(.caption)
                                            .foregroundColor(.secondary)
                                            .padding(.horizontal, 12)
                                            .padding(.vertical, 24)
                                    } else {
                                        LazyVGrid(columns: columns, spacing: 8) {
                                            ForEach(recents, id: \.emoji) { item in
                                                emojiTileButton(
                                                    emoji: item.emoji,
                                                    sheetX: item.x,
                                                    sheetY: item.y,
                                                    skinEntry: item.base
                                                )
                                            }
                                        }
                                        .padding(.horizontal, 8)
                                    }
                                } else {
                                    let items = store.byCategory[cat.rawValue] ?? []
                                    LazyVGrid(columns: columns, spacing: 8) {
                                        ForEach(items) { item in
                                            emojiTileButton(
                                                emoji: item.e,
                                                sheetX: item.x,
                                                sheetY: item.y,
                                                skinEntry: item.s != nil ? item : nil
                                            )
                                        }
                                    }
                                    .padding(.horizontal, 8)
                                }
                            }
                            .padding(.bottom, 12)
                        }
                        .scrollDismissesKeyboard(.never)
                        .onTapGesture {
                            if skinToneAnchor != nil { skinToneAnchor = nil }
                        }
                        .tag(cat)
                    }
                }
                .tabViewStyle(.page(indexDisplayMode: .never))
                .onChange(of: selectedCategory) { _ in
                    if skinToneAnchor != nil {
                        skinToneAnchor = nil
                    }
                }
            }

            if let anchor = skinToneAnchor, let variants = anchor.s {
                skinTonePopover(base: anchor, variants: variants)
                    .padding(.bottom, 8)
                    .transition(.scale(scale: 0.92).combined(with: .opacity))
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)

        // 3. WhatsApp Android bottom action dock (Search on left, Backspace on right)
        HStack {
            Button {
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                skinToneAnchor = nil
                isSearching = true
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.06) {
                    searchFocused = true
                }
            } label: {
                Image(systemName: "magnifyingglass")
                    .font(.system(size: 18, weight: .medium))
                    .foregroundColor(.secondary)
                    .frame(width: 44, height: 38)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Search emojis")

            Spacer()

            Text("WhatsApp Emojis")
                .font(.caption2.weight(.medium))
                .foregroundColor(.secondary.opacity(0.75))

            Spacer()

            Button {
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                onBackspace()
            } label: {
                Image(systemName: "delete.left")
                    .font(.system(size: 18, weight: .medium))
                    .foregroundColor(.secondary)
                    .frame(width: 44, height: 38)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Delete character")
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 3)
        .background(Color(.systemBackground).opacity(0.65))
    }

    @ViewBuilder
    private var searchModeView: some View {
        VStack(spacing: 6) {
            // Horizontal fast results strip above keyboard
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(spacing: 10) {
                    ForEach(Array(displayedSearchEntries.prefix(60))) { item in
                        Button {
                            selectEmoji(item.e)
                        } label: {
                            NotoEmojiGlyphView(emoji: item.e, sheetX: item.x, sheetY: item.y, size: 32)
                                .padding(4)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 12)
            }
            .frame(height: 54)

            HStack(spacing: 8) {
                Button {
                    searchFocused = false
                    searchQuery = ""
                    isSearching = false
                } label: {
                    Image(systemName: "arrow.left")
                        .font(.system(size: 17, weight: .semibold))
                        .foregroundColor(.secondary)
                        .padding(8)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Back to emoji categories")

                HStack(spacing: 6) {
                    Image(systemName: "magnifyingglass")
                        .font(.caption)
                        .foregroundColor(.secondary)
                    TextField("Search WhatsApp emojis", text: $searchQuery)
                        .focused($searchFocused)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled(true)
                    if !searchQuery.isEmpty {
                        Button {
                            searchQuery = ""
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .font(.caption)
                                .foregroundColor(.secondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 7)
                .background(Color(.systemBackground))
                .cornerRadius(16)

                Button {
                    UIImpactFeedbackGenerator(style: .light).impactOccurred()
                    onBackspace()
                } label: {
                    Image(systemName: "delete.left")
                        .font(.system(size: 17, weight: .medium))
                        .foregroundColor(.secondary)
                        .padding(8)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Delete character")
            }
            .padding(.horizontal, 10)
            .padding(.bottom, 6)
        }
        .padding(.top, 6)
    }

    @ViewBuilder
    private func emojiTileButton(emoji: String, sheetX: Int, sheetY: Int, skinEntry: NotoEmojiEntry?) -> some View {
        NotoEmojiGlyphView(emoji: emoji, sheetX: sheetX, sheetY: sheetY, size: 30)
            .frame(width: 40, height: 40)
            .contentShape(Rectangle())
            .onTapGesture {
                if skinToneAnchor != nil {
                    skinToneAnchor = nil
                } else {
                    selectEmoji(emoji)
                }
            }
            .onLongPressGesture(minimumDuration: 0.32) {
                if let entry = skinEntry, entry.s != nil {
                    UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                    withAnimation(.easeOut(duration: 0.14)) {
                        skinToneAnchor = entry
                    }
                }
            }
            .accessibilityLabel(emoji)
    }

    @ViewBuilder
    private func skinTonePopover(base: NotoEmojiEntry, variants: [NotoEmojiSkinVariant]) -> some View {
        HStack(spacing: 8) {
            Button {
                selectEmoji(base.e)
                skinToneAnchor = nil
            } label: {
                NotoEmojiGlyphView(emoji: base.e, sheetX: base.x, sheetY: base.y, size: 30)
                    .padding(4)
            }
            .buttonStyle(.plain)

            ForEach(variants) { variant in
                Button {
                    selectEmoji(variant.e)
                    skinToneAnchor = nil
                } label: {
                    NotoEmojiGlyphView(emoji: variant.e, sheetX: variant.x, sheetY: variant.y, size: 30)
                        .padding(4)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 6)
        .background(Color(.systemBackground))
        .cornerRadius(16)
        .shadow(color: Color.black.opacity(0.22), radius: 10, x: 0, y: 4)
        .overlay(
            RoundedRectangle(cornerRadius: 16)
                .stroke(Color.secondary.opacity(0.2), lineWidth: 1)
        )
    }

    private func selectEmoji(_ emoji: String) {
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        store.recordRecent(emoji)
        onInsertEmoji(emoji)
    }
}
