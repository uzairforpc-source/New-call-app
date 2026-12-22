import { useMemo, useState } from 'react';
import {
  ChevronDown,
  Delete,
  Grid3X3,
  MessageSquare,
  Phone,
  Search,
} from 'lucide-react';
import { searchContactsT9, type Contact, type SimSlot } from '../lib/dialerLogic.ts';
import { playDtmfTone } from '../lib/dtmfAudio.ts';

interface KeypadTabProps {
  simSlots: SimSlot[];
  selectedSimSlot: number;
  onSelectSim: (slotIndex: number) => void;
  contacts: Contact[];
  onCall: (number: string, simSlot: number) => void;
  onMessage: (number: string) => void;
}

const KEYS: Array<{ digit: string; letters: string }> = [
  { digit: '1', letters: '' },
  { digit: '2', letters: 'ABC' },
  { digit: '3', letters: 'DEF' },
  { digit: '4', letters: 'GHI' },
  { digit: '5', letters: 'JKL' },
  { digit: '6', letters: 'MNO' },
  { digit: '7', letters: 'PQRS' },
  { digit: '8', letters: 'TUV' },
  { digit: '9', letters: 'WXYZ' },
  { digit: '*', letters: '' },
  { digit: '0', letters: '+' },
  { digit: '#', letters: '' },
];

