# teaz_pro_calendar
Teaz Calendar, at `https://calendar.teaz.pro`: every user connects their
Apple (iCloud) calendar, sees their events by day, week and month, and adds,
changes and deletes events, here or from other Teaz apps.

Monorepo: `frontend/` (Vue 3 + TypeScript) and `backend/` (Spring Boot, `pro.teaz:calendar`).

Stack, conventions, style guide and color tokens shared by every Teaz app
live in **`teaz_pro`**: start with `docs/TECH_STACK.md` there. This
README only covers what is specific to this app.

## How it works

iCloud has no REST API or OAuth. Calendars are only reachable over CalDAV
(`https://caldav.icloud.com`) with Basic auth: the Apple ID and an
**app-specific password** (account.apple.com → Sign-In and Security →
App-Specific Passwords; the normal password doesn't work because of 2FA).
Such a password doesn't expire; it stops working when it's revoked or the
Apple ID password changes.

| Part | Where | What |
| ---- | ----- | ---- |
| Connecting | `account/AccountController.java` | `PUT /api/account` with Apple ID and app-specific password. Apple checks them first (discovery below); wrong ones are rejected with `400` and nothing is stored. Then the first sync runs before the answer. The same Apple ID again only replaces the password and keeps the events. |
| Password | `account/PasswordCipher.java` | Stored AES-256-GCM encrypted with `CALENDAR_ENCRYPTION_KEY`, the Teaz user id as associated data. Never logged, never sent back. Changing the key means every user enters their password again. |
| CalDAV | `caldav/HttpCalDav.java` | PROPFIND `current-user-principal` on `caldav.icloud.com`, then `calendar-home-set` on the principal, which points to the account's partition host (`pXX-caldav.icloud.com`); that URL is stored. Calendars: PROPFIND Depth 1 on the home, only those that allow `VEVENT` (not reminder lists, not the inbox). Redirects are followed by hand and only within `icloud.com`, so credentials never go elsewhere. |
| Sync | `sync/CalendarSync.java` | Per calendar a `sync-collection` REPORT with the stored sync token (only changes), then `calendar-multiget` for new/changed resources (by ETag). No token yet, or Apple no longer knows it: the whole calendar is compared and what's gone is deleted. Background sync every 15 minutes (`calendar.sync-interval`); reading events with a copy older than 2 minutes (`stale-after`) starts one in the background and answers from the copy right away; "Refresh" at most every 30 seconds (`refresh-cooldown`). One sync per account at a time; after 429/5xx the next automatic one waits longer each time (2, 4, ... up to 120 minutes). Apple has no push. |
| Rejected password | `CalendarSync` | Apple answers `401`: the account stops syncing (`passwordRejected`), its events stay, the UI asks for a new password. |
| Events | `sync/Occurrences.java`, ical4j | Each `.ics` is stored as fetched (`calendar_object`) and expanded into occurrences (`event`): `RRULE`/`RDATE` minus `EXDATE`, occurrences changed on their own (`RECURRENCE-ID`) replace the regular ones, cancelled ones are left out. Recurring events are expanded two years back and ahead of today (`expand-past`/`-future`), moved along once a day. |
| Writing | `sync/EventWrites.java`, `sync/Ics.java` | Adding, changing and deleting events: a CalDAV `PUT` (or `DELETE`) to iCloud first, `If-None-Match: *` for a new one, `If-Match` with the stored ETag for a change, so nothing changed in iCloud in the meantime is overwritten (`412`: the copy is synced and the caller gets `409`). Then straight into the copy, so it shows up right away. A change edits the stored `.ics` line by line and only replaces title, location, notes and times (plus `DTSTAMP`, `LAST-MODIFIED`, `SEQUENCE`); alarms, URL and Apple's own properties stay. Times are written in UTC, all-day events as dates. Only **single events** can be changed: not recurring ones and not invitations (`ORGANIZER`/`ATTENDEE`; a change would notify attendees or be overwritten by the organizer), and not in calendars shared read-only (`current-user-privilege-set`). Moving an event to another calendar isn't supported. **Other Teaz apps** write only into their own calendars (next row): the asking app is the Keycloak client in the token (`azp`); Calendar's own client (`calendar.client-id`) is the user, who may change everything. Events an app adds also carry `X-TEAZ-APP:<client>` (shown as `addedBy`). |
| App calendars | `sync/AppCalendars.java` | Each other app gets its own calendars in the user's iCloud (Fitness → "Sport"), so the iPhone can show and hide their events together. One per user, app and `calendarKey` (the app's stable key, `default` if it gives none; any number per app). Made with CalDAV `MKCALENDAR` at a random UUID path only when the first event goes into it; a name the app sets before (`PUT /api/calendars/{key}`) is just stored for that, else it's named after the client (and key). Its identity is the URL stored then (`app_calendar`), never the name: renamed on the iPhone, it stays the app's, and Calendar never sets the name again. Deleted in iCloud (gone from the copy, or `404` on the write): a new one with a new UUID, and the event is written there. An app may only add to, change and delete in its own calendars (`403` for any other event, `400` for a `calendarId`); the user may do everything, also in the apps' calendars. |
| Time zone | everywhere | API times are in `Europe/Berlin` (`calendar.timezone`), like the other Teaz apps; all-day events and floating times are taken there too. |

