import { useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowLeft,
  ArrowUp,
  Check,
  CheckCheck,
  ChevronDown,
  Phone,
  ShieldBan,
  ShieldCheck,
  Trash2,
} from 'lucide-react';
import { phoneMatchKey, type Contact, type SimSlot, type SmsMessage } from '../lib/dialerLogic.ts';

interface ThreadViewProps {
  /** "__NEW__" means an empty new-message interface until the user sends. */
  initialAddress: string;
  simSlots: SimSlot[];
  defaultSimSlot: number;
  contacts: Contact[];
  messages: SmsMessage[];
  blockedNumbers: string[];
  onBack: () => void;
  onSend: (address: string, body: string, simSlot: number) => void;
  onDeleteMessage: (id: string) => void;
  onToggleBlock: (address: string) => void;
  onCall: (address: string, simSlot: number) => void;
}

export function ThreadView({
  initialAddress,
  simSlots,
  defaultSimSlot,
  contacts,
  messages,
  blockedNumbers,
  onBack,
  onSend,
  onDeleteMessage,
  onToggleBlock,
  onCall,
}: ThreadViewProps) {
  const [resolvedAddress, setResolvedAddress] = useState<string | null>(
    initialAddress === '__NEW__' ? null : initialAddress
  );
  const [recipientInput, setRecipientInput] = useState('');
  const [draft, setDraft] = useState('');
  const [simSlot, setSimSlot] = useState(defaultSimSlot);
  const [showSimMenu, setShowSimMenu] = useState(false);
  const endRef = useRef<HTMLDivElement>(null);

  const isNewDraft = initialAddress === '__NEW__' && resolvedAddress === null;
  const activeAddress = (resolvedAddress ?? recipientInput).trim();
  const activeKey = phoneMatchKey(activeAddress) || activeAddress.toLowerCase();

  useEffect(() => {
    setSimSlot(defaultSimSlot);
  }, [defaultSimSlot, initialAddress]);

  const contactName = useMemo(() => {
    if (!activeAddress) return null;
    const match = contacts.find((c) => {
      const cKey = phoneMatchKey(c.phone);
      return activeKey && cKey ? cKey === activeKey : c.phone === activeAddress;
    });
    return match?.name ?? null;
  }, [activeAddress, activeKey, contacts]);

  const threadMessages = useMemo(() => {
    if (isNewDraft || !activeAddress) return [];
    return messages
      .filter((m) => (phoneMatchKey(m.address) || m.address.toLowerCase()) === activeKey)
      .sort((a, b) => a.timestamp - b.timestamp);
  }, [isNewDraft, activeAddress, activeKey, messages]);

  useEffect(() => {
    endRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [threadMessages.length]);

  const suggestions = useMemo(() => {
    if (!isNewDraft) return [];
    const q = recipientInput.trim().toLowerCase();
    if (!q) return contacts.slice(0, 5);
    return contacts
      .filter((c) => c.name.toLowerCase().includes(q) || c.phone.includes(q))
      .slice(0, 5);
  }, [isNewDraft, recipientInput, contacts]);

  const isBlocked = useMemo(() => {
    if (!activeAddress) return false;
    return blockedNumbers.some((b) => (phoneMatchKey(b) || b.toLowerCase()) === activeKey);
  }, [blockedNumbers, activeAddress, activeKey]);

  const selectedSim = simSlots.find((s) => s.slotIndex === simSlot) ?? simSlots[0];
  const canSend = activeAddress.length > 0 && draft.trim().length > 0;

  const handleSend = () => {
    if (!canSend) return;
    const target = activeAddress;
    const body = draft.trim();
    if (isNewDraft) {
      setResolvedAddress(target);
    }
    onSend(target, body, simSlot);
    setDraft('');
    setShowSimMenu(false);
  };

  return (
    <div className="flex h-full flex-col bg-white">
      {/* Header */}
      <div className="flex items-center justify-between gap-2 border-b border-slate-100 px-3 py-2.5">
        <div className="flex min-w-0 items-center gap-2">
          <button
            type="button"
            onClick={onBack}
            aria-label="Back to messages"
            className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full text-blue-600 hover:bg-blue-50 cursor-pointer"
          >
            <ArrowLeft className="h-5 w-5" />
          </button>
          <div className="min-w-0">
            <div className="truncate text-sm font-bold text-slate-900">
              {isNewDraft ? 'New Message' : contactName ?? activeAddress}
            </div>
            {!isNewDraft && contactName && (
              <div className="truncate text-[11px] tabular-nums text-slate-500">{activeAddress}</div>
            )}
          </div>
        </div>

        {!isNewDraft && (
          <div className="flex shrink-0 items-center gap-1">
            <button
              type="button"
              onClick={() => onToggleBlock(activeAddress)}
              aria-label={isBlocked ? 'Unblock sender' : 'Block spam sender'}
              title={isBlocked ? 'Unblock sender' : 'Block spam sender'}
              className={`flex h-8 w-8 items-center justify-center rounded-full cursor-pointer ${
                isBlocked
                  ? 'bg-rose-50 text-rose-600 hover:bg-rose-100'
                  : 'text-slate-500 hover:bg-slate-100'
              }`}
            >
              {isBlocked ? <ShieldCheck className="h-4 w-4" /> : <ShieldBan className="h-4 w-4" />}
            </button>
            <button
              type="button"
              onClick={() => onCall(activeAddress, simSlot)}
              aria-label={`Call ${contactName ?? activeAddress}`}
              className="flex h-8 w-8 items-center justify-center rounded-full bg-emerald-50 text-emerald-600 hover:bg-emerald-100 cursor-pointer"
            >
              <Phone className="h-4 w-4" />
            </button>
          </div>
        )}
      </div>

      {/* Recipient Bar (only while empty new message hasn't been sent yet) */}
      {isNewDraft && (
        <div className="border-b border-slate-100 bg-slate-50/80 px-4 py-2">
          <div className="flex items-center gap-2">
            <span className="text-xs font-semibold text-slate-500">To:</span>
            <input
              type="text"
              value={recipientInput}
              onChange={(e) => setRecipientInput(e.target.value)}
              placeholder="Name or phone number"
              aria-label="Recipient phone number or name"
              className="min-w-0 flex-1 bg-transparent text-sm text-slate-900 placeholder:text-slate-400 focus:outline-none"
            />
          </div>
          {suggestions.length > 0 && (
            <div className="mt-2 flex gap-1.5 overflow-x-auto pb-0.5">
              {suggestions.map((c) => (
                <button
                  key={c.id}
                  type="button"
                  onClick={() => setRecipientInput(c.phone)}
                  className="shrink-0 rounded-full border border-slate-200 bg-white px-2.5 py-1 text-xs font-medium text-slate-700 hover:border-blue-300 hover:bg-blue-50 hover:text-blue-700 cursor-pointer"
                >
                  {c.name}
                </button>
              ))}
            </div>
          )}
        </div>
      )}

      {/* Message Bubbles Area (empty until user sends first message) */}
      <div className="flex-1 overflow-y-auto px-3.5 py-3 space-y-2.5">
        {threadMessages.length === 0 ? (
          <div className="flex h-full flex-col items-center justify-center px-6 text-center text-slate-400">
            <p className="text-xs font-medium text-slate-500">
              {isNewDraft
                ? 'Nothing is created until you press Send.'
                : 'No messages in this conversation yet.'}
            </p>
          </div>
        ) : (
          threadMessages.map((msg) => {
            const isOut = msg.direction === 'out';
            return (
              <div
                key={msg.id}
                className={`group flex items-end gap-1.5 ${isOut ? 'justify-end' : 'justify-start'}`}
              >
                {isOut && (
                  <button
                    type="button"
                    onClick={() => onDeleteMessage(msg.id)}
                    aria-label="Delete message"
                    className="mb-4 rounded-full p-1 text-slate-300 opacity-0 transition hover:bg-rose-50 hover:text-rose-600 group-hover:opacity-100 focus:opacity-100 cursor-pointer"
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                  </button>
                )}
                <div className={`max-w-[78%] flex flex-col ${isOut ? 'items-end' : 'items-start'}`}>
                  <div
                    className={`rounded-2xl px-3.5 py-2 text-[13px] leading-snug ${
                      isOut
                        ? 'rounded-br-sm bg-blue-600 text-white'
                        : 'rounded-bl-sm bg-slate-100 text-slate-900'
                    }`}
                  >
                    {msg.body}
                  </div>
                  <div className="mt-1 flex items-center gap-1 px-1 text-[10px] text-slate-400">
                    <span>SIM {msg.simSlot + 1}</span>
                    {isOut && (
                      <>
                        <span>·</span>
                        <span className="inline-flex items-center gap-0.5">
                          {msg.status === 'delivered' ? (
                            <>
                              <CheckCheck className="h-3 w-3 text-blue-500" />
                              Delivered
                            </>
                          ) : msg.status === 'sent' ? (
                            <>
                              <Check className="h-3 w-3" />
                              Sent
                            </>
                          ) : msg.status === 'failed' ? (
                            <span className="text-rose-500 font-semibold">Failed</span>
                          ) : (
                            'Sending…'
                          )}
                        </span>
                      </>
                    )}
                  </div>
                </div>
                {!isOut && (
                  <button
                    type="button"
                    onClick={() => onDeleteMessage(msg.id)}
                    aria-label="Delete message"
                    className="mb-4 rounded-full p-1 text-slate-300 opacity-0 transition hover:bg-rose-50 hover:text-rose-600 group-hover:opacity-100 focus:opacity-100 cursor-pointer"
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                  </button>
                )}
              </div>
            );
          })
        )}
        <div ref={endRef} />
      </div>

      {/* Composer with SIM Selector on the LEFT side of the message box */}
      <div className="relative border-t border-slate-100 bg-white px-3 py-2.5">
        {showSimMenu && (
          <div
            className="absolute bottom-14 left-3 z-20 w-44 rounded-2xl border border-slate-200 bg-white p-1.5 shadow-xl"
            role="menu"
            aria-label="Choose sending SIM"
          >
            <div className="px-2.5 py-1 text-[10px] font-semibold uppercase tracking-wide text-slate-400">
              Send from
            </div>
            {simSlots.map((sim) => (
              <button
                key={sim.slotIndex}
                type="button"
                role="menuitem"
                onClick={() => {
                  setSimSlot(sim.slotIndex);
                  setShowSimMenu(false);
                }}
                className={`flex w-full items-center justify-between rounded-xl px-2.5 py-2 text-left text-xs font-semibold cursor-pointer ${
                  sim.slotIndex === simSlot
                    ? 'bg-blue-50 text-blue-700'
                    : 'text-slate-700 hover:bg-slate-50'
                }`}
              >
                <span>
                  {sim.label} · {sim.carrier}
                </span>
                {sim.slotIndex === simSlot && <Check className="h-3.5 w-3.5" />}
              </button>
            ))}
          </div>
        )}

        <div className="flex items-end gap-2">
          {/* LEFT-side SIM selector button */}
          <button
            type="button"
            onClick={() => setShowSimMenu((prev) => !prev)}
            aria-label={`Sending SIM: ${selectedSim.label}. Tap to change`}
            title="Switch sending SIM"
            className={`flex h-9 shrink-0 items-center gap-0.5 rounded-full px-2.5 text-xs font-bold transition cursor-pointer ${
              simSlot === 0
                ? 'bg-emerald-100 text-emerald-800 hover:bg-emerald-200'
                : 'bg-blue-100 text-blue-800 hover:bg-blue-200'
            }`}
          >
            <span>S{simSlot + 1}</span>
            <ChevronDown className="h-3.5 w-3.5" />
          </button>

          {/* Message input box */}
          <input
            type="text"
            value={draft}
            onChange={(e) => setDraft(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && canSend) {
                e.preventDefault();
                handleSend();
              }
            }}
            placeholder={`Text via ${selectedSim.label} (${selectedSim.carrier})`}
            aria-label="Message text"
            className="min-w-0 flex-1 rounded-full border border-slate-200 bg-slate-50 px-3.5 py-2 text-[13px] text-slate-900 placeholder:text-slate-400 focus:border-blue-400 focus:bg-white focus:outline-none"
          />

          {/* Send button */}
          <button
            type="button"
            onClick={handleSend}
            disabled={!canSend}
            aria-label="Send message"
            className="flex h-9 w-9 shrink-0 items-center justify-center rounded-full bg-blue-600 text-white transition hover:bg-blue-700 disabled:bg-slate-200 disabled:text-slate-400 disabled:cursor-not-allowed cursor-pointer"
          >
            <ArrowUp className="h-4 w-4 stroke-[2.5]" />
          </button>
        </div>
      </div>
    </div>
  );
}
