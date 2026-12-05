package pro.teaz.calendar.sync;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import pro.teaz.calendar.CalendarProperties;
import pro.teaz.calendar.account.Accounts;
import pro.teaz.calendar.account.Accounts.Account;
import pro.teaz.calendar.caldav.CalDav;
import pro.teaz.calendar.caldav.CalDav.Credentials;
import pro.teaz.calendar.caldav.CalDavException;
import pro.teaz.calendar.sync.CalendarStore.StoredCalendar;
import pro.teaz.calendar.sync.CalendarStore.StoredObject;

/**
 * Adding and changing events: written to iCloud first (CalDAV PUT, guarded by
 * the ETag, so nothing changed in iCloud in the meantime is overwritten), then
 * into the synced copy right away, so the next read already shows them.
 *
 * <p>Only single events can be changed: not recurring ones and not
 * invitations (see {@link Ics#editable}). Events are identified by their
 * iCalendar UID, which stays the same in iCloud and on every device.
 *
 * <p>Every method takes the asking {@code app} (see CurrentUser#app): null is
 * the user in Calendar, who may change and delete all their events. Another
 * Teaz app may only change and delete the events it added itself (marked with
 * {@link Ics#APP}); the user's own events are protected from it.
 */
@Service
public class EventWrites {

	private static final Logger log = LoggerFactory.getLogger(EventWrites.class);

	/** An event as Teaz reads and writes it. All-day: start and end are midnights, end exclusive. */
	public record Entry(String uid, long calendarId, String title, String location, String notes, boolean allDay,
			Instant start, Instant end, boolean editable, String addedBy) {
	}

	/** Why nothing can be written right now; null in {@link Access} when it can. */
	public enum Blocked {
		NOT_CONNECTED, PASSWORD_REJECTED, NO_WRITABLE_CALENDAR;

		public String code() {
			return name().toLowerCase(Locale.ROOT).replace('_', '-');
		}
	}

	/** @param blocked null: events can be added (to {@code calendars} that are writable) */
	public record Access(Blocked blocked, List<StoredCalendar> calendars) {
	}

	static final String NOT_EDITABLE = "Recurring events and invitations can only be changed in Apple Calendar.";
	static final String NOT_OWN = "This event wasn't added by this app, so only its owner can change or delete it.";

	private final CalDav caldav;
	private final Accounts accounts;
	private final CalendarStore store;
	private final CalendarSync sync;
	private final CalendarProperties properties;
	private final Clock clock;

	EventWrites(CalDav caldav, Accounts accounts, CalendarStore store, CalendarSync sync, CalendarProperties properties,
			Clock clock) {
		this.caldav = caldav;
		this.accounts = accounts;
		this.store = store;
		this.sync = sync;
		this.properties = properties;
		this.clock = clock;
	}

	/** Whether the user can add events now, and to which calendars. */
	public Access access(String userId) {
		Optional<Account> account = accounts.find(userId);
		if (account.isEmpty()) return new Access(Blocked.NOT_CONNECTED, List.of());
		List<StoredCalendar> calendars = store.calendars(userId);
		if (account.get().authFailed()) return new Access(Blocked.PASSWORD_REJECTED, calendars);
		if (calendars.stream().noneMatch(StoredCalendar::writable)) return new Access(Blocked.NO_WRITABLE_CALENDAR, calendars);
		return new Access(null, calendars);
	}

	/**
	 * A single event by UID; 404 if the user has none, 422 for a recurring one.
	 * {@code editable}: whether this app may change it.
	 */
	public Entry find(String userId, String app, String uid) {
		StoredObject object = store.objectByUid(userId, uid).orElseThrow(EventWrites::notFound);
		return entry(uid, object.calendarId(), object.ics(),
				object.editable() && object.calendarWritable() && owns(app, object.ics()));
	}

