package pro.teaz.calendar.sync;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import pro.teaz.calendar.account.Accounts.Account;
import pro.teaz.calendar.caldav.CalDav;
import pro.teaz.calendar.caldav.CalDav.Credentials;
import pro.teaz.calendar.sync.CalendarStore.StoredCalendar;

/**
 * Other Teaz apps' own calendars in the user's iCloud, e.g. "Sport" for
 * Fitness, so their events can be shown and hidden together on the iPhone.
 *
 * <ul>
 * <li>One per user, app (Keycloak client) and {@code calendarKey}, a stable
 * key the app chooses ("default" when it gives none). An app can have any
 * number of them.</li>
 * <li>Made in iCloud (MKCALENDAR, at a random path) only with the first event
 * that goes into it. A name the app sets before is just stored for that.</li>
 * <li>Its identity is the URL stored then, never the name: renaming it on the
 * iPhone changes nothing, and Teaz doesn't set the name again.</li>
 * <li>Deleted in iCloud: the next event makes a new one (new URL).</li>
 * </ul>
 */
@Service
public class AppCalendars {

	private static final Logger log = LoggerFactory.getLogger(AppCalendars.class);

	public static final String DEFAULT_KEY = "default";
	private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	/**
	 * @param name the name the app asked for, or null
	 * @param url  null until it's made in iCloud
	 */
	public record AppCalendar(long id, String clientId, String key, String name, String url) {

		/** The name it gets in iCloud: the app's, or the client id (with the key unless it's the default). */
		public String displayName() {
			if (name != null) return name;
			return DEFAULT_KEY.equals(key) ? clientId : clientId + " – " + key;
		}
	}

	private final JdbcClient jdbc;
	private final CalDav caldav;
	private final CalendarStore store;
	// One creation at a time per user, app and key, so two first events don't make two calendars.
	private final Map<String, Object> locks = new ConcurrentHashMap<>();

	AppCalendars(JdbcClient jdbc, CalDav caldav, CalendarStore store) {
		this.jdbc = jdbc;
		this.caldav = caldav;
		this.store = store;
	}

	public static boolean validKey(String key) {
		return key != null && KEY.matcher(key).matches();
	}

	/** The app's calendars of this user, made in iCloud or not yet. */
	public List<AppCalendar> list(String userId, String app) {
		return jdbc.sql("""
				SELECT id, client_id, calendar_key, name, url FROM app_calendar
				WHERE user_id = ? AND client_id = ? ORDER BY calendar_key""")
				.params(userId, app)
				.query((rs, i) -> new AppCalendar(rs.getLong("id"), rs.getString("client_id"),
						rs.getString("calendar_key"), rs.getString("name"), rs.getString("url")))
				.list();
	}

	public Optional<AppCalendar> find(String userId, String app, String key) {
		return list(userId, app).stream().filter(c -> c.key().equals(key)).findFirst();
	}

	/** Stores the name for when it's made in iCloud; nothing happens in iCloud now. */
	public AppCalendar name(String userId, String app, String key, String name) {
		synchronized (lock(userId, app, key)) {
			AppCalendar calendar = row(userId, app, key);
			jdbc.sql("UPDATE app_calendar SET name = ? WHERE id = ?").params(name, calendar.id()).update();
			return new AppCalendar(calendar.id(), app, key, name, calendar.url());
		}
	}

	/**
	 * The app's calendar for this key in the user's iCloud: the stored one if
	 * it still exists there, otherwise a new one.
	 */
	StoredCalendar ensure(Account account, Credentials credentials, String app, String key) {
		String userId = account.userId();
		synchronized (lock(userId, app, key)) {
			AppCalendar calendar = row(userId, app, key);
			if (calendar.url() != null) {
				Optional<StoredCalendar> synced = synced(userId, calendar.url());
				if (synced.isPresent()) return synced.get();
				// Not in the copy: maybe it isn't synced yet. iCloud itself decides.
				Optional<CalDav.RemoteCalendar> remote = caldav.calendars(credentials, account.homeUrl()).stream()
						.filter(c -> samePath(c.url(), calendar.url()))
						.findFirst();
				if (remote.isPresent()) return keep(userId, calendar, remote.get());
				log.info("Calendar {} of {} for {} is gone in iCloud; making a new one.", key, app, userId);
			}
			return make(account, credentials, calendar);
		}
	}

	/**
	 * After iCloud said the calendar is missing: a new one if it's really gone
	 * (iCloud's list decides), else the existing one.
	 */
	StoredCalendar replace(Account account, Credentials credentials, String app, String key) {
		String userId = account.userId();
		synchronized (lock(userId, app, key)) {
			AppCalendar calendar = row(userId, app, key);
			if (calendar.url() != null) {
				Optional<CalDav.RemoteCalendar> remote = caldav.calendars(credentials, account.homeUrl()).stream()
						.filter(c -> samePath(c.url(), calendar.url()))
						.findFirst();
				if (remote.isPresent()) return keep(userId, calendar, remote.get());
				log.info("Calendar {} of {} for {} was deleted in iCloud; making a new one.", key, app, userId);
			}
			return make(account, credentials, calendar);
		}
	}

	/** The key of the app's calendar with this URL; empty if it isn't one of the app's. */
	public Optional<String> keyOf(String userId, String app, String calendarUrl) {
		if (app == null) return Optional.empty();
		return list(userId, app).stream()
				.filter(c -> c.url() != null && samePath(c.url(), calendarUrl))
				.map(AppCalendar::key)
				.findFirst();
	}

	private StoredCalendar make(Account account, Credentials credentials, AppCalendar calendar) {
		String url = caldav.mkcalendar(credentials, account.homeUrl(), calendar.displayName());
		jdbc.sql("UPDATE app_calendar SET url = ? WHERE id = ?").params(url, calendar.id()).update();
		store.saveCalendar(account.userId(), new CalDav.RemoteCalendar(url, calendar.displayName(), null, true));
		return synced(account.userId(), url).orElseThrow();
	}

	/** Found in iCloud: its URL as iCloud lists it, and into the copy. */
	private StoredCalendar keep(String userId, AppCalendar calendar, CalDav.RemoteCalendar remote) {
		jdbc.sql("UPDATE app_calendar SET url = ? WHERE id = ?").params(remote.url(), calendar.id()).update();
		store.saveCalendar(userId, remote);
		return synced(userId, remote.url()).orElseThrow();
	}

	private Optional<StoredCalendar> synced(String userId, String url) {
		return store.calendars(userId).stream().filter(c -> samePath(c.url(), url)).findFirst();
	}

	/** The row for this key, added (without a name) if there's none yet. */
	private AppCalendar row(String userId, String app, String key) {
		Optional<AppCalendar> existing = find(userId, app, key);
		if (existing.isPresent()) return existing.get();
		jdbc.sql("INSERT INTO app_calendar (user_id, client_id, calendar_key) VALUES (?, ?, ?)")
				.params(userId, app, key)
				.update();
		return find(userId, app, key).orElseThrow();
	}

	private Object lock(String userId, String app, String key) {
		return locks.computeIfAbsent(userId + '\n' + app + '\n' + key, k -> new Object());
	}

	/** Same calendar: the same path (hosts and a trailing slash aside; Apple's paths are UUIDs, any case). */
	static boolean samePath(String a, String b) {
		return strip(URI.create(a).getRawPath()).equals(strip(URI.create(b).getRawPath()));
	}

	private static String strip(String path) {
		String p = path == null ? "" : path.toLowerCase(Locale.ROOT);
		return p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
	}
}
