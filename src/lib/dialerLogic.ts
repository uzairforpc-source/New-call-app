export interface SimSlot {
  slotIndex: number;
  label: string;
  carrier: string;
  number: string;
}

export interface Contact {
  id: string;
  name: string;
  phone: string;
  tag?: string;
}

export type SmsDirection = 'in' | 'out';
export type SmsStatus = 'sending' | 'sent' | 'delivered' | 'failed';

export interface SmsMessage {
  id: string;
  address: string;
  body: string;
  direction: SmsDirection;
  timestamp: number;
  simSlot: number;
  status: SmsStatus;
  unread?: boolean;
}

export interface SmsThread {
  id: string;
  address: string;
  latest: SmsMessage;
  unreadCount: number;
  hasFailed: boolean;
}

export interface CallLogEntry {
  id: string;
  number: string;
  type: 'incoming' | 'outgoing' | 'missed';
  simSlot: number;
  durationSec: number;
  timestamp: string;
}

export interface CallRecording {
  id: string;
  number: string;
  contactName?: string;
  simSlot: number;
  durationSec: number;
  sizeBytes: number;
  createdAt: number;
}

const CHAR_TO_DIGIT: Record<string, string> = {
  a: '2', b: '2', c: '2',
  d: '3', e: '3', f: '3',
  g: '4', h: '4', i: '4',
  j: '5', k: '5', l: '5',
  m: '6', n: '6', o: '6',
  p: '7', q: '7', r: '7', s: '7',
  t: '8', u: '8', v: '8',
  w: '9', x: '9', y: '9', z: '9',
};

export function normalizeDigits(value: string): string {
  return value.replace(/[^0-9]/g, '');
}

export function phoneMatchKey(value: string): string {
  const digits = normalizeDigits(value);
  if (digits.length >= 10) {
    return digits.slice(-10);
  }
  return digits;
}

export function nameToT9(name: string): string {
  let out = '';
  for (const ch of name.toLowerCase()) {
    if (ch in CHAR_TO_DIGIT) {
      out += CHAR_TO_DIGIT[ch];
    } else if (ch >= '0' && ch <= '9') {
      out += ch;
    } else if (ch === ' ') {
      out += ' ';
    }
  }
  return out;
}

/**
 * Scores a contact against a keypad query.
 * Lower score is better; returns null if no match.
 * Supports:
 * - Phone prefix match (e.g. "0317" -> matches numbers starting with 0317 first)
 * - Phone substring match (e.g. "1234")
 * - T9 word-prefix match (e.g. "228" -> "Abu")
 * - T9 full-name substring match
 * - Direct text match (when typed via keyboard)
 */
export function t9MatchScore(query: string, name: string, phone: string): number | null {
  const trimmed = query.trim();
  if (!trimmed) return null;

  const qDigits = normalizeDigits(trimmed);
  const pDigits = normalizeDigits(phone);
  const qLower = trimmed.toLowerCase();
  const nLower = name.toLowerCase();

  if (qDigits.length > 0 && pDigits.length > 0) {
    if (pDigits.startsWith(qDigits)) return 10;
    if (pDigits.includes(qDigits)) return 40;
  }

  // Handle +92 vs leading 0 equivalence for Pakistani numbers (e.g. query 0317 matches +92317...)
  if (qDigits.startsWith('0') && qDigits.length >= 2 && pDigits.startsWith('92')) {
    const localPhone = '0' + pDigits.slice(2);
    if (localPhone.startsWith(qDigits)) return 12;
  }

  if (qDigits.length > 0) {
    const t9Words = nameToT9(name).split(/\s+/).filter(Boolean);
    const t9Compact = t9Words.join('');
    if (t9Words.some((word) => word.startsWith(qDigits))) return 20;
    if (t9Compact.startsWith(qDigits)) return 25;
    if (t9Compact.includes(qDigits)) return 55;
  }

  if (nLower.startsWith(qLower)) return 15;
  if (nLower.includes(qLower)) return 50;

  return null;
}

export function searchContactsT9(query: string, contacts: Contact[]): Contact[] {
  const trimmed = query.trim();
  if (!trimmed) return [];
  return contacts
    .map((contact) => ({ contact, score: t9MatchScore(trimmed, contact.name, contact.phone) }))
    .filter((item): item is { contact: Contact; score: number } => item.score !== null)
    .sort((a, b) => a.score - b.score || a.contact.name.localeCompare(b.contact.name))
    .map((item) => item.contact);
}

