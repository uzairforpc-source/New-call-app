import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  nameToT9,
  t9MatchScore,
  searchContactsT9,
  groupSmsThreads,
  extractOtpCode,
  calculateAudioSavings,
  ReplayWindow,
  PinRateLimiter,
  formatDuration,
  type Contact,
  type SmsMessage,
} from './dialerLogic.ts';

const SAMPLE_CONTACTS: Contact[] = [
  { id: '1', name: 'Abu', phone: '03001234567' },
  { id: '2', name: 'Ammi', phone: '03175551122' },
  { id: '3', name: 'Hamza Office', phone: '+923179998877' },
  { id: '4', name: 'Babar Clinic', phone: '03214445566' },
];

describe('T9 Keypad Search', () => {
  it('maps Abu to 228', () => {
    assert.equal(nameToT9('Abu'), '228');
  });

  it('matches 228 to Abu first', () => {
    const results = searchContactsT9('228', SAMPLE_CONTACTS);
    assert.ok(results.length >= 1);
    assert.equal(results[0].name, 'Abu');
  });

  it('matches 0317 prefix across both local 0317 and +92317 numbers', () => {
    const results = searchContactsT9('0317', SAMPLE_CONTACTS);
    const names = results.map((c) => c.name);
    assert.ok(names.includes('Ammi'));
    assert.ok(names.includes('Hamza Office'));
    assert.ok(!names.includes('Abu'));
  });

  it('ranks prefix match ahead of substring match', () => {
    const prefix = t9MatchScore('0317', 'Ammi', '03175551122');
    const sub = t9MatchScore('0317', 'Other', '03000317999');
    assert.ok(prefix !== null && sub !== null && prefix < sub);
  });
});

describe('SMS Threading & OTP Extraction', () => {
  it('extracts OTP code from bank/verification messages', () => {
    assert.equal(extractOtpCode('Your login OTP code is 482913. Do not share.', 'JazzCash'), '482913');
    assert.equal(extractOtpCode('See you at 1830 near the gate', 'Abu'), null);
  });

  it('hides inbound messages from blocked spam numbers', () => {
    const msgs: SmsMessage[] = [
      { id: 'm1', address: '03001234567', body: 'Salaam', direction: 'in', timestamp: 100, simSlot: 0, status: 'delivered', unread: true },
      { id: 'm2', address: '03459990000', body: 'Win free prize!', direction: 'in', timestamp: 200, simSlot: 1, status: 'delivered', unread: true },
    ];
    const threads = groupSmsThreads(msgs, ['03459990000']);
    assert.equal(threads.length, 1);
    assert.equal(threads[0].address, '03001234567');
  });

  it('does not create any thread for an empty/unsent message state', () => {
    const threads = groupSmsThreads([], []);
    assert.equal(threads.length, 0);
  });
});

describe('Audio Compression & Security Guards', () => {
  it('reports 74% packet reduction for IMA ADPCM 4:1', () => {
    const stats = calculateAudioSavings('adpcm');
    assert.equal(stats.rawFrameBytes, 640);
    assert.equal(stats.encodedFrameBytes, 164);
    assert.equal(stats.savingsPct, 74);
  });

  it('rejects duplicate and stale replayed UDP packets', () => {
    const rw = new ReplayWindow(4);
    assert.equal(rw.accept(10), true);
    assert.equal(rw.accept(10), false);
    assert.equal(rw.accept(9), true);
    assert.equal(rw.accept(15), true);
    assert.equal(rw.accept(10), false);
  });

  it('locks out repeated failed PIN attempts with exponential backoff', () => {
    const limiter = new PinRateLimiter();
    for (let i = 0; i < 4; i++) {
      limiter.recordFailure('192.168.1.5', 1000);
      assert.equal(limiter.isLockedOut('192.168.1.5', 1000), false);
    }
    limiter.recordFailure('192.168.1.5', 1000);
    assert.equal(limiter.isLockedOut('192.168.1.5', 2000), true);
    assert.equal(limiter.isLockedOut('192.168.1.5', 32000), false);
    limiter.recordSuccess('192.168.1.5');
    assert.equal(limiter.isLockedOut('192.168.1.5', 2000), false);
  });

  it('formats durations cleanly', () => {
    assert.equal(formatDuration(0), '00:00');
    assert.equal(formatDuration(125), '02:05');
  });
});
