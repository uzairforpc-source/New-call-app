import type { CallLogEntry, CallRecording, Contact, SimSlot, SmsMessage } from './dialerLogic.ts';

export const SIM_SLOTS: SimSlot[] = [
  { slotIndex: 0, label: 'SIM 1', carrier: 'Jazz', number: '0300-1112233' },
  { slotIndex: 1, label: 'SIM 2', carrier: 'Zong', number: '0317-8899001' },
];

export const INITIAL_CONTACTS: Contact[] = [
  { id: 'c1', name: 'Abu', phone: '03001234567', tag: 'Family' },
  { id: 'c2', name: 'Ammi', phone: '03175551122', tag: 'Family' },
  { id: 'c3', name: 'Hamza Office', phone: '+923179998877', tag: 'Work' },
  { id: 'c4', name: 'Usman Courier', phone: '03172223344', tag: 'Delivery' },
  { id: 'c5', name: 'Babar Clinic', phone: '03214445566', tag: 'Doctor' },
  { id: 'c6', name: 'Sara Home', phone: '03331239876', tag: 'Family' },
  { id: 'c7', name: 'Bilal Pharmacy', phone: '03017778899', tag: 'Health' },
  { id: 'c8', name: 'Tariq Mechanic', phone: '03451122334', tag: 'Service' },
];

const NOW = Date.now();
const MIN = 60_000;

export const INITIAL_SMS: SmsMessage[] = [
  {
    id: 'sms-1',
    address: 'JazzCash',
    body: 'Your JazzCash verification OTP code is 482913. Do not share this code with anyone.',
    direction: 'in',
    timestamp: NOW - 4 * MIN,
    simSlot: 0,
    status: 'delivered',
    unread: true,
  },
  {
    id: 'sms-2',
    address: '03001234567',
    body: 'Are you coming home for dinner tonight?',
    direction: 'in',
    timestamp: NOW - 28 * MIN,
    simSlot: 0,
    status: 'delivered',
    unread: true,
  },
  {
    id: 'sms-3',
    address: '03001234567',
    body: 'Yes Abu, leaving office in 20 minutes.',
    direction: 'out',
    timestamp: NOW - 25 * MIN,
    simSlot: 0,
    status: 'delivered',
  },
  {
    id: 'sms-4',
    address: '03175551122',
    body: 'Please bring bread and milk on the way back.',
    direction: 'in',
    timestamp: NOW - 95 * MIN,
    simSlot: 1,
    status: 'delivered',
  },
  {
    id: 'sms-5',
    address: '03172223344',
    body: 'Parcel #PK-804 is out for delivery today.',
    direction: 'in',
    timestamp: NOW - 210 * MIN,
    simSlot: 1,
    status: 'delivered',
  },
  {
    id: 'sms-6',
    address: '03459990000',
    body: 'Congrats! Claim your free cash prize by calling now.',
    direction: 'in',
    timestamp: NOW - 300 * MIN,
    simSlot: 1,
    status: 'delivered',
  },
];

export const INITIAL_CALL_LOGS: CallLogEntry[] = [
  { id: 'cl-1', number: '03001234567', type: 'incoming', simSlot: 0, durationSec: 184, timestamp: 'Today, 6:42 PM' },
  { id: 'cl-2', number: '03175551122', type: 'outgoing', simSlot: 1, durationSec: 95, timestamp: 'Today, 4:15 PM' },
  { id: 'cl-3', number: '+923179998877', type: 'missed', simSlot: 1, durationSec: 0, timestamp: 'Today, 1:08 PM' },
  { id: 'cl-4', number: '03214445566', type: 'outgoing', simSlot: 0, durationSec: 242, timestamp: 'Yesterday, 7:30 PM' },
];

export const INITIAL_RECORDINGS: CallRecording[] = [
  {
    id: 'rec-1',
    number: '03001234567',
    contactName: 'Abu',
    simSlot: 0,
    durationSec: 184,
    sizeBytes: 5_888_044,
    createdAt: NOW - 60 * MIN,
  },
  {
    id: 'rec-2',
    number: '03214445566',
    contactName: 'Babar Clinic',
    simSlot: 0,
    durationSec: 62,
    sizeBytes: 1_984_044,
    createdAt: NOW - 1440 * MIN,
  },
];