	/**
	 * Adds an event to the calendar, or to the first writable one with {@code calendarId} null.
	 * Added by an app, it's marked as that app's.
	 */
	public Entry create(String userId, String app, Long calendarId, Ics.Draft draft) {
		Account account = writableAccount(userId);
		List<StoredCalendar> calendars = store.calendars(userId);
		StoredCalendar calendar = calendarId == null
				? calendars.stream().filter(StoredCalendar::writable).findFirst()
						.orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "No calendar can take new events."))
				: calendars.stream().filter(c -> c.id() == calendarId).findFirst()
						.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such calendar."));
		if (!calendar.writable()) {
			throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "This calendar is read-only.");
		}
		String uid = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
		String path = URI.create(calendar.url()).getRawPath();
		String href = (path.endsWith("/") ? path : path + "/") + uid + ".ics";
		Instant now = clock.instant();
		String ics = Ics.create(uid, draft, app, now, properties.timezone());
		write(account, calendar.id(), calendar.url(), href, ics, null, now);
		return entry(uid, calendar.id(), ics, true);
	}

	/**
	 * Replaces title, location, notes and times of a single event; whatever else
	 * it has (alarms, URL, ...) stays. Moving it to another calendar isn't supported.
	 */
	public Entry update(String userId, String app, String uid, Long calendarId, Ics.Draft draft) {
		Account account = writableAccount(userId);
		StoredObject object = changeable(userId, app, uid);
		if (calendarId != null && calendarId != object.calendarId()) {
			throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
					"Moving an event to another calendar isn't supported.");
		}
		Entry before = entry(uid, object.calendarId(), object.ics(), true);
		Instant now = clock.instant();
		String ics = Ics.update(object.ics(), draft, !Objects.equals(before.location(), draft.location()), now,
				properties.timezone());
		write(account, object.calendarId(), object.calendarUrl(), object.href(), ics, object.etag(), now);
		return entry(uid, object.calendarId(), ics, true);
	}

	/** Deletes a single event, in iCloud and in the copy. */
	public void delete(String userId, String app, String uid) {
		Account account = writableAccount(userId);
		StoredObject object = changeable(userId, app, uid);
		try {
			caldav.delete(sync.credentials(account), object.calendarUrl(), object.href(), object.etag());
		} catch (CalDavException e) {
			throw failed(userId, e);
		}
		store.deleteObject(object.calendarId(), object.href());
	}

	/**
	 * The event, if this app may change or delete it. Without an ETag (iCloud
	 * didn't send one when it was written) it's synced first, as nothing can be
	 * changed safely without knowing the version.
	 */
	private StoredObject changeable(String userId, String app, String uid) {
		StoredObject object = store.objectByUid(userId, uid).orElseThrow(EventWrites::notFound);
		if (object.etag() == null) {
			syncQuietly(userId);
			object = store.objectByUid(userId, uid).orElseThrow(EventWrites::notFound);
		}
		if (!owns(app, object.ics())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_OWN);
		if (!object.editable()) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, NOT_EDITABLE);
		if (!object.calendarWritable()) {
			throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "This calendar is read-only.");
		}
		if (object.etag() == null) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "This event isn't synced yet; please try again.");
		}
		return object;
	}

	/** The user owns every event; an app only those it added. */
	private static boolean owns(String app, String ics) {
		return app == null || app.equals(Ics.text(ics, Ics.APP));
	}

	private Account writableAccount(String userId) {
		Account account = accounts.find(userId)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Connect iCloud first."));
		if (account.authFailed()) throw new ResponseStatusException(HttpStatus.CONFLICT, CalendarSync.PASSWORD_REJECTED);
		return account;
	}

	/** PUT to iCloud, then into the copy. A conflict syncs first, so trying again works on the current version. */
	private void write(Account account, long calendarId, String calendarUrl, String href, String ics, String etag,
			Instant now) {
		String userId = account.userId();
		String newEtag;
		try {
			newEtag = caldav.put(sync.credentials(account), calendarUrl, href, ics, etag);
		} catch (CalDavException e) {
			throw failed(userId, e);
		}
		store.saveObject(userId, calendarId, new CalDav.Resource(href, newEtag, ics), sync.parse(ics, href), now);
	}

	/**
	 * A rejected password and a conflict become a 409; a conflict syncs first,
	 * so trying again works on the current version. Anything else is rethrown.
	 */
	private RuntimeException failed(String userId, CalDavException e) {
		if (e instanceof CalDavException.Unauthorized) {
			accounts.markFailed(userId, CalendarSync.PASSWORD_REJECTED, true);
			return new ResponseStatusException(HttpStatus.CONFLICT, CalendarSync.PASSWORD_REJECTED);
		}
		if (e instanceof CalDavException.Conflict) {
			syncQuietly(userId);
			return new ResponseStatusException(HttpStatus.CONFLICT,
					"This event was changed in iCloud in the meantime. It's up to date now; please try again.");
		}
		return e;
	}

	private void syncQuietly(String userId) {
		try {
			sync.sync(userId);
		} catch (CalDavException e) {
			log.info("Sync before or after a write for {} failed: {}", userId, e.getMessage());
		}
	}

	private Entry entry(String uid, long calendarId, String ics, boolean editable) {
		Occurrences.Parsed parsed = sync.parse(ics, uid);
		if (parsed.recurring() || parsed.occurrences().size() != 1) {
			throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, NOT_EDITABLE);
		}
		Occurrences.Occurrence occurrence = parsed.occurrences().getFirst();
		return new Entry(uid, calendarId, occurrence.title(), occurrence.location(), Ics.text(ics, "DESCRIPTION"),
				occurrence.allDay(), occurrence.start(), occurrence.end(), editable, Ics.text(ics, Ics.APP));
	}

	private static ResponseStatusException notFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND, "No such event.");
	}
}
