package pro.teaz.calendar.event;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import pro.teaz.calendar.CalendarProperties;
import pro.teaz.calendar.security.CurrentUser;
import pro.teaz.calendar.sync.AppCalendars;
import pro.teaz.calendar.sync.EventWrites;
import pro.teaz.calendar.sync.Ics;

/**
 * Adding, changing and deleting events in the user's iCloud calendar, for this
 * app and for other Teaz apps (cross-origin from {@code calendar.cors.allowed-origins}).
 * Other apps write into their own calendars ({@code calendarKey}, see
 * AppCalendars) and may only change and delete the events in them.
 * See the README's API section.
 */
@RestController
@RequestMapping("/api/entries")
class EntryController {

	static final int MAX_TITLE = 255;
	static final int MAX_LOCATION = 500;
	static final int MAX_NOTES = 5000;

	/**
	 * Whether events can be added right now.
	 *
	 * @param canWrite  false: see {@code reason}
	 * @param reason    {@code not-connected}, {@code password-rejected} or {@code no-writable-calendar}; null
	 *                  when {@code canWrite}
	 * @param calendars the user's calendars; events go into those that are {@code writable}
	 */
	record Status(boolean connected, boolean canWrite, String reason, List<EventController.Calendar> calendars) {
	}

	/**
	 * What a caller sends to add or change an event.
	 *
	 * @param calendarId  Calendar itself: where to add it; null: the first writable calendar. On a change: null
	 *                    or the same. Not for other apps.
	 * @param calendarKey other apps: which of their own calendars; null: {@code default}. On a change: null or
	 *                    the same.
	 * @param allDay     start and end are days ({@code 2026-10-23}), end the day after the last one; otherwise
	 *                   times, {@code 2026-10-23T09:30} in calendar.timezone or with an offset
	 */
	record Input(Long calendarId, String calendarKey, String title, String location, String notes, Boolean allDay, String start,
			String end) {
	}

	/**
	 * An event; times formatted like in {@link EventController.Event}.
	 *
	 * @param editable whether the asking app may change and delete it
	 * @param addedBy  the Teaz app that added it (its Keycloak client id); null for the user's own events
	 */
	record Entry(String uid, long calendarId, String title, String location, String notes, boolean allDay, String start,
			String end, boolean editable, String addedBy) {
	}

	private final EventWrites writes;
	private final CurrentUser currentUser;
	private final CalendarProperties properties;

	EntryController(EventWrites writes, CurrentUser currentUser, CalendarProperties properties) {
		this.writes = writes;
		this.currentUser = currentUser;
		this.properties = properties;
	}

	@GetMapping("/status")
	Status status() {
		EventWrites.Access access = writes.access(currentUser.id(), currentUser.app());
		return new Status(access.blocked() != EventWrites.Blocked.NOT_CONNECTED, access.blocked() == null,
				access.blocked() == null ? null : access.blocked().code(),
				access.calendars().stream()
						.map(c -> new EventController.Calendar(c.id(), c.name(), c.color(), c.writable()))
						.toList());
	}

	@GetMapping("/{uid}")
	Entry get(@PathVariable String uid) {
		return json(writes.find(currentUser.id(), currentUser.app(), uid));
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	Entry create(@RequestBody Input input) {
		return json(writes.create(currentUser.id(), currentUser.app(), input.calendarId(), key(input), draft(input)));
	}

	/** Replaces title, location, notes and times (a missing location or notes removes it). */
	@PutMapping("/{uid}")
	Entry update(@PathVariable String uid, @RequestBody Input input) {
		return json(writes.update(currentUser.id(), currentUser.app(), uid, input.calendarId(), key(input),
				draft(input)));
	}

	@DeleteMapping("/{uid}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void delete(@PathVariable String uid) {
		writes.delete(currentUser.id(), currentUser.app(), uid);
	}

	private static String key(Input input) {
		if (input.calendarKey() != null && !AppCalendars.validKey(input.calendarKey())) throw badRequest(BAD_KEY);
		return input.calendarKey();
	}

	static final String BAD_KEY = "\"calendarKey\" must be 1 to 64 letters, digits, '.', '_' or '-'.";

	private Ics.Draft draft(Input input) {
		String title = text(input.title(), MAX_TITLE, "title");
		if (title == null) throw badRequest("Give the event a title.");
		String location = text(input.location(), MAX_LOCATION, "location");
		String notes = text(input.notes(), MAX_NOTES, "notes");
		if (input.start() == null || input.end() == null) throw badRequest("\"start\" and \"end\" are required.");
		boolean allDay = Boolean.TRUE.equals(input.allDay());
		ZoneId zone = properties.timezone();
		Instant start;
		Instant end;
		if (allDay) {
			LocalDate first = day(input.start(), "start");
			LocalDate after = day(input.end(), "end");
			if (!after.isAfter(first)) throw badRequest("\"end\" is the day after the last one, so after \"start\".");
			start = first.atStartOfDay(zone).toInstant();
			end = after.atStartOfDay(zone).toInstant();
		} else {
			start = time(input.start(), "start", zone);
			end = time(input.end(), "end", zone);
			if (end.isBefore(start)) throw badRequest("\"end\" must not be before \"start\".");
		}
		return new Ics.Draft(title, location, notes, allDay, start, end);
	}

	/** Trimmed; null when empty. */
	private static String text(String value, int max, String field) {
		if (value == null || value.isBlank()) return null;
		String text = value.strip();
		if (text.length() > max) throw badRequest("\"" + field + "\" is longer than " + max + " characters.");
		return text;
	}

	private static LocalDate day(String value, String field) {
		try {
			return LocalDate.parse(value);
		} catch (DateTimeParseException e) {
			throw badRequest("\"" + field + "\" must be a day like 2026-10-23 for an all-day event.");
		}
	}

	private static Instant time(String value, String field, ZoneId zone) {
		try {
			return OffsetDateTime.parse(value).toInstant();
		} catch (DateTimeParseException withoutOffset) {
			try {
				return LocalDateTime.parse(value).atZone(zone).toInstant();
			} catch (DateTimeParseException e) {
				throw badRequest("\"" + field + "\" must be a time like 2026-10-23T09:30.");
			}
		}
	}

	private Entry json(EventWrites.Entry entry) {
		ZoneId zone = properties.timezone();
		return new Entry(entry.uid(), entry.calendarId(), entry.title(), entry.location(), entry.notes(),
				entry.allDay(), EventController.format(entry.start(), entry.allDay(), zone),
				EventController.format(entry.end(), entry.allDay(), zone), entry.editable(), entry.addedBy());
	}

	private static ResponseStatusException badRequest(String detail) {
		return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail);
	}
}
