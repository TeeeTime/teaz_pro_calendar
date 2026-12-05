package pro.teaz.calendar.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static pro.teaz.calendar.FakeICloud.event;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import pro.teaz.calendar.FakeICloud;
import pro.teaz.calendar.TestClock;

/**
 * Adding and changing events through {@code /api/entries}, against
 * {@link FakeICloud}: what iCloud receives, what the copy shows right after,
 * and everything that must be refused. Clock: Wednesday 2026-10-21, 12:00 in Berlin.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"prod", "test"})
@Import(TestClock.Config.class)
class EntryFlowTests {

	static final FakeICloud icloud;

	static {
		try {
			icloud = new FakeICloud();
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	@DynamicPropertySource
	static void useFakeICloud(DynamicPropertyRegistry registry) {
		registry.add("calendar.sample", () -> "false");
		registry.add("calendar.caldav-url", () -> icloud.url().toString());
	}

	@AfterAll
	static void stop() {
		icloud.close();
	}

	static final String WEEK = "/api/events?from=2026-10-19&to=2026-10-26";

	@Autowired
	MockMvc mvc;

	@Autowired
	JsonMapper json;

	@Autowired
	TestClock clock;

	@Autowired
	JdbcClient jdbc;

	@BeforeEach
	void reset() {
		jdbc.sql("DELETE FROM calendar_account").update();
		jdbc.sql("DELETE FROM app_calendar").update();
		icloud.reset();
		clock.set(LocalDateTime.of(2026, 10, 21, 12, 0));
		icloud.put("dentist", event("dentist", "Dentist", "LOCATION:Hauptstr. 5",
				"X-APPLE-STRUCTURED-LOCATION;VALUE=URI;X-TITLE=\"Hauptstr. 5\":geo:52.5,13.4",
				"DTSTART;TZID=Europe/Berlin:20261020T083000", "DTEND;TZID=Europe/Berlin:20261020T091500",
				"SEQUENCE:2", "URL:https://example.com/booking",
				"BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:Reminder", "TRIGGER:-PT30M", "END:VALARM"));
		icloud.put("standup", event("standup", "Standup", "DTSTART;TZID=Europe/Berlin:20261019T090000",
				"DTEND;TZID=Europe/Berlin:20261019T091500", "RRULE:FREQ=DAILY;COUNT=5"));
		icloud.put("invite", event("invite", "Kickoff", "DTSTART:20261022T080000Z", "DTEND:20261022T090000Z",
				"ORGANIZER:mailto:boss@example.com", "ATTENDEE:mailto:jordan@icloud.com"));
		icloud.putIn(FakeICloud.HOLIDAYS, "holiday", event("holiday", "Holiday", "DTSTART;VALUE=DATE:20261023",
				"DTEND;VALUE=DATE:20261024"));
	}

	/** The user in Calendar itself (its own Keycloak client). */
	private static JwtRequestPostProcessor user(String id) {
		return app(id, "calendar");
	}

	/** Another Teaz app acting for the user. */
	private static JwtRequestPostProcessor app(String id, String client) {
		return jwt().jwt(token -> token.subject(id).claim("azp", client));
	}

	private JsonNode body(ResultActions result) throws Exception {
		return json.readTree(result.andReturn().getResponse().getContentAsString());
	}

	private JsonNode read(String path, String userId) throws Exception {
		return body(mvc.perform(get(path).with(user(userId))).andExpect(status().isOk()));
	}

	private void connect(String userId) throws Exception {
		mvc.perform(put("/api/account").with(user(userId))
				.contentType(MediaType.APPLICATION_JSON)
				.content(json.writeValueAsString(Map.of("appleId", FakeICloud.APPLE_ID, "password", icloud.password()))))
			.andExpect(status().isOk());
	}

	private ResultActions send(MockHttpServletRequestBuilder request, String userId, Map<String, Object> body)
			throws Exception {
		return send(request, user(userId), body);
	}

	private ResultActions send(MockHttpServletRequestBuilder request, JwtRequestPostProcessor caller,
			Map<String, Object> body) throws Exception {
		return mvc.perform(request.with(caller).contentType(MediaType.APPLICATION_JSON)
				.content(json.writeValueAsString(body)));
	}

	private long calendarId(String name) throws Exception {
		for (JsonNode calendar : read("/api/entries/status", "a").path("calendars")) {
			if (calendar.path("name").asString().equals(name)) return calendar.path("id").asLong();
		}
		throw new AssertionError("No calendar " + name);
	}

	private JsonNode shown(String title) throws Exception {
		for (JsonNode event : read(WEEK, "a").path("events")) {
			if (event.path("title").asString().equals(title)) return event;
		}
		return null;
	}

	private static Map<String, Object> lunch() {
		Map<String, Object> body = new HashMap<>();
		body.put("title", "Lunch, with Sam; outside");
		body.put("location", "Park");
		body.put("notes", "Bring:\nblanket");
		body.put("start", "2026-10-23T12:00");
		body.put("end", "2026-10-23T13:30");
		return body;
	}

	@Test
	void statusSaysWhetherEventsCanBeAdded() throws Exception {
		JsonNode none = read("/api/entries/status", "a");
		assertThat(none.path("connected").asBoolean()).isFalse();
		assertThat(none.path("canWrite").asBoolean()).isFalse();
		assertThat(none.path("reason").asString()).isEqualTo("not-connected");

		connect("a");
		JsonNode connected = read("/api/entries/status", "a");
		assertThat(connected.path("connected").asBoolean()).isTrue();
		assertThat(connected.path("canWrite").asBoolean()).isTrue();
		assertThat(connected.path("reason").isNull()).isTrue();
		assertThat(connected.path("calendars").size()).isEqualTo(2);

		icloud.setPassword("qrst-uvwx-yzab-cdef");
		clock.advance(Duration.ofMinutes(1));
		mvc.perform(post("/api/account/sync").with(user("a"))).andExpect(status().isOk());
		JsonNode rejected = read("/api/entries/status", "a");
		assertThat(rejected.path("canWrite").asBoolean()).isFalse();
		assertThat(rejected.path("reason").asString()).isEqualTo("password-rejected");
	}

	@Test
	void addingAnEventWritesItToICloudAndShowsItRightAway() throws Exception {
		connect("a");
		JsonNode created = body(send(post("/api/entries"), "a", lunch()).andExpect(status().isCreated()));
		String uid = created.path("uid").asString();
		assertThat(uid).matches("[0-9A-F-]{36}");
		assertThat(created.path("calendarId").asLong()).isEqualTo(calendarId("Work"));
		assertThat(created.path("title").asString()).isEqualTo("Lunch, with Sam; outside");
		assertThat(created.path("notes").asString()).isEqualTo("Bring:\nblanket");
		assertThat(created.path("start").asString()).isEqualTo("2026-10-23T12:00:00+02:00");
		assertThat(created.path("end").asString()).isEqualTo("2026-10-23T13:30:00+02:00");
		assertThat(created.path("editable").asBoolean()).isTrue();

		String ics = icloud.ics(FakeICloud.WORK + uid + ".ics");
		assertThat(ics).contains("UID:" + uid, "SUMMARY:Lunch\\, with Sam\\; outside", "DESCRIPTION:Bring:\\nblanket",
				"DTSTART:20261023T100000Z", "DTEND:20261023T113000Z", "LOCATION:Park", "\r\n");

		JsonNode shown = shown("Lunch, with Sam; outside");
		assertThat(shown.path("uid").asString()).isEqualTo(uid);
		assertThat(shown.path("editable").asBoolean()).isTrue();
		assertThat(shown.path("location").asString()).isEqualTo("Park");

		// iCloud sent the ETag: the next sync has nothing to fetch.
		icloud.fetched.clear();
		clock.advance(Duration.ofMinutes(1));
		mvc.perform(post("/api/account/sync").with(user("a"))).andExpect(status().isOk());
		assertThat(icloud.fetched).isEmpty();
		List<String> titles = new java.util.ArrayList<>();
		read(WEEK, "a").path("events").forEach(e -> titles.add(e.path("title").asString()));
		assertThat(titles).containsOnlyOnce("Lunch, with Sam; outside");
	}

	@Test
	void withoutAnEtagFromICloudTheNextSyncFetchesIt() throws Exception {
		connect("a");
		icloud.sendEtagOnPut(false);
		String uid = body(send(post("/api/entries"), "a", lunch()).andExpect(status().isCreated())).path("uid").asString();
		icloud.fetched.clear();
		clock.advance(Duration.ofMinutes(1));
		mvc.perform(post("/api/account/sync").with(user("a"))).andExpect(status().isOk());
		assertThat(icloud.fetched).containsExactly(List.of(FakeICloud.WORK + uid + ".ics"));
		assertThat(shown("Lunch, with Sam; outside").path("editable").asBoolean()).isTrue();
	}

	@Test
	void addingAnAllDayEvent() throws Exception {
		connect("a");
		JsonNode created = body(send(post("/api/entries"), "a", Map.of("title", "Trip", "allDay", true,
				"start", "2026-10-24", "end", "2026-10-26", "calendarId", calendarId("Work")))
			.andExpect(status().isCreated()));
		assertThat(created.path("allDay").asBoolean()).isTrue();
		assertThat(created.path("start").asString()).isEqualTo("2026-10-24");
		assertThat(created.path("end").asString()).isEqualTo("2026-10-26");
		assertThat(icloud.ics(FakeICloud.WORK + created.path("uid").asString() + ".ics"))
				.contains("DTSTART;VALUE=DATE:20261024", "DTEND;VALUE=DATE:20261026");
		assertThat(shown("Trip").path("allDay").asBoolean()).isTrue();
	}

	@Test
	void changingAnEventKeepsEverythingElseOfIt() throws Exception {
		connect("a");
		JsonNode before = read("/api/entries/dentist", "a");
		assertThat(before.path("title").asString()).isEqualTo("Dentist");
		assertThat(before.path("location").asString()).isEqualTo("Hauptstr. 5");
		assertThat(before.path("editable").asBoolean()).isTrue();

		Map<String, Object> change = new HashMap<>(Map.of("title", "Dentist (check-up)", "location", "Hauptstr. 5",
				"notes", "Bring the card", "start", "2026-10-20T14:00:00+02:00", "end", "2026-10-20T14:30"));
		JsonNode changed = body(send(put("/api/entries/dentist"), "a", change).andExpect(status().isOk()));
		assertThat(changed.path("start").asString()).isEqualTo("2026-10-20T14:00:00+02:00");

		String ics = icloud.ics("dentist");
		assertThat(ics).contains("SUMMARY:Dentist (check-up)", "DESCRIPTION:Bring the card", "DTSTART:20261020T120000Z",
				"SEQUENCE:3", "URL:https://example.com/booking", "LOCATION:Hauptstr. 5",
				// Same location: Apple's map pin stays. The alarm keeps its own description.
				"X-APPLE-STRUCTURED-LOCATION", "BEGIN:VALARM", "DESCRIPTION:Reminder");
		assertThat(ics).doesNotContain("SUMMARY:Dentist\r\n", "TZID=Europe/Berlin:20261020T083000");
		assertThat(shown("Dentist (check-up)").path("start").asString()).isEqualTo("2026-10-20T14:00:00+02:00");

		// A new location drops the pin of the old one; no location removes it.
		change.put("location", "Marktplatz 1");
		send(put("/api/entries/dentist"), "a", change).andExpect(status().isOk());
		assertThat(icloud.ics("dentist")).contains("LOCATION:Marktplatz 1", "SEQUENCE:4")
				.doesNotContain("X-APPLE-STRUCTURED-LOCATION");
		change.remove("location");
		change.remove("notes");
		send(put("/api/entries/dentist"), "a", change).andExpect(status().isOk());
		assertThat(icloud.ics("dentist")).doesNotContain("LOCATION:", "DESCRIPTION:Bring").contains("DESCRIPTION:Reminder");
	}

	@Test
	void aChangeInICloudInTheMeantimeIsNotOverwritten() throws Exception {
		connect("a");
		icloud.put("dentist", event("dentist", "Dentist (moved by phone)",
				"DTSTART;TZID=Europe/Berlin:20261020T100000", "DTEND;TZID=Europe/Berlin:20261020T103000"));

		send(put("/api/entries/dentist"), "a", Map.of("title", "Dentist (from Teaz)", "start", "2026-10-20T14:00",
				"end", "2026-10-20T14:30")).andExpect(status().isConflict());
		assertThat(icloud.ics("dentist")).contains("Dentist (moved by phone)");
		// It synced: the copy shows iCloud's version, and trying again works.
		assertThat(shown("Dentist (moved by phone)")).isNotNull();
		send(put("/api/entries/dentist"), "a", Map.of("title", "Dentist (from Teaz)", "start", "2026-10-20T14:00",
				"end", "2026-10-20T14:30")).andExpect(status().isOk());
		assertThat(icloud.ics("dentist")).contains("Dentist (from Teaz)");
	}

	@Test
	void recurringEventsInvitationsAndReadOnlyCalendarsAreLeftAlone() throws Exception {
		connect("a");
		assertThat(shown("Standup").path("editable").asBoolean()).isFalse();
		assertThat(shown("Kickoff").path("editable").asBoolean()).isFalse();
		assertThat(shown("Holiday").path("editable").asBoolean()).isFalse();
		assertThat(shown("Dentist").path("editable").asBoolean()).isTrue();

		Map<String, Object> change = Map.of("title", "x", "start", "2026-10-22T10:00", "end", "2026-10-22T11:00");
		send(put("/api/entries/standup"), "a", change).andExpect(status().is(422));
		send(put("/api/entries/invite"), "a", change).andExpect(status().is(422));
		send(put("/api/entries/holiday"), "a", change).andExpect(status().is(422));
		Map<String, Object> intoHolidays = new HashMap<>(change);
		intoHolidays.put("calendarId", calendarId("Holidays"));
		send(post("/api/entries"), "a", intoHolidays).andExpect(status().is(422));
		// Moving between calendars isn't supported either.
		send(put("/api/entries/dentist"), "a", intoHolidays).andExpect(status().is(422));

		assertThat(icloud.ics("standup")).contains("SUMMARY:Standup");
		assertThat(icloud.work()).hasSize(3);
	}

	@Test
	void aRejectedPasswordStopsWritingAndAsksForANewOne() throws Exception {
		connect("a");
		icloud.setPassword("qrst-uvwx-yzab-cdef");
		send(post("/api/entries"), "a", lunch()).andExpect(status().isConflict());
		assertThat(read("/api/account", "a").path("passwordRejected").asBoolean()).isTrue();
		send(post("/api/entries"), "a", lunch()).andExpect(status().isConflict());
		assertThat(icloud.work()).hasSize(3);
	}

	@Test
	void usersOnlyReachTheirOwnEvents() throws Exception {
		connect("a");
		send(post("/api/entries"), "b", lunch()).andExpect(status().isConflict());
		mvc.perform(get("/api/entries/dentist").with(user("b"))).andExpect(status().isNotFound());
		send(put("/api/entries/dentist"), "b", lunch()).andExpect(status().isConflict());
		mvc.perform(get("/api/entries/nope").with(user("a"))).andExpect(status().isNotFound());
	}

	@Test
	void rejectsIncompleteOrImpossibleEvents() throws Exception {
		connect("a");
		Map<String, Object> noTitle = new HashMap<>(lunch());
		noTitle.put("title", "  ");
		send(post("/api/entries"), "a", noTitle).andExpect(status().isBadRequest());
		Map<String, Object> backwards = new HashMap<>(lunch());
		backwards.put("end", "2026-10-23T11:00");
		send(post("/api/entries"), "a", backwards).andExpect(status().isBadRequest());
		send(post("/api/entries"), "a", Map.of("title", "x", "allDay", true, "start", "2026-10-24", "end", "2026-10-24"))
			.andExpect(status().isBadRequest());
		send(post("/api/entries"), "a", Map.of("title", "x", "start", "tomorrow", "end", "2026-10-24T10:00"))
			.andExpect(status().isBadRequest());
		send(post("/api/entries"), "a", Map.of("title", "x", "start", "2026-10-24T10:00"))
			.andExpect(status().isBadRequest());
		Map<String, Object> elsewhere = new HashMap<>(lunch());
		elsewhere.put("calendarId", 999_999);
		send(post("/api/entries"), "a", elsewhere).andExpect(status().isNotFound());
		assertThat(icloud.work()).hasSize(3);
	}

	@Test
	void deletingAnEventRemovesItFromICloudAndTheCopy() throws Exception {
		connect("a");
		mvc.perform(delete("/api/entries/dentist").with(user("a"))).andExpect(status().isNoContent());
		assertThat(icloud.ics("dentist")).isNull();
		assertThat(shown("Dentist")).isNull();
		mvc.perform(get("/api/entries/dentist").with(user("a"))).andExpect(status().isNotFound());
		// The next sync doesn't bring it back.
		clock.advance(Duration.ofMinutes(1));
		mvc.perform(post("/api/account/sync").with(user("a"))).andExpect(status().isOk());
		assertThat(shown("Dentist")).isNull();
		mvc.perform(delete("/api/entries/dentist").with(user("a"))).andExpect(status().isNotFound());
	}

	@Test
	void anEventChangedInICloudInTheMeantimeIsNotDeleted() throws Exception {
		connect("a");
		icloud.put("dentist", event("dentist", "Dentist (moved by phone)",
				"DTSTART;TZID=Europe/Berlin:20261020T100000", "DTEND;TZID=Europe/Berlin:20261020T103000"));
		mvc.perform(delete("/api/entries/dentist").with(user("a"))).andExpect(status().isConflict());
		assertThat(icloud.ics("dentist")).contains("Dentist (moved by phone)");
		assertThat(shown("Dentist (moved by phone)")).isNotNull();
		mvc.perform(delete("/api/entries/dentist").with(user("a"))).andExpect(status().isNoContent());
		assertThat(icloud.ics("dentist")).isNull();
	}

	@Test
	void recurringEventsInvitationsAndReadOnlyCalendarsAreNotDeleted() throws Exception {
		connect("a");
		for (String uid : List.of("standup", "invite", "holiday")) {
			mvc.perform(delete("/api/entries/" + uid).with(user("a"))).andExpect(status().is(422));
		}
		assertThat(icloud.work()).hasSize(3);
		assertThat(shown("Holiday")).isNotNull();
	}

	@Test
	void anEventWithoutAnEtagYetIsSyncedBeforeItIsDeleted() throws Exception {
		connect("a");
		icloud.sendEtagOnPut(false);
		String uid = body(send(post("/api/entries"), "a", lunch()).andExpect(status().isCreated())).path("uid").asString();
		mvc.perform(delete("/api/entries/" + uid).with(user("a"))).andExpect(status().isNoContent());
		assertThat(icloud.ics(FakeICloud.WORK + uid + ".ics")).isNull();
		assertThat(shown("Lunch, with Sam; outside")).isNull();
	}

	// --- Other apps: their own calendars -------------------------------------------------------

	private static final JwtRequestPostProcessor FITNESS = app("a", "fitness");
	private static final JwtRequestPostProcessor STUDY = app("a", "study");

	private static Map<String, Object> workout(String key) {
		Map<String, Object> body = new HashMap<>(Map.of("title", "Leg day", "start", "2026-10-22T18:00",
				"end", "2026-10-22T19:00"));
		if (key != null) body.put("calendarKey", key);
		return body;
	}

	/** The path of the single calendar made so far. */
	private static String madeCalendar() {
		assertThat(icloud.made()).hasSize(1);
		return icloud.made().keySet().iterator().next();
	}

	@Test
	void anAppsEventsGoIntoItsOwnCalendarMadeWithTheFirstOne() throws Exception {
		connect("a");
		JsonNode status = body(mvc.perform(get("/api/entries/status").with(FITNESS)).andExpect(status().isOk()));
		assertThat(status.path("canWrite").asBoolean()).isTrue();

		// The name only: nothing in iCloud yet.
		JsonNode named = body(send(put("/api/calendars/default"), FITNESS, Map.of("name", "Sport")).andExpect(status().isOk()));
		assertThat(named.path("name").asString()).isEqualTo("Sport");
		assertThat(named.path("created").asBoolean()).isFalse();
		assertThat(icloud.made()).isEmpty();

		JsonNode created = body(send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated()));
		String calendar = madeCalendar();
		assertThat(calendar).matches(FakeICloud.HOME + "[0-9A-F-]{36}/");
		assertThat(icloud.made().get(calendar)).isEqualTo("Sport");
		String uid = created.path("uid").asString();
		assertThat(icloud.ics(calendar + uid + ".ics")).contains("SUMMARY:Leg day", "X-TEAZ-APP:fitness");
		assertThat(created.path("editable").asBoolean()).isTrue();

		// Shown in Calendar right away, in the new calendar.
		JsonNode week = read(WEEK, "a");
		long sport = -1;
		for (JsonNode c : week.path("calendars")) if (c.path("name").asString().equals("Sport")) sport = c.path("id").asLong();
		assertThat(shown("Leg day").path("calendarId").asLong()).isEqualTo(sport);

		// The next event goes into the same calendar; a sync changes nothing about that.
		clock.advance(Duration.ofMinutes(1));
		mvc.perform(post("/api/account/sync").with(user("a"))).andExpect(status().isOk());
		send(post("/api/entries"), FITNESS, workout("default")).andExpect(status().isCreated());
		assertThat(icloud.made()).hasSize(1);
		assertThat(icloud.in(calendar)).hasSize(2);
		JsonNode list = body(mvc.perform(get("/api/calendars").with(FITNESS)).andExpect(status().isOk()));
		assertThat(list.size()).isEqualTo(1);
		assertThat(list.get(0).path("created").asBoolean()).isTrue();
	}

	@Test
	void anAppCanHaveSeveralCalendarsNamedAfterItWithoutAName() throws Exception {
		connect("a");
		send(post("/api/entries"), STUDY, workout(null)).andExpect(status().isCreated());
		send(post("/api/entries"), STUDY, workout("lernplan")).andExpect(status().isCreated());
		send(put("/api/calendars/pruefungen"), STUDY, Map.of("name", "Prüfungen")).andExpect(status().isOk());
		send(post("/api/entries"), STUDY, workout("pruefungen")).andExpect(status().isCreated());
		assertThat(icloud.made().values()).containsExactly("study", "study – lernplan", "Prüfungen");
		assertThat(icloud.made().keySet()).doesNotHaveDuplicates();
	}

	@Test
	void aCalendarRenamedOnThePhoneKeepsItsNameAndItsEvents() throws Exception {
		connect("a");
		send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated());
		String calendar = madeCalendar();
		icloud.renameCalendar(calendar, "Training");
		clock.advance(Duration.ofMinutes(1));
		mvc.perform(post("/api/account/sync").with(user("a"))).andExpect(status().isOk());

		// A name set now is only stored; Calendar doesn't rename it in iCloud.
		send(put("/api/calendars/default"), FITNESS, Map.of("name", "Sport")).andExpect(status().isOk());
		send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated());
		assertThat(icloud.made()).containsExactly(Map.entry(calendar, "Training"));
		assertThat(icloud.in(calendar)).hasSize(2);
		List<String> names = new java.util.ArrayList<>();
		read(WEEK, "a").path("calendars").forEach(c -> names.add(c.path("name").asString()));
		assertThat(names).contains("Training").doesNotContain("Sport");
	}

	@Test
	void aCalendarDeletedInICloudIsMadeAgainWithTheNextEvent() throws Exception {
		connect("a");
		send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated());
		String first = madeCalendar();

		// Deleted on the phone, not synced yet: iCloud answers 404, a new one is made and the event goes there.
		icloud.deleteCalendar(first);
		JsonNode again = body(send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated()));
		assertThat(icloud.made()).hasSize(1).doesNotContainKey(first);
		String second = madeCalendar();
		assertThat(icloud.ics(second + again.path("uid").asString() + ".ics")).contains("SUMMARY:Leg day");

		// Deleted and synced: made again without trying the old one.
		icloud.deleteCalendar(second);
		clock.advance(Duration.ofMinutes(1));
		mvc.perform(post("/api/account/sync").with(user("a"))).andExpect(status().isOk());
		send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated());
		String third = madeCalendar();
		assertThat(third).isNotEqualTo(second);
		assertThat(icloud.in(third)).hasSize(1);
	}

	@Test
	void reconnectingTheSameAppleIdKeepsUsingTheAppsCalendar() throws Exception {
		connect("a");
		send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated());
		String calendar = madeCalendar();
		mvc.perform(delete("/api/account").with(user("a"))).andExpect(status().is2xxSuccessful());
		connect("a");
		send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated());
		assertThat(icloud.made()).containsOnlyKeys(calendar);
		assertThat(icloud.in(calendar)).hasSize(2);
	}

	@Test
	void anAppOnlyWritesInItsOwnCalendars() throws Exception {
		connect("a");
		String fitnessUid = body(send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated()))
			.path("uid").asString();
		String studyUid = body(send(post("/api/entries"), STUDY, workout(null)).andExpect(status().isCreated()))
			.path("uid").asString();
		assertThat(icloud.made()).hasSize(2);
		Map<String, Object> change = workout(null);
		change.put("title", "Changed");

		// Not into the user's calendars ...
		Map<String, Object> intoWork = workout(null);
		intoWork.put("calendarId", calendarId("Work"));
		send(post("/api/entries"), FITNESS, intoWork).andExpect(status().isBadRequest());
		// ... nor their events.
		JsonNode dentist = body(mvc.perform(get("/api/entries/dentist").with(FITNESS)).andExpect(status().isOk()));
		assertThat(dentist.path("editable").asBoolean()).isFalse();
		send(put("/api/entries/dentist"), FITNESS, change).andExpect(status().isForbidden());
		mvc.perform(delete("/api/entries/dentist").with(FITNESS)).andExpect(status().isForbidden());
		assertThat(icloud.ics("dentist")).contains("SUMMARY:Dentist");
		// Another app's events neither, also not with a token without a client.
		send(put("/api/entries/" + studyUid), FITNESS, change).andExpect(status().isForbidden());
		mvc.perform(delete("/api/entries/" + studyUid).with(FITNESS)).andExpect(status().isForbidden());
		mvc.perform(delete("/api/entries/" + fitnessUid).with(jwt().jwt(t -> t.subject("a"))))
			.andExpect(status().isForbidden());

		// Its own: changed and deleted. Moving it to another of its calendars isn't supported.
		send(put("/api/entries/" + fitnessUid), FITNESS, change).andExpect(status().isOk());
		send(put("/api/entries/" + fitnessUid), FITNESS, workout("other")).andExpect(status().is(422));
		mvc.perform(delete("/api/entries/" + fitnessUid).with(FITNESS)).andExpect(status().isNoContent());

		// The user may change everything, also in the apps' calendars.
		assertThat(read("/api/entries/" + studyUid, "a").path("editable").asBoolean()).isTrue();
		send(put("/api/entries/" + studyUid), "a", change).andExpect(status().isOk());
	}

	@Test
	void eachUserHasTheirOwnAppCalendars() throws Exception {
		connect("a");
		connect("b");
		send(post("/api/entries"), FITNESS, workout(null)).andExpect(status().isCreated());
		send(post("/api/entries"), app("b", "fitness"), workout(null)).andExpect(status().isCreated());
		assertThat(icloud.made()).hasSize(2);
		assertThat(body(mvc.perform(get("/api/calendars").with(app("c", "fitness")))).size()).isZero();
		send(post("/api/entries"), app("c", "fitness"), workout(null)).andExpect(status().isConflict());
	}

	@Test
	void rejectsWrongUseOfAppCalendars() throws Exception {
		connect("a");
		send(post("/api/entries"), "a", workout("default")).andExpect(status().isBadRequest());
		send(post("/api/entries"), FITNESS, workout("not a key!")).andExpect(status().isBadRequest());
		send(put("/api/calendars/default"), user("a"), Map.of("name", "Mine")).andExpect(status().isForbidden());
		mvc.perform(get("/api/calendars").with(user("a"))).andExpect(status().isForbidden());
		send(put("/api/calendars/default"), FITNESS, Map.of("name", " ")).andExpect(status().isBadRequest());
		send(put("/api/calendars/x y"), FITNESS, Map.of("name", "Sport")).andExpect(status().isBadRequest());
		assertThat(icloud.made()).isEmpty();
	}
}
