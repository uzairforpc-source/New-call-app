import { useEffect, useState } from 'react';
import {
  ArrowLeftRight,
  Circle,
  Grid3X3,
  Mic,
  MicOff,
  Pause,
  PhoneCall,
  PhoneOff,
  Play,
  Square,
  Volume2,
} from 'lucide-react';
import { formatDuration } from '../lib/dialerLogic.ts';
import { playDtmfTone } from '../lib/dtmfAudio.ts';

interface InCallOverlayProps {
  number: string;
  contactName?: string;
  simSlot: number;
  codec: 'pcm' | 'adpcm';
  onHangUp: (durationSec: number, recordedDurationSec: number | null) => void;
}

const DTMF_KEYS = ['1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '0', '#'];

export function InCallOverlay({
  number,
  contactName,
  simSlot,
  codec,
  onHangUp,
}: InCallOverlayProps) {
  const [seconds, setSeconds] = useState(0);
  const [isMuted, setIsMuted] = useState(false);
  const [isSpeaker, setIsSpeaker] = useState(false);
  const [isOnHold, setIsOnHold] = useState(false);
  const [isRecording, setIsRecording] = useState(false);
  const [recordedSec, setRecordedSec] = useState(0);
  const [showKeypad, setShowKeypad] = useState(false);
  const [dtmfSent, setDtmfSent] = useState('');
  const [waitingCaller, setWaitingCaller] = useState<string | null>(null);
  const [activeCaller, setActiveCaller] = useState(contactName ?? number);

  useEffect(() => {
    const id = window.setInterval(() => {
      setSeconds((s) => s + 1);
      if (isRecording) {
        setRecordedSec((r) => r + 1);
      }
    }, 1000);
    return () => window.clearInterval(id);
  }, [isRecording]);

  const handleDtmf = (digit: string) => {
    playDtmfTone(digit, 140);
    setDtmfSent((prev) => (prev + digit).slice(-16));
  };

  const handleSwap = () => {
    if (!waitingCaller) return;
    const prev = activeCaller;
    setActiveCaller(waitingCaller);
    setWaitingCaller(prev);
    setIsOnHold(false);
  };

  return (
    <div className="flex h-full flex-col justify-between bg-gradient-to-b from-slate-900 via-slate-900 to-slate-950 px-5 py-6 text-white">
      {/* Top Call Info */}
      <div className="text-center">
        <div className="inline-flex items-center gap-1.5 rounded-full bg-white/10 px-3 py-1 text-[11px] font-semibold text-slate-200">
          <span>SIM {simSlot + 1}</span>
          <span>·</span>
          <span>{codec === 'adpcm' ? 'ADPCM 4:1' : 'PCM 16 kHz'}</span>
        </div>

        <h3 className="mt-5 text-2xl font-bold tracking-tight">{activeCaller}</h3>
        <p className="mt-1 text-sm tabular-nums text-slate-300">
          {isOnHold ? 'On Hold' : formatDuration(seconds)}
        </p>

        {isRecording && (
          <div className="mt-2 inline-flex items-center gap-1.5 rounded-full bg-rose-500/20 px-3 py-1 text-xs font-semibold text-rose-300">
            <Circle className="h-2.5 w-2.5 fill-rose-500 text-rose-500 animate-pulse" />
            Recording {formatDuration(recordedSec)}
          </div>
        )}

        {dtmfSent && showKeypad && (
          <div className="mt-2 text-lg font-semibold tracking-[0.25em] text-emerald-300 tabular-nums">
            {dtmfSent}
          </div>
        )}
      </div>

      {/* Call Waiting Banner */}
      {waitingCaller && (
        <div className="rounded-2xl border border-amber-400/30 bg-amber-500/15 px-3.5 py-2.5">
          <div className="flex items-center justify-between gap-2">
            <div className="flex items-center gap-2 min-w-0">
              <PhoneCall className="h-4 w-4 shrink-0 text-amber-300" />
              <div className="min-w-0">
                <div className="text-[10px] font-semibold uppercase tracking-wide text-amber-200">
                  Call Waiting
                </div>
                <div className="truncate text-sm font-semibold text-white">{waitingCaller}</div>
              </div>
            </div>
            <div className="flex shrink-0 items-center gap-1.5">
              <button
                type="button"
                onClick={handleSwap}
                className="inline-flex items-center gap-1 rounded-full bg-emerald-500 px-2.5 py-1 text-xs font-semibold text-white hover:bg-emerald-600 cursor-pointer"
              >
                <ArrowLeftRight className="h-3.5 w-3.5" />
                Swap
              </button>
              <button
                type="button"
                onClick={() => setWaitingCaller(null)}
                className="rounded-full bg-white/15 px-2.5 py-1 text-xs font-semibold text-white hover:bg-white/25 cursor-pointer"
              >
                Decline
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Middle: Either DTMF Keypad or Call Controls */}
      {showKeypad ? (
        <div className="my-2">
          <div className="grid grid-cols-3 gap-3 px-4">
            {DTMF_KEYS.map((key) => (
              <button
                key={key}
                type="button"
                onClick={() => handleDtmf(key)}
                className="flex h-14 items-center justify-center rounded-full bg-white/15 text-2xl font-medium text-white hover:bg-white/25 active:bg-white/35 cursor-pointer"
              >
                {key}
              </button>
            ))}
          </div>
          <button
            type="button"
            onClick={() => setShowKeypad(false)}
            className="mx-auto mt-3 block rounded-full bg-white/10 px-4 py-1.5 text-xs font-semibold text-slate-200 hover:bg-white/20 cursor-pointer"
          >
            Hide Keypad
          </button>
        </div>
      ) : (
        <div className="space-y-4">
          <div className="grid grid-cols-3 gap-y-5 gap-x-3 text-center">
            <button
              type="button"
              onClick={() => setIsMuted((v) => !v)}
              className="flex flex-col items-center gap-1.5 cursor-pointer"
            >
              <span
                className={`flex h-14 w-14 items-center justify-center rounded-full transition ${
                  isMuted ? 'bg-white text-slate-900' : 'bg-white/15 text-white hover:bg-white/25'
                }`}
              >
                {isMuted ? <MicOff className="h-6 w-6" /> : <Mic className="h-6 w-6" />}
              </span>
              <span className="text-[11px] font-medium text-slate-300">Mute</span>
            </button>

            <button
              type="button"
              onClick={() => setShowKeypad(true)}
              className="flex flex-col items-center gap-1.5 cursor-pointer"
            >
              <span className="flex h-14 w-14 items-center justify-center rounded-full bg-white/15 text-white hover:bg-white/25">
                <Grid3X3 className="h-6 w-6" />
              </span>
              <span className="text-[11px] font-medium text-slate-300">Keypad</span>
            </button>

            <button
              type="button"
              onClick={() => setIsSpeaker((v) => !v)}
              className="flex flex-col items-center gap-1.5 cursor-pointer"
            >
              <span
                className={`flex h-14 w-14 items-center justify-center rounded-full transition ${
                  isSpeaker ? 'bg-white text-slate-900' : 'bg-white/15 text-white hover:bg-white/25'
                }`}
              >
                <Volume2 className="h-6 w-6" />
              </span>
              <span className="text-[11px] font-medium text-slate-300">Speaker</span>
            </button>

            <button
              type="button"
              onClick={() => setIsOnHold((v) => !v)}
              className="flex flex-col items-center gap-1.5 cursor-pointer"
            >
              <span
                className={`flex h-14 w-14 items-center justify-center rounded-full transition ${
                  isOnHold ? 'bg-amber-400 text-slate-900' : 'bg-white/15 text-white hover:bg-white/25'
                }`}
              >
                {isOnHold ? <Play className="h-6 w-6" /> : <Pause className="h-6 w-6" />}
              </span>
              <span className="text-[11px] font-medium text-slate-300">
                {isOnHold ? 'Resume' : 'Hold'}
              </span>
            </button>

            <button
              type="button"
              onClick={() => setIsRecording((v) => !v)}
              className="flex flex-col items-center gap-1.5 cursor-pointer"
            >
              <span
                className={`flex h-14 w-14 items-center justify-center rounded-full transition ${
                  isRecording ? 'bg-rose-500 text-white' : 'bg-white/15 text-white hover:bg-white/25'
                }`}
              >
                {isRecording ? <Square className="h-5 w-5 fill-current" /> : <Circle className="h-6 w-6" />}
              </span>
              <span className="text-[11px] font-medium text-slate-300">
                {isRecording ? 'Stop Rec' : 'Record'}
              </span>
            </button>

            <button
              type="button"
              onClick={() => setWaitingCaller(waitingCaller ? null : 'Ammi (SIM 2)')}
              className="flex flex-col items-center gap-1.5 cursor-pointer"
            >
              <span className="flex h-14 w-14 items-center justify-center rounded-full bg-white/15 text-white hover:bg-white/25">
                <PhoneCall className="h-6 w-6" />
              </span>
              <span className="text-[11px] font-medium text-slate-300">2nd Call</span>
            </button>
          </div>
        </div>
      )}

      {/* Hang Up Button */}
      <div className="flex justify-center pt-2">
        <button
          type="button"
          onClick={() => onHangUp(seconds, recordedSec > 0 ? recordedSec : null)}
          aria-label="End call"
          className="flex h-16 w-16 items-center justify-center rounded-full bg-rose-600 text-white shadow-lg transition hover:bg-rose-700 active:scale-95 cursor-pointer"
        >
          <PhoneOff className="h-7 w-7" />
        </button>
      </div>
    </div>
  );
}