The frontend and anything else only ever read the copy in the database, never
iCloud directly; writes go to iCloud and then into the copy.

## Views

All in `frontend/src/components/`, with the overlap layout in
`frontend/src/layout.ts` (overlapping events form a group and split it into
columns):

- **Day** (`DayView.vue`): a 24-hour timeline from top to bottom, overlapping
  events side by side; all-day events above it. Scrolls to now, or to the
  first event.
- **Week** (`WeekView.vue`): the seven days below each other, each a
  horizontal 24-hour timeline; overlapping events in lanes on top of each
  other, all-day events as bars on top. Narrow screens scroll sideways.
- **Month** (`MonthView.vue`): a classic month grid with up to three events
  per day and "+n more"; on phones colored bars. A day opens the day view.

Clicking an event shows its details, with **Edit** for events that can be
changed (`EventDetails.vue`). **New event** (or `N`) opens the editor
(`EventEditor.vue`): title, calendar, all day, start and end, location, notes;
moving the start moves the end with it. View and day are in the URL
(`?view=week&date=2026-10-23`). Keys: ← → previous/next, `T` today, `D`/`W`/`M`,
`N` new event.

## API

| Endpoint | What |
| -------- | ---- |
| `GET /api/account` | `connected`, `sample`, `appleId`, `connectedAt`, `syncedAt`, `syncing`, `syncError`, `passwordRejected`. |
| `PUT /api/account` | Body `{ "appleId", "password" }`: connect, or a new password. `400` if Apple rejects them. Returns the account. |
| `POST /api/account/sync` | Refresh now (cooldown 30 s). Returns the account; a failure is in `syncError`. |
| `DELETE /api/account` | Deletes the stored password and every synced calendar and event. |
| `GET /api/events?from=2026-10-19&to=2026-10-26` | Events overlapping those days (`to` excluded, at most 100 days), all-day first, then by start. |
| `GET /api/events/today` | The same for today in Berlin, plus `date` (`"2026-10-23"`). The API for other apps: Portal's Calendar tile. |
| `GET /api/entries/status` | Whether events can be added now: `connected`, `canWrite`, `reason` (`not-connected`, `password-rejected`, `no-writable-calendar`, or null) and `calendars` with `writable`. |
| `POST /api/entries` | Adds an event, `201` with the entry. Body below. Calendar itself: `calendarId` optional (the first writable calendar). Other apps: `calendarKey` optional (`default`); the event goes into the app's own calendar for it, made in iCloud if needed. |
| `GET /api/entries/{uid}` | One single event by its iCalendar UID, with `notes`, `editable` (whether the asking app may change and delete it) and `addedBy` (the app that added it, or null for the user's own). `404` if the user has none; `422` for a recurring one. |
| `GET /api/calendars` | Other apps only: their calendars of this user, `[{ "key", "name", "created" }]` (`created`: made in iCloud yet). |
| `PUT /api/calendars/{key}` | Other apps only: body `{ "name" }`, the name the calendar gets when it's made in iCloud. Makes nothing in iCloud, and doesn't rename one that exists there. |
| `DELETE /api/entries/{uid}` | Deletes it, `204`. Same rules as a change: `403`, `422`, `409` as there; `404` if it's gone already. |
| `PUT /api/entries/{uid}` | Changes it: title, location, notes and times are replaced (a missing location or notes removes it). `422` if it can't be changed (recurring, invitation, read-only calendar, another `calendarId` or `calendarKey`), `403` if another app asks and it isn't in one of the app's calendars, `409` if it was changed in iCloud in the meantime (the copy is synced by then: read it again, then retry). |

```json
{
  "connected": true,
  "syncedAt": "2026-10-23T14:02:10+02:00",
  "syncing": false,
  "calendars": [{ "id": 1, "name": "Work", "color": "#1badf8" }],
  "events": [
    { "id": 7, "calendarId": 1, "title": "Trip", "location": null, "allDay": true,
      "start": "2026-10-24", "end": "2026-10-26" },
    { "id": 3, "calendarId": 1, "title": "Dentist", "location": "Hauptstr. 5", "allDay": false,
      "start": "2026-10-20T08:30:00+02:00", "end": "2026-10-20T09:15:00+02:00" }
  ]
}
```

All-day `end` is the day after the last one. `syncing: true` means a sync is
running (maybe just started by this request); ask again shortly. Each event
also has `uid` (its iCalendar UID, the same for all occurrences, or null) and
`editable` (can be changed with `PUT /api/entries/{uid}`); each calendar has
`writable`. Errors are RFC 9457 problem details.

Adding or changing an event (`POST /api/entries`, `PUT /api/entries/{uid}`):

```json
{ "calendarId": 1, "title": "Exam: Lineare Algebra", "location": "H1", "notes": "Bring the student ID",
  "allDay": false, "start": "2027-02-10T09:00", "end": "2027-02-10T11:00" }
```

Times without an offset are in `Europe/Berlin`; an offset
(`2027-02-10T09:00:00+01:00`) works too. With `"allDay": true`, `start` and
`end` are days and `end` is the day after the last one, as in the responses.
`title` is required (at most 255 characters), `location` at most 500, `notes`
at most 5000. The answer:

```json
{ "uid": "2F1C0A6E-6C1B-4C55-9D0B-3E0E6A1F2B7C", "calendarId": 1, "title": "Exam: Lineare Algebra",
  "location": "H1", "notes": "Bring the student ID", "allDay": false,
  "start": "2027-02-10T09:00:00+01:00", "end": "2027-02-10T11:00:00+01:00", "editable": true,
  "addedBy": "study" }
```

### For other Teaz apps

An app that wants to put something into the user's calendar (an exam from
Study, a workout): ask `GET /api/entries/status` first and only offer it with
`canWrite: true` (otherwise `reason` says why: point the user to Calendar to
connect iCloud or enter a new password). Then `POST /api/entries` and keep the
returned `uid` to change the event later with `PUT /api/entries/{uid}` or
delete it with `DELETE /api/entries/{uid}`. The UID stays the same in iCloud
and on every device, also after reconnecting.

