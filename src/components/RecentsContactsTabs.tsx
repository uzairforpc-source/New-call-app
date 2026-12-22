import { useState } from 'react';
import {
  MessageSquare,
  Phone,
  PhoneIncoming,
  PhoneMissed,
  PhoneOutgoing,
  Search,
} from 'lucide-react';
import { formatDuration, phoneMatchKey, type CallLogEntry, type Contact } from '../lib/dialerLogic.ts';

interface RecentsTabProps {
  logs: CallLogEntry[];
  contacts: Contact[];
  onCall: (number: string, simSlot: number) => void;
  onMessage: (number: string) => void;
}

export function RecentsTab({ logs, contacts, onCall, onMessage }: RecentsTabProps) {
  const nameFor = (num: string) => {
    const key = phoneMatchKey(num);
    return contacts.find((c) => phoneMatchKey(c.phone) === key)?.name ?? null;
  };

  return (
    <div className="flex h-full flex-col bg-white">
      <div className="px-4 pt-3 pb-2">
        <h2 className="text-[22px] font-bold tracking-tight text-slate-900">Recents</h2>
      </div>
      <div className="flex-1 overflow-y-auto px-3">
        <ul className="divide-y divide-slate-100">
          {logs.map((entry) => {
            const name = nameFor(entry.number);
            return (
              <li key={entry.id} className="flex items-center justify-between gap-2 py-2.5 px-1">
                <div className="flex min-w-0 items-center gap-3">
                  <span
                    className={`flex h-9 w-9 shrink-0 items-center justify-center rounded-full ${
                      entry.type === 'missed'
                        ? 'bg-rose-50 text-rose-600'
                        : entry.type === 'incoming'
                        ? 'bg-emerald-50 text-emerald-600'
                        : 'bg-blue-50 text-blue-600'
                    }`}
                  >
                    {entry.type === 'missed' ? (
                      <PhoneMissed className="h-4 w-4" />
                    ) : entry.type === 'incoming' ? (
                      <PhoneIncoming className="h-4 w-4" />
                    ) : (
                      <PhoneOutgoing className="h-4 w-4" />
                    )}
                  </span>
                  <div className="min-w-0">
                    <div
                      className={`truncate text-sm font-semibold ${
                        entry.type === 'missed' ? 'text-rose-600' : 'text-slate-900'
                      }`}
                    >
                      {name ?? entry.number}
                    </div>
                    <div className="truncate text-[11px] text-slate-500">
                      SIM {entry.simSlot + 1} · {entry.timestamp}
                      {entry.durationSec > 0 ? ` · ${formatDuration(entry.durationSec)}` : ''}
                    </div>
                  </div>
                </div>
                <div className="flex shrink-0 items-center gap-1.5">
                  <button
                    type="button"
                    onClick={() => onMessage(entry.number)}
                    aria-label={`Message ${name ?? entry.number}`}
                    className="flex h-8 w-8 items-center justify-center rounded-full bg-blue-50 text-blue-600 hover:bg-blue-100 cursor-pointer"
                  >
                    <MessageSquare className="h-4 w-4" />
                  </button>
                  <button
                    type="button"
                    onClick={() => onCall(entry.number, entry.simSlot)}
                    aria-label={`Call ${name ?? entry.number}`}
                    className="flex h-8 w-8 items-center justify-center rounded-full bg-emerald-50 text-emerald-600 hover:bg-emerald-100 cursor-pointer"
                  >
                    <Phone className="h-4 w-4" />
                  </button>
                </div>
              </li>
            );
          })}
        </ul>
      </div>
    </div>
  );
}

interface ContactsTabProps {
  contacts: Contact[];
  selectedSimSlot: number;
  onCall: (number: string, simSlot: number) => void;
  onMessage: (number: string) => void;
}

export function ContactsTab({ contacts, selectedSimSlot, onCall, onMessage }: ContactsTabProps) {
  const [query, setQuery] = useState('');
  const q = query.trim().toLowerCase();
  const filtered = contacts
    .filter((c) => !q || c.name.toLowerCase().includes(q) || c.phone.includes(q))
    .sort((a, b) => a.name.localeCompare(b.name));

  return (
    <div className="flex h-full flex-col bg-white">
      <div className="px-4 pt-3 pb-2 space-y-2">
        <h2 className="text-[22px] font-bold tracking-tight text-slate-900">Contacts</h2>
        <div className="flex items-center gap-2 rounded-xl bg-slate-100 px-3 py-1.5">
          <Search className="h-4 w-4 shrink-0 text-slate-400" />
          <input
            type="text"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="Search name or number"
            aria-label="Search contacts"
            className="w-full bg-transparent text-sm text-slate-900 placeholder:text-slate-400 focus:outline-none"
          />
        </div>
      </div>
      <div className="flex-1 overflow-y-auto px-3">
        <ul className="divide-y divide-slate-100">
          {filtered.map((contact) => (
            <li key={contact.id} className="flex items-center justify-between gap-2 py-2.5 px-1">
              <div className="min-w-0">
                <div className="truncate text-sm font-semibold text-slate-900">{contact.name}</div>
                <div className="truncate text-xs tabular-nums text-slate-500">{contact.phone}</div>
              </div>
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
      </div>
    </div>
  );
}
