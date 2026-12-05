package pro.teaz.calendar.event;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import pro.teaz.calendar.security.CurrentUser;
import pro.teaz.calendar.sync.AppCalendars;

/**
 * Other Teaz apps' own calendars (see AppCalendars): which ones an app has,
 * and the name a calendar should get when it's made in iCloud. Only for other
 * apps; Calendar itself has none.
 */
@RestController
@RequestMapping("/api/calendars")
class AppCalendarController {

	static final int MAX_NAME = 255;

	/**
	 * @param name    the name it gets (or got) in iCloud when it's made; renaming it there doesn't change this
	 * @param created whether it exists in iCloud yet (it's made with its first event)
	 */
	record AppCalendarJson(String key, String name, boolean created) {
	}

	record NameInput(String name) {
	}

	private final AppCalendars calendars;
	private final CurrentUser currentUser;

	AppCalendarController(AppCalendars calendars, CurrentUser currentUser) {
		this.calendars = calendars;
		this.currentUser = currentUser;
	}

	@GetMapping
	List<AppCalendarJson> list() {
		return calendars.list(currentUser.id(), app()).stream().map(AppCalendarController::json).toList();
	}

	/** Only stores the name; nothing is made in iCloud. A calendar that exists there keeps its name. */
	@PutMapping("/{key}")
	AppCalendarJson name(@PathVariable String key, @RequestBody NameInput input) {
		String app = app();
		if (!AppCalendars.validKey(key)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, EntryController.BAD_KEY);
		String name = input == null || input.name() == null ? null : input.name().strip();
		if (name == null || name.isEmpty()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give the calendar a name.");
		}
		if (name.length() > MAX_NAME) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "\"name\" is longer than " + MAX_NAME + " characters.");
		}
		return json(calendars.name(currentUser.id(), app, key, name));
	}

	private String app() {
		String app = currentUser.app();
		if (app == null) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only other Teaz apps have their own calendars.");
		}
		return app;
	}

	private static AppCalendarJson json(AppCalendars.AppCalendar calendar) {
		return new AppCalendarJson(calendar.key(), calendar.displayName(), calendar.url() != null);
	}
}
