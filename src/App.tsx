import { useEffect, useState } from 'react';
import {
  ChevronUp,
  Clock,
  Grid3X3,
  MessageSquare,
  Settings,
  UserRound,
  Wifi,
} from 'lucide-react';
import { KeypadTab } from './components/KeypadTab.tsx';
import { MessagesTab } from './components/MessagesTab.tsx';
import { ThreadView } from './components/ThreadView.tsx';
import { InCallOverlay } from './components/InCallOverlay.tsx';
import { ContactsTab, RecentsTab } from './components/RecentsContactsTabs.tsx';
import { SettingsTab } from './components/SettingsTab.tsx';
import {
  groupSmsThreads,
  phoneMatchKey,
  type CallLogEntry,
  type CallRecording,
  type SmsMessage,
} from './lib/dialerLogic.ts';
import {
  INITIAL_CALL_LOGS,
  INITIAL_CONTACTS,
  INITIAL_RECORDINGS,
  INITIAL_SMS,
  SIM_SLOTS,
} from './lib/sampleData.ts';

type TabKey = 'keypad' | 'recents' | 'contacts' | 'messages' | 'settings';

const STORAGE_SIM_KEY = 'simple_call_selected_sim';
const STORAGE_BLOCKED_KEY = 'simple_call_blocked_numbers';
const STORAGE_CODEC_KEY = 'simple_call_audio_codec';

function loadSavedSim(): number {
  try {
    const raw = window.localStorage.getItem(STORAGE_SIM_KEY);
    if (raw === '1') return 1;
  } catch {
    // ignore storage errors
  }
  return 0;
}

function loadSavedBlocked(): string[] {
  try {
    const raw = window.localStorage.getItem(STORAGE_BLOCKED_KEY);
    if (raw) {
      const parsed = JSON.parse(raw);
      if (Array.isArray(parsed)) return parsed.filter((x): x is string => typeof x === 'string');
    }
  } catch {
    // ignore storage errors
  }
  return [];
}

function loadSavedCodec(): 'pcm' | 'adpcm' {
  try {
    return window.localStorage.getItem(STORAGE_CODEC_KEY) === 'pcm' ? 'pcm' : 'adpcm';
  } catch {
    return 'adpcm';
  }
}

