import Foundation

/// Smart OTP extractor tailored for Pakistani wallets/banks (JazzCash, Easypaisa, SadaPay, NayaPay,
/// HBL, Meezan, UBL, Alfalah, MCB, ABL, Askari, BOP, Faysal, JS Bank, SC) and global services
/// (WhatsApp, Google, Apple, Uber, Daraz, Foodpanda, Careem, etc.).
enum OtpExtractor {
    private static let otpKeywords: [String] = [
        "otp", "one time password", "one-time password", "one time pin", "one-time pin",
        "verification code", "verify code", "security code", "auth code", "login code",
        "passcode", "mpin", "tpin", "pin is", "code is", "code:", "otp:", "otp is",
        "confirmation code", "reset code", "secret code", "access code", "validation code",
        "transaction code", "2fa", "two-factor", "do not share", "never share", "don't share",
        "expires in", "valid for", "enter code", "use code", "verification", "verify your"
    ]

    private static let knownBrands: [(match: String, label: String)] = [
        ("jazzcash", "JazzCash"),
        ("jazz cash", "JazzCash"),
        ("easypaisa", "Easypaisa"),
        ("easy paisa", "Easypaisa"),
        ("sadapay", "SadaPay"),
        ("nayapay", "NayaPay"),
        ("meezan", "Meezan Bank"),
        ("hbl", "HBL"),
        ("ubl", "UBL"),
        ("alfalah", "Bank Alfalah"),
        ("mcb", "MCB"),
        ("allied", "ABL"),
        ("abl", "ABL"),
        ("askari", "Askari Bank"),
        ("faysal", "Faysal Bank"),
        ("bop", "Bank of Punjab"),
        ("js bank", "JS Bank"),
        ("jsbank", "JS Bank"),
        ("zindigi", "Zindigi"),
        ("upaisa", "UPaisa"),
        ("konnect", "HBL Konnect"),
        ("standard chartered", "Standard Chartered"),
        ("habibmetro", "HabibMetro"),
        ("soneri", "Soneri Bank"),
        ("raast", "Raast"),
        ("whatsapp", "WhatsApp"),
        ("telegram", "Telegram"),
        ("google", "Google"),
        ("apple", "Apple"),
        ("daraz", "Daraz"),
        ("foodpanda", "foodpanda"),
        ("careem", "Careem"),
        ("uber", "Uber"),
        ("indrive", "inDrive"),
        ("binance", "Binance"),
        ("payoneer", "Payoneer"),
        ("wise", "Wise"),
        ("facebook", "Facebook"),
        ("instagram", "Instagram"),
        ("tiktok", "TikTok"),
        ("microsoft", "Microsoft"),
        ("amazon", "Amazon"),
        ("netflix", "Netflix")
    ]