The events go into the **app's own calendars**, never the user's: give a
`calendarKey` to pick one (`"lernplan"`, `"pruefungen"`; default `default`).
Calendar makes each in iCloud with its first event; the app knows nothing of
iCloud URLs. To name one, `PUT /api/calendars/{key}` with `{ "name": "Sport" }`
before its first event (otherwise it's named after the app's client, plus the
key). The user can rename or delete it on the iPhone; a deleted one is made
again with the next event.

An app can only change and delete the events in **its own calendars** (`403`
otherwise): the user's events and those of other apps are read-only to it.
Which app asks is taken from the access token (Keycloak's `azp`, the app's own
client), so each app has to call with the token of its own client. The user
can still change and delete an app's events in Calendar. Locally (no login)
every request is the user, so `/api/calendars` answers `403` there.

`/api/events/today`, `/api/entries/**` and `/api/calendars/**` (only those) are usable
cross-origin, with the caller's Keycloak access token (any Teaz app's token
works, same realm; no role needed), from the origins in
`calendar.cors.allowed-origins` (`application-prod.properties`, currently
`https://portal.teaz.pro`; add an app's origin there before it calls them from
the browser). Fields are only ever added to them, never renamed or removed.

## Running locally

```sh
cd backend && ./mvnw spring-boot:run
cd frontend && npm run dev
```