export default function App() {
  const [tab, setTab] = useState<TabKey>('keypad');
  const [selectedSimSlot, setSelectedSimSlot] = useState<number>(loadSavedSim);
  const [messages, setMessages] = useState<SmsMessage[]>(INITIAL_SMS);
  const [callLogs, setCallLogs] = useState<CallLogEntry[]>(INITIAL_CALL_LOGS);
  const [recordings, setRecordings] = useState<CallRecording[]>(INITIAL_RECORDINGS);
  const [blockedNumbers, setBlockedNumbers] = useState<string[]>(loadSavedBlocked);
  const [codec, setCodec] = useState<'pcm' | 'adpcm'>(loadSavedCodec);
  const [openThreadAddress, setOpenThreadAddress] = useState<string | null>(null);
  const [isKeypadExpanded, setIsKeypadExpanded] = useState<boolean>(true);
  const [activeCall, setActiveCall] = useState<{ number: string; simSlot: number } | null>(null);

  useEffect(() => {
    try {
      window.localStorage.setItem(STORAGE_SIM_KEY, String(selectedSimSlot));
    } catch {
      // ignore
    }
  }, [selectedSimSlot]);

  useEffect(() => {
    try {
      window.localStorage.setItem(STORAGE_BLOCKED_KEY, JSON.stringify(blockedNumbers));
    } catch {
      // ignore
    }
  }, [blockedNumbers]);

  useEffect(() => {
    try {
      window.localStorage.setItem(STORAGE_CODEC_KEY, codec);
    } catch {
      // ignore
    }
  }, [codec]);

  const contactNameFor = (number: string): string | undefined => {
    const key = phoneMatchKey(number);
    return INITIAL_CONTACTS.find((c) => {
      const cKey = phoneMatchKey(c.phone);
      return key && cKey ? cKey === key : c.phone === number;
    })?.name;
  };

  const handleOpenThread = (address: string) => {
    if (address !== '__NEW__') {
      const key = phoneMatchKey(address) || address.toLowerCase();
      setMessages((prev) =>
        prev.map((m) =>
          (phoneMatchKey(m.address) || m.address.toLowerCase()) === key && m.unread
            ? { ...m, unread: false }
            : m
        )
      );
    }
    setTab('messages');
    setOpenThreadAddress(address);
  };

  const handleMessageNumber = (number: string) => {
    const cleaned = number.trim();
    if (!cleaned) return;
    const key = phoneMatchKey(cleaned) || cleaned.toLowerCase();
    const exists = messages.some(
      (m) => (phoneMatchKey(m.address) || m.address.toLowerCase()) === key
    );
    if (exists) {
      handleOpenThread(cleaned);
    } else {
      setTab('messages');
      setOpenThreadAddress(cleaned);
    }
  };

  const handleSendSms = (address: string, body: string, simSlot: number) => {
    const id = `out-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
    const newMsg: SmsMessage = {
      id,
      address,
      body,
      direction: 'out',
      timestamp: Date.now(),
      simSlot,
      status: 'sending',
    };
    setMessages((prev) => [...prev, newMsg]);

    window.setTimeout(() => {
      setMessages((prev) => prev.map((m) => (m.id === id ? { ...m, status: 'sent' } : m)));
    }, 550);

    window.setTimeout(() => {
      setMessages((prev) => prev.map((m) => (m.id === id ? { ...m, status: 'delivered' } : m)));
    }, 1350);
  };

  const handleDeleteSms = (id: string) => {
    setMessages((prev) => prev.filter((m) => m.id !== id));
  };

  const handleToggleBlock = (address: string) => {
    const key = phoneMatchKey(address) || address.toLowerCase();
    setBlockedNumbers((prev) => {
      const found = prev.some((b) => (phoneMatchKey(b) || b.toLowerCase()) === key);
      if (found) {
        return prev.filter((b) => (phoneMatchKey(b) || b.toLowerCase()) !== key);
      }
      return [...prev, address];
    });
  };

  const handleStartCall = (number: string, simSlot: number) => {
    setActiveCall({ number, simSlot });
  };

  const handleHangUp = (durationSec: number, recordedDurationSec: number | null) => {
    if (!activeCall) return;
    setCallLogs((prev) => [
      {
        id: `cl-${Date.now()}`,
        number: activeCall.number,
        type: 'outgoing',
        simSlot: activeCall.simSlot,
        durationSec,
        timestamp: 'Just now',
      },
      ...prev,
    ]);
    if (recordedDurationSec !== null && recordedDurationSec > 0) {
      setRecordings((prev) => [
        {
          id: `rec-${Date.now()}`,
          number: activeCall.number,
          contactName: contactNameFor(activeCall.number),
          simSlot: activeCall.simSlot,
          durationSec: recordedDurationSec,
          sizeBytes: recordedDurationSec * 32_000 + 44,
          createdAt: Date.now(),
        },
        ...prev,
      ]);
    }
    setActiveCall(null);
  };

  const unreadTotal = groupSmsThreads(messages, blockedNumbers).reduce(
    (sum, t) => sum + t.unreadCount,
    0
  );

  const navItems: Array<{ key: TabKey; label: string; icon: typeof Grid3X3; badge?: number }> = [
    { key: 'recents', label: 'Recents', icon: Clock },
    { key: 'contacts', label: 'Contacts', icon: UserRound },
    { key: 'keypad', label: 'Keypad', icon: Grid3X3 },
    { key: 'messages', label: 'Messages', icon: MessageSquare, badge: unreadTotal },
    { key: 'settings', label: 'Settings', icon: Settings },
  ];

  return (
    <div className="min-h-screen w-full bg-[#0B0F17] text-slate-900 flex flex-col lg:flex-row items-center justify-center gap-8 lg:gap-14 p-0 sm:p-6">
      {/* Desktop Plain-English Companion Guide */}
      <aside className="hidden lg:flex max-w-sm flex-col gap-5 text-slate-200">
        <div>
          <p className="text-xs font-semibold uppercase tracking-[0.18em] text-emerald-400">
            Simple Call · v2.0.3
          </p>
          <h1 className="mt-2 text-3xl font-bold tracking-tight text-white">
            Interactive iPhone Preview
          </h1>
          <p className="mt-2.5 text-sm leading-relaxed text-slate-400">
            Try every updated feature right here before pushing to GitHub to build your real
            Android APK and iPhone app.
          </p>
        </div>

        <ul className="space-y-3 text-sm text-slate-300">
          <li className="flex gap-2.5">
            <span className="mt-1.5 h-2 w-2 shrink-0 rounded-full bg-emerald-400" />
            <span>
              <strong className="text-white">T9 &amp; number search:</strong> type{' '}
              <span className="font-semibold text-white">228</span> for Abu or{' '}
              <span className="font-semibold text-white">0317</span> for matching numbers. Tap
              the bottom <strong className="text-white">Keypad</strong> tab again to shrink or
              expand it.
            </span>
          </li>
          <li className="flex gap-2.5">
            <span className="mt-1.5 h-2 w-2 shrink-0 rounded-full bg-blue-400" />
            <span>
              <strong className="text-white">Empty new message screen:</strong> tap compose to
              open the same chat view empty. Nothing is saved unless you hit Send.
            </span>
          </li>
          <li className="flex gap-2.5">
            <span className="mt-1.5 h-2 w-2 shrink-0 rounded-full bg-indigo-400" />
            <span>
              <strong className="text-white">SIM switcher &amp; memory:</strong> pick SIM 1 or
              SIM 2 on the main screen (remembered on reload) and override it from the left side
              of the message box.
            </span>
          </li>
          <li className="flex gap-2.5">
            <span className="mt-1.5 h-2 w-2 shrink-0 rounded-full bg-amber-400" />
            <span>
              <strong className="text-white">Calling &amp; audio fixes:</strong> deeper Android
              speaker/mic hardware isolation (keeps iPhone voice flowing), volume-button call
              silencing, hold, call waiting swap, recording, spam block, and 4:1 audio.
            </span>
          </li>
        </ul>

        <div className="rounded-2xl border border-white/10 bg-white/5 px-4 py-3 text-xs leading-relaxed text-slate-300">
          The Android APK build crash has been fixed in the project files. When you push using
          the GitHub button in chat, GitHub Actions will build both apps cleanly.
        </div>
      </aside>

      {/* Phone Frame */}
      <main className="relative flex h-[100dvh] w-full flex-col overflow-hidden bg-white sm:h-[780px] sm:w-[390px] sm:rounded-[44px] sm:border-[8px] sm:border-slate-800 sm:shadow-2xl">
        {/* Status Bar */}
        <div className="flex h-10 shrink-0 items-center justify-between bg-white px-6 text-xs font-semibold text-slate-900">
          <span className="tabular-nums">9:41</span>
          <div className="hidden sm:block h-5 w-24 rounded-full bg-slate-900" aria-hidden="true" />
          <div className="flex items-center gap-1.5 text-slate-700">
            <Wifi className="h-3.5 w-3.5" />
            <span>SIM {selectedSimSlot + 1}</span>
          </div>
        </div>

        {/* Active Screen */}
        <div className="relative flex-1 overflow-hidden">
          {activeCall ? (
            <InCallOverlay
              number={activeCall.number}
              contactName={contactNameFor(activeCall.number)}
              simSlot={activeCall.simSlot}
              codec={codec}
              onHangUp={handleHangUp}
            />
          ) : tab === 'messages' && openThreadAddress !== null ? (
            <ThreadView
              initialAddress={openThreadAddress}
              simSlots={SIM_SLOTS}
              defaultSimSlot={selectedSimSlot}
              contacts={INITIAL_CONTACTS}
              messages={messages}
              blockedNumbers={blockedNumbers}
              onBack={() => setOpenThreadAddress(null)}
              onSend={handleSendSms}
              onDeleteMessage={handleDeleteSms}
              onToggleBlock={handleToggleBlock}
              onCall={handleStartCall}
            />
          ) : tab === 'keypad' ? (
            <KeypadTab
              simSlots={SIM_SLOTS}
              selectedSimSlot={selectedSimSlot}
              onSelectSim={setSelectedSimSlot}
              contacts={INITIAL_CONTACTS}
              isExpanded={isKeypadExpanded}
              onCall={handleStartCall}
              onMessage={handleMessageNumber}
            />
          ) : tab === 'messages' ? (
            <MessagesTab
              messages={messages}
              contacts={INITIAL_CONTACTS}
              blockedNumbers={blockedNumbers}
              onOpenThread={handleOpenThread}
              onStartNewMessage={() => setOpenThreadAddress('__NEW__')}
            />
          ) : tab === 'recents' ? (
            <RecentsTab
              logs={callLogs}
              contacts={INITIAL_CONTACTS}
              onCall={handleStartCall}
              onMessage={handleMessageNumber}
            />
          ) : tab === 'contacts' ? (
            <ContactsTab
              contacts={INITIAL_CONTACTS}
              selectedSimSlot={selectedSimSlot}
              onCall={handleStartCall}
              onMessage={handleMessageNumber}
            />
          ) : (
            <SettingsTab
              codec={codec}
              onChangeCodec={setCodec}
              recordings={recordings}
              onDeleteRecording={(id) => setRecordings((prev) => prev.filter((r) => r.id !== id))}
              blockedNumbers={blockedNumbers}
              onAddBlocked={(num) =>
                setBlockedNumbers((prev) => (prev.includes(num) ? prev : [...prev, num]))
              }
              onUnblock={(num) => setBlockedNumbers((prev) => prev.filter((n) => n !== num))}
            />
          )}
        </div>

        {/* Bottom Tab Bar (hidden during active call or inside message thread) */}
        {!activeCall && !(tab === 'messages' && openThreadAddress !== null) && (
          <nav
            aria-label="Phone navigation"
            className="grid h-16 shrink-0 grid-cols-5 border-t border-slate-200 bg-white/95 px-1 pb-1"
          >
            {navItems.map(({ key, label, icon: Icon, badge }) => {
              const active = tab === key;
              const isKeypadTab = key === 'keypad';
              const ShownIcon = isKeypadTab && active && !isKeypadExpanded ? ChevronUp : Icon;
              return (
                <button
                  key={key}
                  type="button"
                  onClick={() => {
                    if (isKeypadTab && tab === 'keypad') {
                      setIsKeypadExpanded((prev) => !prev);
                      return;
                    }
                    setOpenThreadAddress(null);
                    setTab(key);
                  }}
                  aria-current={active ? 'page' : undefined}
                  aria-label={
                    isKeypadTab && active
                      ? isKeypadExpanded
                        ? 'Collapse keypad'
                        : 'Expand keypad'
                      : label
                  }
                  className={`relative flex flex-col items-center justify-center gap-0.5 text-[10px] font-semibold transition cursor-pointer ${
                    active ? 'text-blue-600' : 'text-slate-500 hover:text-slate-800'
                  }`}
                >
                  <span className="relative">
                    <ShownIcon className="h-5 w-5" />
                    {badge && badge > 0 ? (
                      <span className="absolute -right-2 -top-1 flex h-4 min-w-[16px] items-center justify-center rounded-full bg-rose-500 px-1 text-[9px] font-bold text-white">
                        {badge}
                      </span>
                    ) : null}
                  </span>
                  <span>{label}</span>
                </button>
              );
            })}
          </nav>
        )}
      </main>
    </div>
  );
}
