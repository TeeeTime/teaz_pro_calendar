package pro.teaz.calendar.caldav;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Made-up calendars for local dev, so the app works offline (like the mock
 * auth): two calendars around the current week, with overlapping meetings,
 * all-day and multi-day events, one across midnight and recurring ones with an
 * exception. Any Apple ID works; the password "wrong" is rejected, to try that
 * path. Events added or changed here are kept in memory until the backend
 * restarts; then the next sync drops them again (the sync token names the
 * run, so a restarted backend doesn't know it and compares everything).
 */
class SampleCalDav implements CalDav {

	static final String HOME = "sample:/calendars/";
	private static final String WORK = HOME + "work/";
	private static final String PRIVATE = HOME + "home/";
	// Shared with the account read-only: shown, but nothing can be added to it.
	private static final String HOLIDAYS = HOME + "holidays/";
	private static final String TOKEN_PREFIX = "sample:" + UUID.randomUUID() + ":";
	private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("'T'HHmmss");

	private final Clock clock;
	private final ZoneId zone;
	// Written events: calendar URL -> href -> resource, and the version each href was last written in.
	private final Map<String, Map<String, Resource>> written = new HashMap<>();
	private final Map<String, Integer> writtenIn = new HashMap<>();
	// Deleted events (made-up or written): href -> the version it was deleted in.
	private final Map<String, Integer> deletedIn = new HashMap<>();
	// Calendars made with mkcalendar: URL -> name.
	private final Map<String, String> created = new LinkedHashMap<>();
	private int version;

	SampleCalDav(Clock clock, ZoneId zone) {
		this.clock = clock;
		this.zone = zone;
	}

	@Override
	public String discover(Credentials credentials) {
		if ("wrong".equals(credentials.password())) throw new CalDavException.Unauthorized();
		return HOME;
	}

	@Override
	public synchronized List<RemoteCalendar> calendars(Credentials credentials, String homeUrl) {
		List<RemoteCalendar> calendars = new ArrayList<>(List.of(new RemoteCalendar(WORK, "Work", "#f59e0b", true),
				new RemoteCalendar(PRIVATE, "Home", "#10b981", true),
				new RemoteCalendar(HOLIDAYS, "Holidays", "#8b5cf6", false)));
		created.forEach((url, name) -> calendars.add(new RemoteCalendar(url, name, "#ec4899", true)));
		return calendars;
	}

	@Override
	public synchronized String mkcalendar(Credentials credentials, String homeUrl, String name) {
		String url = HOME + UUID.randomUUID().toString().toUpperCase(Locale.ROOT) + "/";
		created.put(url, name);
		return url;
	}

	@Override
	public synchronized Changes changes(Credentials credentials, String calendarUrl, String syncToken) {
		String token = TOKEN_PREFIX + version;
		if (syncToken != null) {
			if (!syncToken.startsWith(TOKEN_PREFIX)) throw new CalDavException.InvalidSyncToken();
			int since = Integer.parseInt(syncToken.substring(TOKEN_PREFIX.length()));
			Map<String, String> changed = new LinkedHashMap<>();
			all(calendarUrl).forEach((href, resource) -> {
				if (writtenIn.getOrDefault(href, 0) > since) changed.put(href, resource.etag());
			});
			Set<String> deleted = new HashSet<>();
			deletedIn.forEach((href, in) -> {
				if (in > since && href.startsWith("/calendars/" + calendarUrl.substring(HOME.length()))) deleted.add(href);
			});
			return new Changes(token, changed, deleted, false);
		}
		Map<String, String> all = new LinkedHashMap<>();
		all(calendarUrl).forEach((href, resource) -> all.put(href, resource.etag()));
		return new Changes(token, all, Set.of(), true);
	}

	@Override
	public synchronized List<Resource> fetch(Credentials credentials, String calendarUrl, Collection<String> hrefs) {
		Map<String, Resource> all = all(calendarUrl);
		return hrefs.stream().filter(all::containsKey).map(all::get).toList();
	}

	@Override
	public synchronized String put(Credentials credentials, String calendarUrl, String href, String ics, String etag) {
		if (!href.startsWith("/calendars/" + calendarUrl.substring(HOME.length()))) {
			throw new CalDavException("The event is not in this calendar.");
		}
		if (HOLIDAYS.equals(calendarUrl)) throw new CalDavException("iCloud answered 403.");
		if (!Set.of(WORK, PRIVATE).contains(calendarUrl) && !created.containsKey(calendarUrl)) {
			throw new CalDavException.Missing();
		}
		Resource current = all(calendarUrl).get(href);
		if (etag == null ? current != null : current == null || !etag.equals(current.etag())) {
			throw new CalDavException.Conflict();
		}
		version++;
		String newEtag = "\"w" + version + "\"";
		written.computeIfAbsent(calendarUrl, url -> new LinkedHashMap<>()).put(href, new Resource(href, newEtag, ics));
		writtenIn.put(href, version);
		deletedIn.remove(href);
		return newEtag;
	}

	@Override
	public synchronized void delete(Credentials credentials, String calendarUrl, String href, String etag) {
		if (HOLIDAYS.equals(calendarUrl)) throw new CalDavException("iCloud answered 403.");
		Resource current = all(calendarUrl).get(href);
		if (current == null) return;
		if (!current.etag().equals(etag)) throw new CalDavException.Conflict();
		version++;
		written.getOrDefault(calendarUrl, new HashMap<>()).remove(href);
		writtenIn.remove(href);
		deletedIn.put(href, version);
	}

	/** The made-up events with what was written over them. */
	private Map<String, Resource> all(String calendarUrl) {
		Map<String, Resource> all = new LinkedHashMap<>();
		resources(calendarUrl).forEach((href, ics) -> all.put(href, new Resource(href, "\"1\"", ics)));
		all.putAll(written.getOrDefault(calendarUrl, Map.of()));
		all.keySet().removeAll(deletedIn.keySet());
		return all;
	}

	@Override
	public boolean sample() {
		return true;
	}

	/** href to .ics, relative to this week's Monday. */
	private Map<String, String> resources(String calendarUrl) {
		LocalDate monday = LocalDate.now(clock.withZone(zone)).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
		Map<String, String> events = new LinkedHashMap<>();
		if (WORK.equals(calendarUrl)) {
			LocalDate thursday = monday.plusDays(3);
			events.put("standup", timed("standup", "Standup", null, monday, "09:00", monday, "09:15",
					"RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR",
					"EXDATE;TZID=" + zone.getId() + ":" + DATE.format(monday.plusDays(2)) + TIME.format(LocalTime.of(9, 0)))
					+ override("standup", "Standup (moved)", thursday, "09:00", "09:40", "10:10"));
			events.put("review", timed("review", "Design review", "Room 2", monday.plusDays(1), "10:00", monday.plusDays(1), "11:30"));
			events.put("customer", timed("customer", "Customer call", null, monday.plusDays(1), "10:30", monday.plusDays(1), "12:00"));
			events.put("one-on-one", timed("one-on-one", "1:1 with Sam", null, monday.plusDays(1), "11:00", monday.plusDays(1), "11:30"));
			events.put("workshop", timed("workshop", "Workshop", "Room 4", monday.plusDays(2), "13:00", monday.plusDays(2), "17:00"));
			events.put("planning", timed("planning", "Sprint planning", null, thursday, "14:00", thursday, "15:30"));
			events.put("retro", timed("retro", "Retro", null, monday.plusDays(4), "15:00", monday.plusDays(4), "16:00"));
			events.put("offsite", allDay("offsite", "Team offsite", monday.plusDays(9), monday.plusDays(11), null));
		} else if (PRIVATE.equals(calendarUrl)) {
			events.put("gym", timed("gym", "Gym", null, monday, "18:00", monday, "19:30", "RRULE:FREQ=WEEKLY;BYDAY=MO,TH"));
			events.put("run", timed("run", "Morning run", null, monday.plusDays(1), "07:00", monday.plusDays(1), "07:45"));
			events.put("dentist", timed("dentist", "Dentist", "Hauptstr. 5", monday.plusDays(2), "08:30", monday.plusDays(2), "09:15"));
			events.put("dinner", timed("dinner", "Dinner with friends", null, monday.plusDays(4), "19:30", monday.plusDays(4), "22:30"));
			events.put("concert", timed("concert", "Concert", "Columbiahalle", monday.plusDays(5), "21:00", monday.plusDays(6), "01:30"));
			events.put("trip", allDay("trip", "Weekend trip", monday.plusDays(5), monday.plusDays(7), null));
			events.put("birthday", allDay("birthday", "Mom's birthday", monday.plusDays(2), monday.plusDays(3), "RRULE:FREQ=YEARLY"));
		} else if (HOLIDAYS.equals(calendarUrl)) {
			events.put("holiday", allDay("holiday", "Public holiday", monday.plusDays(14), monday.plusDays(15), null));
		}
		Map<String, String> byHref = new LinkedHashMap<>();
		events.forEach((name, ics) -> byHref.put("/calendars/" + calendarUrl.substring(HOME.length()) + name + ".ics",
				calendar(ics)));
		return byHref;
	}

	private String timed(String uid, String title, String location, LocalDate startDay, String start, LocalDate endDay,
			String end, String... extra) {
		StringBuilder event = new StringBuilder("BEGIN:VEVENT\r\nUID:" + uid + "@sample\r\nSUMMARY:" + title + "\r\n");
		if (location != null) event.append("LOCATION:").append(location).append("\r\n");
		event.append("DTSTART;TZID=").append(zone.getId()).append(':').append(local(startDay, start)).append("\r\n");
		event.append("DTEND;TZID=").append(zone.getId()).append(':').append(local(endDay, end)).append("\r\n");
		for (String line : extra) event.append(line).append("\r\n");
		return event.append("END:VEVENT\r\n").toString();
	}

	/** The occurrence of {@code uid} on {@code day} at {@code original}, moved to start..end. */
	private String override(String uid, String title, LocalDate day, String original, String start, String end) {
		return "BEGIN:VEVENT\r\nUID:" + uid + "@sample\r\nSUMMARY:" + title + "\r\n"
				+ "RECURRENCE-ID;TZID=" + zone.getId() + ":" + local(day, original) + "\r\n"
				+ "DTSTART;TZID=" + zone.getId() + ":" + local(day, start) + "\r\n"
				+ "DTEND;TZID=" + zone.getId() + ":" + local(day, end) + "\r\n"
				+ "END:VEVENT\r\n";
	}

	private static String allDay(String uid, String title, LocalDate start, LocalDate endExclusive, String rule) {
		return "BEGIN:VEVENT\r\nUID:" + uid + "@sample\r\nSUMMARY:" + title + "\r\n"
				+ "DTSTART;VALUE=DATE:" + DATE.format(start) + "\r\n"
				+ "DTEND;VALUE=DATE:" + DATE.format(endExclusive) + "\r\n"
				+ (rule == null ? "" : rule + "\r\n")
				+ "END:VEVENT\r\n";
	}

	private static String local(LocalDate day, String time) {
		return DATE.format(day) + TIME.format(LocalTime.parse(time));
	}

	private static String calendar(String events) {
		return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Teaz//Calendar sample//EN\r\n" + events + "END:VCALENDAR\r\n";
	}
}