Or use the IntelliJ run configs in `.idea/runConfigurations/`. Locally:

- **No Docker, no database install:** file-based H2 in PostgreSQL mode
  (`backend/data/`, gitignored). Delete that folder for a fresh start.
- **Offline:** `calendar.sample=true` (the default outside prod) makes up
  calendars around the current week (`caldav/SampleCalDav.java`: overlapping
  meetings, all-day and multi-day events, one across midnight, recurring ones
  with an exception, and a read-only "Holidays"). Any Apple ID works; the
  password `wrong` is rejected. Events added or changed are kept in memory
  until the backend restarts.
- **With the real iCloud:** set `CALENDAR_SAMPLE=false` in the backend's
  environment. Without `CALENDAR_ENCRYPTION_KEY`, a fixed dev key is used
  outside prod (fine locally, not for real data you care about).
- Auth is mocked on both sides; there's one local user.
- Backend port 8080 is also the other apps' default: only one of them can
  run locally at a time.

Tests (`./mvnw verify`) run the whole flow against `FakeICloud`, a small
CalDAV server on localhost that answers like iCloud (redirect, partition
host, sync tokens, multiget, PUT with ETags, a read-only calendar, 401, 503).

## Shared UI

`TopBar`, `Icon`, `useTheme()` and the theme tokens come from
**`teaz_pro_ui`** (pinned in `frontend/package.json`), see
`teaz_pro/docs/UI_LIBRARY.md`. Event colors are the calendars' colors from
iCloud (data, not theme), mixed into the theme's surface so text keeps its
contrast in every theme.

## Auth

- Frontend `frontend/src/auth/`: Keycloak (`.env.production`: `auth.teaz.pro`,
  realm `teazpro`, client `calendar`) in builds, mock user in `npm run dev`.
- Backend `backend/src/main/java/pro/teaz/calendar/security/`, with the
  `prod` profile: every request needs a Keycloak Bearer JWT. **No role**:
  every Teaz user may use Calendar. Each user's account and events are keyed
  by the token's `sub`.

Keycloak client setup: see the Auth section in `teaz_pro/docs/TECH_STACK.md`.

## Database

Calendar uses the shared Postgres server on the VPS (`/opt/teazpro/postgres`),
reached over the external Docker network `db`, with its **own database
`calendar` and own user `calendar`** (owner of that database, no superuser
rights). It never reads another app's database.

- Schema: Flyway migrations in `backend/src/main/resources/db/migration`.
- Tables: `calendar_account` (Apple ID, encrypted password, calendar home,
  sync state), `calendar` (name, color, writable, sync token),
  `calendar_object` (raw `.ics`, href, ETag, editable), `event` (occurrences,
  what the API reads), `app_calendar` (other apps' own calendars: user,
  client, key, wished name, URL once made; kept when the account is
  disconnected, so reconnecting the same Apple ID finds them again). `V2__writing.sql` makes every account fetch all its
  events once more, to learn which can be changed. Everything
  but the account and `app_calendar` can be fetched again from iCloud.
- Connection only from the environment: `SPRING_DATASOURCE_URL`,
  `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` in `.env`.

## Deployment

Once, on the Postgres server: create the user and database, exactly as in
`teaz_pro_study`'s README ("First deploy"), with `calendar` instead of
`study`. Then `.env` next to `compose.yml` (gitignored):

```sh
SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/calendar
SPRING_DATASOURCE_USERNAME=calendar
SPRING_DATASOURCE_PASSWORD=<the password given to the calendar role>
CALENDAR_ENCRYPTION_KEY=<openssl rand -base64 32>
```

Back up `CALENDAR_ENCRYPTION_KEY` with the database: without it, the stored
passwords are useless and every user has to enter theirs again.

Then, as for every app:

```sh
git pull && docker compose up -d --build
```

`compose.yml` routes `calendar.teaz.pro` to the frontend (nginx) and
`calendar.teaz.pro/api/*` to the backend, via the shared Traefik (network
`proxy`, cert resolver `le`). The backend also joins the external network
`db` for Postgres.
