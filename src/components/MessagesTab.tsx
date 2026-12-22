import { useMemo, useState } from 'react';
import {
  Check,
  CheckCheck,
  Copy,
  Lock,
  Search,
  SquarePen,
} from 'lucide-react';
import {
  extractOtpCode,
  groupSmsThreads,
  phoneMatchKey,
  type Contact,
  type SmsMessage,
} from '../lib/dialerLogic.ts';

interface MessagesTabProps {
  messages: SmsMessage[];
  contacts: Contact[];
  blockedNumbers: string[];
  onOpenThread: (address: string) => void;
  onStartNewMessage: () => void;
}

function formatTime(ts: number): string {
  const diffMin = Math.floor((Date.now() - ts) / 60_000);
  if (diffMin < 1) return 'Now';
  if (diffMin < 60) return `${diffMin}m`;
  const hours = Math.floor(diffMin / 60);
  if (hours < 24) return `${hours}h`;
  return `${Math.floor(hours / 24)}d`;
}

export function MessagesTab({
  messages,
  contacts,
  blockedNumbers,
  onOpenThread,
  onStartNewMessage,
}: MessagesTabProps) {
  const [searchText, setSearchText] = useState('');
  const [showOtpOnly, setShowOtpOnly] = useState(false);
  const [copiedCode, setCopiedCode] = useState<string | null>(null);

  const contactNameFor = (address: string): string | null => {
    const key = phoneMatchKey(address);
    const match = contacts.find((c) => {
      const cKey = phoneMatchKey(c.phone);
      return key && cKey ? cKey === key : c.phone === address;
    });
    return match ? match.name : null;
  };

  const threads = useMemo(
    () => groupSmsThreads(messages, blockedNumbers),
    [messages, blockedNumbers]
  );

  const latestOtp = useMemo(() => {
    const sorted = [...messages]
      .filter((m) => m.direction === 'in')
      .sort((a, b) => b.timestamp - a.timestamp);
    for (const msg of sorted) {
      const code = extractOtpCode(msg.body, msg.address);
      if (code) return { code, sender: msg.address, simSlot: msg.simSlot };
    }
    return null;
  }, [messages]);

  const filtered = useMemo(() => {
    const q = searchText.trim().toLowerCase();
    return threads.filter((thread) => {
      if (showOtpOnly) {
        const hasOtp = messages.some((m) => {
          const same = (phoneMatchKey(m.address) || m.address.toLowerCase()) === thread.id;
          return same && m.direction === 'in' && extractOtpCode(m.body, m.address) !== null;
        });
        if (!hasOtp) return false;
      }
      if (!q) return true;
      const name = (contactNameFor(thread.address) ?? '').toLowerCase();
      if (thread.address.toLowerCase().includes(q) || name.includes(q)) return true;
      return messages.some((m) => {
        const same = (phoneMatchKey(m.address) || m.address.toLowerCase()) === thread.id;
        return same && m.body.toLowerCase().includes(q);
      });
    });
  }, [threads, searchText, showOtpOnly, messages, contacts]);

  const handleCopyOtp = (code: string) => {
    navigator.clipboard?.writeText(code).catch(() => {});
    setCopiedCode(code);
    window.setTimeout(() => setCopiedCode((prev) => (prev === code ? null : prev)), 2000);
  };

  return (
    <div className="flex h-full flex-col bg-white">
      <div className="flex items-center justify-between px-4 pt-3 pb-2">
        <h2 className="text-[22px] font-bold tracking-tight text-slate-900">Messages</h2>
        <button
          type="button"
          onClick={onStartNewMessage}
          aria-label="New message"
          title="New message"
          className="flex h-9 w-9 items-center justify-center rounded-full bg-blue-50 text-blue-600 transition hover:bg-blue-100 cursor-pointer"
        >
          <SquarePen className="h-[18px] w-[18px]" />
        </button>
      </div>

      {/* Latest OTP quick banner */}
      {latestOtp && (
        <div className="mx-4 mb-2 flex items-center justify-between gap-2 rounded-2xl bg-indigo-50 px-3 py-2">
          <div className="flex min-w-0 items-center gap-2">
            <Lock className="h-4 w-4 shrink-0 text-indigo-600" />
            <div className="min-w-0">
              <div className="text-[10px] font-semibold uppercase tracking-wide text-indigo-600">
                OTP from {latestOtp.sender} · SIM {latestOtp.simSlot + 1}
              </div>
              <div className="text-sm font-bold tracking-widest text-slate-900 tabular-nums">
                {latestOtp.code}
              </div>
            </div>
          </div>
          <button
            type="button"
            onClick={() => handleCopyOtp(latestOtp.code)}
            className="inline-flex shrink-0 items-center gap-1 rounded-full bg-indigo-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-indigo-700 cursor-pointer"
          >
            {copiedCode === latestOtp.code ? <Check className="h-3.5 w-3.5" /> : <Copy className="h-3.5 w-3.5" />}
            {copiedCode === latestOtp.code ? 'Copied' : 'Copy'}
          </button>
        </div>
      )}

      {/* Search + All/OTP filter */}
      <div className="px-4 pb-2 space-y-2">
        <div className="flex items-center gap-2 rounded-xl bg-slate-100 px-3 py-1.5">
          <Search className="h-4 w-4 shrink-0 text-slate-400" />
          <input
            type="text"
            value={searchText}
            onChange={(e) => setSearchText(e.target.value)}
            placeholder="Search messages or contacts"
            aria-label="Search messages"
            className="w-full bg-transparent text-sm text-slate-900 placeholder:text-slate-400 focus:outline-none"
          />
        </div>
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => setShowOtpOnly(false)}
            className={`rounded-full px-3 py-1 text-xs font-semibold cursor-pointer ${
              !showOtpOnly ? 'bg-slate-900 text-white' : 'bg-slate-100 text-slate-600'
            }`}
          >
            All ({threads.length})
          </button>
          <button
            type="button"
            onClick={() => setShowOtpOnly(true)}
            className={`rounded-full px-3 py-1 text-xs font-semibold cursor-pointer ${
              showOtpOnly ? 'bg-indigo-600 text-white' : 'bg-slate-100 text-slate-600'
            }`}
          >
            OTP Only
          </button>
        </div>
      </div>

      {/* Thread List */}
      <div className="flex-1 overflow-y-auto px-2">
        {filtered.length === 0 ? (
          <div className="flex h-full flex-col items-center justify-center px-6 text-center text-slate-400">
            <p className="text-sm font-medium">No matching messages</p>
          </div>
        ) : (
          <ul className="divide-y divide-slate-100">
            {filtered.map((thread) => {
              const name = contactNameFor(thread.address);
              const display = name ?? thread.address;
              const initials = display
                .split(/\s+/)
                .slice(0, 2)
                .map((w) => w[0]?.toUpperCase() ?? '')
                .join('');
              return (
                <li key={thread.id}>
                  <button
                    type="button"
                    onClick={() => onOpenThread(thread.address)}
                    className="flex w-full items-center gap-3 rounded-xl px-2 py-2.5 text-left transition hover:bg-slate-50 cursor-pointer"
                  >
                    <div className="relative flex h-11 w-11 shrink-0 items-center justify-center rounded-full bg-slate-200 text-xs font-bold text-slate-700">
                      {initials || '#'}
                      {thread.unreadCount > 0 && (
                        <span className="absolute -left-1 top-1/2 h-2.5 w-2.5 -translate-y-1/2 rounded-full bg-blue-600" />
                      )}
                    </div>
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center justify-between gap-2">
                        <span className="truncate text-sm font-semibold text-slate-900">{display}</span>
                        <span className="shrink-0 text-[11px] text-slate-400">
                          {formatTime(thread.latest.timestamp)}
                        </span>
                      </div>
                      <div className="mt-0.5 flex items-center gap-1.5">
                        {thread.latest.direction === 'out' && (
                          <span className="shrink-0 text-blue-500">
                            {thread.latest.status === 'delivered' ? (
                              <CheckCheck className="h-3.5 w-3.5" />
                            ) : (
                              <Check className="h-3.5 w-3.5" />
                            )}
                          </span>
                        )}
                        <p className="truncate text-xs text-slate-500">{thread.latest.body}</p>
                      </div>
                      <div className="mt-1 flex items-center gap-1.5">
                        <span
                          className={`rounded-md px-1.5 py-0.5 text-[10px] font-semibold ${
                            thread.latest.simSlot === 0
                              ? 'bg-emerald-50 text-emerald-700'
                              : 'bg-blue-50 text-blue-700'
                          }`}
                        >
                          SIM {thread.latest.simSlot + 1}
                        </span>
                        {thread.hasFailed && (
                          <span className="rounded-md bg-rose-50 px-1.5 py-0.5 text-[10px] font-semibold text-rose-600">
                            Failed
                          </span>
                        )}
                      </div>
                    </div>
                  </button>
                </li>
              );
            })}
          </ul>
        )}
      </div>
    </div>
  );
}
