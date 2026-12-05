package pro.teaz.calendar.caldav;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reading and writing an iCloud account's calendars over CalDAV (RFC 4791,
 * sync per RFC 6578). Every call may throw {@link CalDavException}; most
 * importantly {@link CalDavException.Unauthorized} when Apple rejects the
 * credentials.
 */
public interface CalDav {

	/** Apple ID and app-specific password. Never logged: {@link #toString()} leaves the password out. */
	record Credentials(String appleId, String password) {
		@Override
		public String toString() {
			return "Credentials[" + appleId + "]";
		}
	}

	/**
	 * @param url      absolute, on the account's partition host
	 * @param color    {@code #rrggbb}, or null
	 * @param writable the account may add and change events in it (not a calendar shared read-only)
	 */
	record RemoteCalendar(String url, String name, String color, boolean writable) {
	}

	/**
	 * What changed in a calendar since a sync token.
	 *
	 * @param syncToken for the next call
	 * @param changed   href to ETag of every new or changed resource; with {@code complete}, every resource
	 * @param deleted   hrefs of deleted resources
	 * @param complete  {@code changed} lists the whole calendar (no token was given), so anything stored
	 *                  that isn't in it is gone
	 */
	record Changes(String syncToken, Map<String, String> changed, Set<String> deleted, boolean complete) {
	}

	/** One calendar object resource: its href (path), ETag and iCalendar data. */
	record Resource(String href, String etag, String ics) {
	}

	/** Checks the credentials and finds the account's calendar home (calendar-home-set). */
	String discover(Credentials credentials);

	/** The calendars in the home that can hold events (not reminders, not the scheduling inbox). */
	List<RemoteCalendar> calendars(Credentials credentials, String homeUrl);

	/**
	 * Changes since {@code syncToken}, or the whole calendar with {@code null}.
	 * {@link CalDavException.InvalidSyncToken} when the server no longer knows the token.
	 */
	Changes changes(Credentials credentials, String calendarUrl, String syncToken);

	/** The resources with these hrefs; deleted ones in the meantime are missing from the result. */
	List<Resource> fetch(Credentials credentials, String calendarUrl, Collection<String> hrefs);

	/**
	 * Writes one calendar object resource. With {@code etag} null it's created and
	 * must not exist yet; otherwise it replaces exactly that version.
	 * {@link CalDavException.Conflict} when the precondition fails (changed or
	 * added in iCloud in the meantime).
	 *
	 * @param href absolute path of the resource, inside the calendar
	 * @return the new ETag, or null if the server didn't send one (the next sync fetches it then)
	 */
	String put(Credentials credentials, String calendarUrl, String href, String ics, String etag);

	/**
	 * Deletes one calendar object resource, but only in exactly this version
	 * ({@link CalDavException.Conflict} if it changed in iCloud in the meantime).
	 * Already gone counts as deleted.
	 *
	 * @param href absolute path of the resource, inside the calendar
	 */
	void delete(Credentials credentials, String calendarUrl, String href, String etag);

	/**
	 * Creates a calendar for events in the home (MKCALENDAR), at a new random
	 * path, as Apple does. The name is only set here; renaming it later on a
	 * device is up to the user.
	 *
	 * @return its URL, as {@link #calendars} lists it
	 */
	String mkcalendar(Credentials credentials, String homeUrl, String name);

	/** Made-up calendars, no iCloud behind it (local dev). */
	boolean sample();
}