export function KeypadTab({
  simSlots,
  selectedSimSlot,
  onSelectSim,
  contacts,
  onCall,
  onMessage,
}: KeypadTabProps) {
  const [digits, setDigits] = useState('');
  const [isExpanded, setIsExpanded] = useState(true);

  const matches = useMemo(() => searchContactsT9(digits, contacts), [digits, contacts]);
  const activeSim = simSlots.find((s) => s.slotIndex === selectedSimSlot) ?? simSlots[0];

  const handlePress = (key: string) => {
    playDtmfTone(key, 85);
    setDigits((prev) => prev + key);
  };

  const handleBackspace = () => {
    setDigits((prev) => prev.slice(0, -1));
  };

  const handleQuickCall = () => {
    const cleaned = digits.trim();
    if (!cleaned) return;
    onCall(cleaned, selectedSimSlot);
  };

  const handleQuickMessage = () => {
    const cleaned = digits.trim();
    if (!cleaned) return;
    onMessage(cleaned);
  };

  return (
    <div className="flex h-full flex-col bg-white">
      {/* Persistent SIM Selector Header */}
      <div className="border-b border-slate-100 px-4 pt-3 pb-2.5">
        <div className="flex items-center justify-between gap-2">
          <div className="inline-flex rounded-full bg-slate-100 p-0.5" role="group" aria-label="Select default SIM">
            {simSlots.map((sim) => {
              const selected = sim.slotIndex === selectedSimSlot;
              return (
                <button
                  key={sim.slotIndex}
                  type="button"
                  onClick={() => onSelectSim(sim.slotIndex)}
                  aria-pressed={selected}
                  className={`rounded-full px-3 py-1 text-xs font-semibold transition-all cursor-pointer ${
                    selected
                      ? sim.slotIndex === 0
                        ? 'bg-emerald-600 text-white shadow-sm'
                        : 'bg-blue-600 text-white shadow-sm'
                      : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  {sim.label} · {sim.carrier}
                </button>
              );
            })}
          </div>
          <span className="text-[11px] font-medium text-slate-400">Saved default</span>
        </div>
      </div>

      {/* Live T9 & Number Prefix Search Results */}
      <div className={`flex-1 overflow-y-auto px-3 ${isExpanded ? 'pt-1.5' : 'pt-2.5'}`}>
        {digits.trim() === '' ? (
          <div className="flex h-full flex-col items-center justify-center px-6 text-center text-slate-400">
            <Search className="mb-2 h-5 w-5 text-slate-300" />
            <p className="text-xs font-medium text-slate-500">
              Try typing <span className="font-semibold text-slate-800">228</span> for Abu or{' '}
              <span className="font-semibold text-slate-800">0317</span> for numbers starting with 0317
            </p>
          </div>
        ) : matches.length === 0 ? (
          <div className="flex flex-col items-center justify-center gap-3 py-6 text-center">
            <p className="text-xs text-slate-500">No contact matches “{digits}”</p>
            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={handleQuickMessage}
                className="inline-flex items-center gap-1.5 rounded-full bg-blue-50 px-3.5 py-1.5 text-xs font-semibold text-blue-700 hover:bg-blue-100 cursor-pointer"
              >
                <MessageSquare className="h-3.5 w-3.5" />
                Message {digits}
              </button>
              <button
                type="button"
                onClick={handleQuickCall}
                className="inline-flex items-center gap-1.5 rounded-full bg-emerald-50 px-3.5 py-1.5 text-xs font-semibold text-emerald-700 hover:bg-emerald-100 cursor-pointer"
              >
                <Phone className="h-3.5 w-3.5" />
                Call
              </button>
            </div>
          </div>
        ) : (
          <ul className="divide-y divide-slate-100" aria-label="Matching contacts">
            {matches.map((contact) => (
              <li key={contact.id} className="flex items-center justify-between gap-2 py-2 px-1">
                <button
                  type="button"
                  onClick={() => onCall(contact.phone, selectedSimSlot)}
                  className="min-w-0 flex-1 text-left cursor-pointer group"
                >
                  <div className="truncate text-sm font-semibold text-slate-900 group-hover:text-emerald-700">
                    {contact.name}
                  </div>
                  <div className="truncate text-xs tabular-nums text-slate-500">{contact.phone}</div>
                </button>
                <div className="flex shrink-0 items-center gap-1.5">
                  <button
                    type="button"
                    onClick={() => onMessage(contact.phone)}
                    aria-label={`Message ${contact.name}`}
                    className="flex h-8 w-8 items-center justify-center rounded-full bg-blue-50 text-blue-600 hover:bg-blue-100 cursor-pointer"
                  >
                    <MessageSquare className="h-4 w-4" />
                  </button>
                  <button
                    type="button"
                    onClick={() => onCall(contact.phone, selectedSimSlot)}
                    aria-label={`Call ${contact.name}`}
                    className="flex h-8 w-8 items-center justify-center rounded-full bg-emerald-50 text-emerald-600 hover:bg-emerald-100 cursor-pointer"
                  >
                    <Phone className="h-4 w-4" />
                  </button>
                </div>
              </li>
            ))}
          </ul>
        )}
      </div>

      {/* Typed Number Display Bar */}
      <div className="border-t border-slate-100 bg-slate-50/70 px-4 py-2">
        <div className="flex items-center justify-between gap-2 min-h-[40px]">
          {isExpanded && digits && <div className="h-9 w-9 shrink-0" aria-hidden="true" />}
          <input
            type="text"
            value={digits}
            onChange={(e) => setDigits(e.target.value)}
            placeholder="Dial or search name"
            aria-label="Phone number or T9 search"
            className={`min-w-0 flex-1 bg-transparent font-semibold tracking-wide text-slate-900 placeholder:text-base placeholder:font-medium placeholder:text-slate-400 focus:outline-none tabular-nums ${
              isExpanded ? 'text-center text-2xl' : 'text-left text-xl'
            }`}
          />
          {digits && (
            <button
              type="button"
              onClick={handleBackspace}
              aria-label="Delete digit"
              className="flex h-9 w-9 shrink-0 items-center justify-center rounded-full text-slate-500 hover:bg-slate-200/70 hover:text-slate-800 cursor-pointer"
            >
              <Delete className="h-5 w-5" />
            </button>
          )}
        </div>
        {!isExpanded && digits.trim() && (
          <div className="mt-1.5 flex items-center justify-end gap-2">
            <button
              type="button"
              onClick={handleQuickMessage}
              className="inline-flex items-center gap-1 rounded-full bg-blue-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-blue-700 cursor-pointer"
            >
              <MessageSquare className="h-3.5 w-3.5" />
              Message
            </button>
            <button
              type="button"
              onClick={handleQuickCall}
              className="inline-flex items-center gap-1 rounded-full bg-emerald-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-emerald-700 cursor-pointer"
            >
              <Phone className="h-3.5 w-3.5" />
              Call ({activeSim.label})
            </button>
          </div>
        )}
      </div>

      {/* Expandable Number Pad Grid */}
      {isExpanded && (
        <div className="px-8 pt-2.5 pb-1.5">
          <div className="grid grid-cols-3 gap-x-4 gap-y-2.5">
            {KEYS.map((item) => (
              <button
                key={item.digit}
                type="button"
                onClick={() => handlePress(item.digit)}
                className="mx-auto flex h-[62px] w-[62px] flex-col items-center justify-center rounded-full bg-slate-100 text-slate-900 transition-colors active:bg-slate-300 hover:bg-slate-200/80 cursor-pointer select-none"
              >
                <span className="text-[24px] font-normal leading-none">{item.digit}</span>
                {item.letters ? (
                  <span className="mt-0.5 text-[9px] font-bold tracking-[0.14em] text-slate-500">
                    {item.letters}
                  </span>
                ) : (
                  <span className="mt-0.5 h-[10px]" />
                )}
              </button>
            ))}
          </div>
        </div>
      )}

      {/* Bottom Action Row: Message | Call | Expand-Collapse Keypad */}
      <div className="flex items-center justify-center gap-7 px-6 pt-2 pb-3.5">
        <button
          type="button"
          onClick={handleQuickMessage}
          disabled={!digits.trim()}
          aria-label="Message entered number"
          className="flex h-12 w-12 items-center justify-center rounded-full bg-blue-50 text-blue-600 transition hover:bg-blue-100 disabled:opacity-35 disabled:cursor-not-allowed cursor-pointer"
        >
          <MessageSquare className="h-5 w-5" />
        </button>

        <button
          type="button"
          onClick={handleQuickCall}
          aria-label={`Call with ${activeSim.label}`}
          className={`flex h-[60px] w-[60px] items-center justify-center rounded-full text-white shadow-md transition active:scale-95 cursor-pointer ${
            selectedSimSlot === 0
              ? 'bg-emerald-500 hover:bg-emerald-600'
              : 'bg-blue-600 hover:bg-blue-700'
          }`}
        >
          <Phone className="h-6 w-6 fill-current" />
        </button>

        <button
          type="button"
          onClick={() => setIsExpanded((prev) => !prev)}
          aria-label={isExpanded ? 'Collapse keypad' : 'Expand keypad'}
          title={isExpanded ? 'Collapse keypad' : 'Expand keypad'}
          className="flex h-12 w-12 items-center justify-center rounded-full bg-slate-100 text-slate-700 transition hover:bg-slate-200 cursor-pointer"
        >
          {isExpanded ? <ChevronDown className="h-5 w-5" /> : <Grid3X3 className="h-5 w-5" />}
        </button>
      </div>
    </div>
  );
}