export function extractOtpCode(body: string, sender: string): string | null {
  const context = `${sender} ${body}`.toLowerCase();
  const looksLikeOtp = /(otp|code|pin|verify|verification|password|mpin|login|transaction)/.test(context);
  if (!looksLikeOtp) return null;
  const match = body.match(/\b(\d{4,8})\b/);
  return match ? match[1] : null;
}

export function groupSmsThreads(messages: SmsMessage[], blockedNumbers: string[]): SmsThread[] {
  const blockedKeys = new Set(blockedNumbers.map((n) => phoneMatchKey(n) || n.toLowerCase()));
  const latestMap = new Map<string, SmsMessage>();
  const unreadMap = new Map<string, number>();
  const failedMap = new Map<string, boolean>();

  for (const msg of messages) {
    const key = phoneMatchKey(msg.address) || msg.address.toLowerCase();
    if (blockedKeys.has(key) && msg.direction === 'in') {
      continue;
    }
    if (msg.unread && msg.direction === 'in') {
      unreadMap.set(key, (unreadMap.get(key) ?? 0) + 1);
    }
    if (msg.status === 'failed') {
      failedMap.set(key, true);
    }
    const existing = latestMap.get(key);
    if (!existing || msg.timestamp >= existing.timestamp) {
      latestMap.set(key, msg);
    }
  }

  return Array.from(latestMap.entries())
    .map(([id, latest]) => ({
      id,
      address: latest.address,
      latest,
      unreadCount: unreadMap.get(id) ?? 0,
      hasFailed: failedMap.get(id) ?? false,
    }))
    .sort((a, b) => b.latest.timestamp - a.latest.timestamp);
}

export function formatDuration(seconds: number): string {
  const s = Math.max(0, Math.floor(seconds));
  const mins = Math.floor(s / 60);
  const rem = s % 60;
  return `${String(mins).padStart(2, '0')}:${String(rem).padStart(2, '0')}`;
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

/**
 * Estimates voice packet size for 20ms frame at 16 kHz mono.
 * Raw PCM: 320 samples * 2 bytes = 640 bytes.
 * IMA ADPCM 4:1: 4-byte state header + 160 bytes nibbles = 164 bytes.
 */
export function calculateAudioSavings(codec: 'pcm' | 'adpcm') {
  const rawFrameBytes = 640;
  const encodedFrameBytes = codec === 'adpcm' ? 164 : 640;
  const savingsPct = Math.round(((rawFrameBytes - encodedFrameBytes) / rawFrameBytes) * 100);
  const kbps = Math.round((encodedFrameBytes * 50 * 8) / 1000);
  return { rawFrameBytes, encodedFrameBytes, savingsPct, kbps };
}

export class ReplayWindow {
  private readonly windowSize: number;
  private maxSeq = -1;
  private seen = new Set<number>();

  constructor(windowSize = 64) {
    this.windowSize = windowSize;
  }

  accept(seq: number): boolean {
    if (seq < 0) return false;
    if (this.maxSeq === -1) {
      this.maxSeq = seq;
      this.seen.add(seq);
      return true;
    }
    if (seq > this.maxSeq) {
      this.maxSeq = seq;
      this.seen.add(seq);
      const minAllowed = this.maxSeq - this.windowSize + 1;
      for (const s of this.seen) {
        if (s < minAllowed) this.seen.delete(s);
      }
      return true;
    }
    const diff = this.maxSeq - seq;
    if (diff >= this.windowSize) return false;
    if (this.seen.has(seq)) return false;
    this.seen.add(seq);
    return true;
  }
}

export class PinRateLimiter {
  private attempts = new Map<string, { failures: number; lockedUntil: number }>();
  private readonly maxFailures = 5;

  isLockedOut(ip: string, nowMs: number): boolean {
    const entry = this.attempts.get(ip);
    if (!entry) return false;
    return nowMs < entry.lockedUntil;
  }

  recordFailure(ip: string, nowMs: number): number {
    const entry = this.attempts.get(ip) ?? { failures: 0, lockedUntil: 0 };
    entry.failures += 1;
    if (entry.failures >= this.maxFailures) {
      const exponent = Math.min(entry.failures - this.maxFailures, 4);
      const lockoutMs = 30_000 * Math.pow(2, exponent);
      entry.lockedUntil = nowMs + lockoutMs;
    }
    this.attempts.set(ip, entry);
    return entry.lockedUntil;
  }

  recordSuccess(ip: string): void {
    this.attempts.delete(ip);
  }
}
