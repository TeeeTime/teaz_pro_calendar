// Shapes of the backend's JSON responses (see the records in backend/.../account and event).

export interface AccountStatus {
  connected: boolean
  /** Made-up calendars, no iCloud behind it (local dev). */
  sample: boolean
  appleId: string | null
  connectedAt: string | null
  syncedAt: string | null
  syncing: boolean
  syncError: string | null
  /** Apple rejected the stored password; syncing waits for a new one. */
  passwordRejected: boolean
}

export interface CalendarInfo {
  id: number
  name: string
  /** #rrggbb as set in iCloud, or null */
  color: string | null
  /** Events can be added to it (not a calendar shared read-only). */
  writable: boolean
}

export interface CalendarEvent {
  id: number
  calendarId: number
  title: string
  location: string | null
  allDay: boolean
  /** Timed: 2026-10-23T09:30:00+02:00 (Berlin). All-day: the first day, 2026-10-23. */
  start: string
  /** Timed: like start. All-day: the day after the last one. */
  end: string
  /** iCalendar UID, the same for every occurrence; null if it has none. */
  uid: string | null
  /** Can be changed here: a single event (not recurring, not an invitation) in a writable calendar. */
  editable: boolean
}

/** One event as /api/entries reads and writes it (see EntryController). */
export interface Entry {
  uid: string
  calendarId: number
  title: string
  location: string | null
  notes: string | null
  allDay: boolean
  /** Like CalendarEvent's. */
  start: string
  end: string
  /** The asking app may change and delete it. */
  editable: boolean
  /** The Teaz app that added it (Keycloak client id); null for the user's own events. */
  addedBy: string | null
}

/** What's sent to add or change an event. Times without offset are in Berlin; all-day end is exclusive. */
export interface EntryInput {
  calendarId: number | null
  title: string
  location: string | null
  notes: string | null
  allDay: boolean
  start: string
  end: string
}

export interface EventList {
  connected: boolean
  syncedAt: string | null
  syncing: boolean
  calendars: CalendarInfo[]
  events: CalendarEvent[]
}

export type ViewMode = 'day' | 'week' | 'month'
