import { useState } from 'react';
import {
  Mic,
  Shield,
  ShieldBan,
  Trash2,
  Wifi,
} from 'lucide-react';
import {
  calculateAudioSavings,
  formatBytes,
  formatDuration,
  type CallRecording,
} from '../lib/dialerLogic.ts';

interface SettingsTabProps {
  codec: 'pcm' | 'adpcm';
  onChangeCodec: (codec: 'pcm' | 'adpcm') => void;
  recordings: CallRecording[];
  onDeleteRecording: (id: string) => void;
  blockedNumbers: string[];
  onAddBlocked: (num: string) => void;
  onUnblock: (num: string) => void;
}

export function SettingsTab({
  codec,
  onChangeCodec,
  recordings,
  onDeleteRecording,
  blockedNumbers,
  onAddBlocked,
  onUnblock,
}: SettingsTabProps) {
  const [newBlock, setNewBlock] = useState('');
  const savings = calculateAudioSavings(codec);

  const handleBlockSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = newBlock.trim();
    if (!trimmed) return;
    onAddBlocked(trimmed);
    setNewBlock('');
  };

  return (
    <div className="flex h-full flex-col bg-slate-50">
      <div className="bg-white px-4 pt-3 pb-2.5 border-b border-slate-100">
        <h2 className="text-[22px] font-bold tracking-tight text-slate-900">Settings</h2>
      </div>

      <div className="flex-1 overflow-y-auto px-3.5 py-3 space-y-4">
        {/* Audio Compression */}
        <section className="rounded-2xl bg-white p-3.5 shadow-sm ring-1 ring-slate-100">
          <div className="flex items-center gap-2 text-xs font-bold uppercase tracking-wide text-slate-500">
            <Wifi className="h-3.5 w-3.5 text-emerald-600" />
            Call Audio Quality
          </div>
          <div className="mt-2.5 grid grid-cols-2 gap-2">
            <button
              type="button"
              onClick={() => onChangeCodec('adpcm')}
              className={`rounded-xl px-3 py-2 text-left text-xs font-semibold transition cursor-pointer ${
                codec === 'adpcm'
                  ? 'bg-emerald-600 text-white'
                  : 'bg-slate-100 text-slate-700 hover:bg-slate-200'
              }`}
            >
              <div>Compressed (4:1)</div>
              <div className={`text-[10px] font-normal ${codec === 'adpcm' ? 'text-emerald-100' : 'text-slate-500'}`}>
                Best for weak Wi-Fi
              </div>
            </button>
            <button
              type="button"
              onClick={() => onChangeCodec('pcm')}
              className={`rounded-xl px-3 py-2 text-left text-xs font-semibold transition cursor-pointer ${
                codec === 'pcm'
                  ? 'bg-slate-900 text-white'
                  : 'bg-slate-100 text-slate-700 hover:bg-slate-200'
              }`}
            >
              <div>Uncompressed</div>
              <div className={`text-[10px] font-normal ${codec === 'pcm' ? 'text-slate-300' : 'text-slate-500'}`}>
                Full PCM 16 kHz
              </div>
            </button>
          </div>
          <p className="mt-2 text-[11px] text-slate-500">
            {savings.encodedFrameBytes} B per 20ms · {savings.kbps} kbps
            {savings.savingsPct > 0 ? ` (${savings.savingsPct}% less data)` : ''}
          </p>
        </section>

        {/* Call Recordings */}
        <section className="rounded-2xl bg-white p-3.5 shadow-sm ring-1 ring-slate-100">
          <div className="flex items-center justify-between">
            <div className="flex items-center gap-2 text-xs font-bold uppercase tracking-wide text-slate-500">
              <Mic className="h-3.5 w-3.5 text-rose-500" />
              Call Recordings ({recordings.length})
            </div>
          </div>
          {recordings.length === 0 ? (
            <p className="mt-2 text-xs text-slate-400">No saved recordings yet.</p>
          ) : (
            <ul className="mt-2 divide-y divide-slate-100">
              {recordings.map((rec) => (
                <li key={rec.id} className="flex items-center justify-between gap-2 py-2">
                  <div className="min-w-0">
                    <div className="truncate text-xs font-semibold text-slate-900">
                      {rec.contactName ?? rec.number}
                    </div>
                    <div className="text-[11px] text-slate-500 tabular-nums">
                      SIM {rec.simSlot + 1} · {formatDuration(rec.durationSec)} · {formatBytes(rec.sizeBytes)}
                    </div>
                  </div>
                  <button
                    type="button"
                    onClick={() => onDeleteRecording(rec.id)}
                    aria-label={`Delete recording for ${rec.contactName ?? rec.number}`}
                    className="rounded-full p-1.5 text-slate-400 hover:bg-rose-50 hover:text-rose-600 cursor-pointer"
                  >
                    <Trash2 className="h-4 w-4" />
                  </button>
                </li>
              ))}
            </ul>
          )}
        </section>

        {/* Blocked Spam Numbers */}
        <section className="rounded-2xl bg-white p-3.5 shadow-sm ring-1 ring-slate-100">
          <div className="flex items-center gap-2 text-xs font-bold uppercase tracking-wide text-slate-500">
            <ShieldBan className="h-3.5 w-3.5 text-amber-600" />
            Blocked Spam ({blockedNumbers.length})
          </div>
          <form onSubmit={handleBlockSubmit} className="mt-2 flex gap-2">
            <input
              type="text"
              value={newBlock}
              onChange={(e) => setNewBlock(e.target.value)}
              placeholder="Add number to block"
              aria-label="Number to block"
              className="min-w-0 flex-1 rounded-lg bg-slate-100 px-2.5 py-1.5 text-xs text-slate-900 placeholder:text-slate-400 focus:outline-none focus:ring-2 focus:ring-amber-400"
            />
            <button
              type="submit"
              className="rounded-lg bg-slate-900 px-3 py-1.5 text-xs font-semibold text-white hover:bg-slate-800 cursor-pointer"
            >
              Block
            </button>
          </form>
          {blockedNumbers.length > 0 && (
            <ul className="mt-2 divide-y divide-slate-100">
              {blockedNumbers.map((num) => (
                <li key={num} className="flex items-center justify-between py-1.5 text-xs">
                  <span className="tabular-nums text-slate-700">{num}</span>
                  <button
                    type="button"
                    onClick={() => onUnblock(num)}
                    className="font-semibold text-blue-600 hover:text-blue-700 cursor-pointer"
                  >
                    Unblock
                  </button>
                </li>
              ))}
            </ul>
          )}
        </section>

        {/* Security & About */}
        <section className="rounded-2xl bg-white p-3.5 shadow-sm ring-1 ring-slate-100 space-y-2 text-xs">
          <div className="flex items-center gap-2 font-bold uppercase tracking-wide text-slate-500">
            <Shield className="h-3.5 w-3.5 text-blue-600" />
            Privacy &amp; Safety
          </div>
          <div className="flex justify-between py-0.5">
            <span className="text-slate-500">App Version</span>
            <span className="font-semibold text-slate-900">2.0.3</span>
          </div>
          <div className="flex justify-between py-0.5">
            <span className="text-slate-500">Voice Protection</span>
            <span className="font-semibold text-emerald-700">Encrypted Only</span>
          </div>
          <div className="flex justify-between py-0.5">
            <span className="text-slate-500">PIN Guessing Guard</span>
            <span className="font-semibold text-emerald-700">Auto Lockout</span>
          </div>
          <div className="flex justify-between py-0.5">
            <span className="text-slate-500">Replay Protection</span>
            <span className="font-semibold text-emerald-700">Active</span>
          </div>
        </section>
      </div>
    </div>
  );
}