    /// Extracts an OTP code from an SMS body if the message looks like a genuine verification/OTP SMS.
    static func extractCode(from body: String, sender: String = "") -> String? {
        let lowerBody = body.lowercased()
        let lowerSender = sender.lowercased()
        let hasKeyword = otpKeywords.contains { lowerBody.contains($0) }
        let isShortCode = (3...6).contains(sender.filter(\.isNumber).count) && !sender.hasPrefix("+")
        let isKnownSender = knownBrands.contains { lowerSender.contains($0.match) || lowerBody.contains($0.match) }

        guard hasKeyword || (isKnownSender && lowerBody.contains("code")) || (isShortCode && lowerBody.contains("pin")) else {
            return nil
        }

        // Priority 1: Explicit pattern right next to OTP / code / pin keyword (supports 123-456 & 123 456)
        let explicitPatterns: [String] = [
            #"(?i)(?:otp|one[\s-]?time[\s-]?(?:password|pin|code)|verification\s+code|security\s+code|login\s+code|passcode|auth\s+code|confirmation\s+code|secret\s+code|code|pin)\s*(?:is|:|-|for\s+[^:\d]{1,32}is|for\s+[^:\d]{1,32}:)?\s*([0-9]{3}[\s-][0-9]{3}|[0-9]{4,8})\b"#,
            #"(?i)\b([0-9]{3}[\s-][0-9]{3}|[0-9]{4,8})\s+is\s+(?:your|the)\s+(?:otp|one[\s-]?time|verification|security|login|auth|secret|confirmation|access)?\s*(?:code|pin|password|otp)"#,
            #"(?i)\buse\s+([0-9]{3}[\s-][0-9]{3}|[0-9]{4,8})\s+(?:as|to)"#,
            #"(?i)\bg-([0-9]{6})\b"#
        ]

        for pattern in explicitPatterns {
            if let regex = try? NSRegularExpression(pattern: pattern),
               let match = regex.firstMatch(in: body, range: NSRange(body.startIndex..., in: body)),
               match.numberOfRanges > 1,
               let range = Range(match.range(at: 1), in: body) {
                let raw = String(body[range])
                let digits = raw.filter(\.isNumber)
                if isPlausibleOtp(digits, fullText: body, matchRange: range) {
                    return digits
                }
            }
        }

        // Priority 2: Fallback standalone 4–8 digit token (skipping currency, dates, masked cards, phone numbers)
        if hasKeyword,
           let regex = try? NSRegularExpression(pattern: #"\b([0-9]{4,8})\b"#) {
            let matches = regex.matches(in: body, range: NSRange(body.startIndex..., in: body))
            for match in matches {
                guard let range = Range(match.range(at: 1), in: body) else { continue }
                let digits = String(body[range])
                if isPlausibleOtp(digits, fullText: body, matchRange: range) {
                    return digits
                }
            }
        }

        return nil
    }

    static func brandName(for sender: String, body: String) -> String {
        let lowerSender = sender.lowercased()
        let lowerBody = body.lowercased()
        for item in knownBrands {
            if lowerSender.contains(item.match) {
                return item.label
            }
        }
        for item in knownBrands {
            if lowerBody.contains(item.match) {
                return item.label
            }
        }
        let cleaned = sender.trimmingCharacters(in: .whitespacesAndNewlines)
        return cleaned.isEmpty ? "Verification" : cleaned
    }

    private static func isPlausibleOtp(_ digits: String, fullText: String, matchRange: Range<String.Index>) -> Bool {
        guard digits.count >= 4 && digits.count <= 8 else { return false }
        // Ignore obvious calendar years when alone
        if digits.count == 4, let year = Int(digits), year >= 2019 && year <= 2035 {
            let prefixStart = fullText.index(matchRange.lowerBound, offsetBy: -2, limitedBy: fullText.startIndex) ?? fullText.startIndex
            let before = String(fullText[prefixStart..<matchRange.lowerBound])
            if before.contains("/") || before.contains("-") { return false }
        }
        // Check context immediately before digits to avoid PKR amounts / card tails / phone numbers
        let backStart = fullText.index(matchRange.lowerBound, offsetBy: -6, limitedBy: fullText.startIndex) ?? fullText.startIndex
        let prefix = fullText[backStart..<matchRange.lowerBound].lowercased()
        if prefix.hasSuffix("rs.") || prefix.hasSuffix("rs ") || prefix.hasSuffix("pkr ") || prefix.hasSuffix("pkr") {
            return false
        }
        if prefix.hasSuffix("****") || prefix.hasSuffix("xxxx") || prefix.hasSuffix("ending ") {
            return false
        }
        // Check immediately after digits to avoid PKR decimals like "5000.00" or "%"
        if matchRange.upperBound < fullText.endIndex {
            let nextChar = fullText[matchRange.upperBound]
            if nextChar == "%" || nextChar == "/" {
                return false
            }
            if nextChar == "." {
                let afterIdx = fullText.index(after: matchRange.upperBound)
                if afterIdx < fullText.endIndex && fullText[afterIdx].isNumber {
                    return false
                }
            }
        }
        return true
    }
}
