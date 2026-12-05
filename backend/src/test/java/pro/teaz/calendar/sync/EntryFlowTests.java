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

	@Test
	void otherAppsOnlyChangeAndDeleteTheEventsTheyAdded() throws Exception {
		connect("a");
		JwtRequestPostProcessor portal = app("a", "portal");
		JsonNode created = body(send(post("/api/entries"), portal, lunch()).andExpect(status().isCreated()));
		String uid = created.path("uid").asString();
		assertThat(created.path("addedBy").asString()).isEqualTo("portal");
		assertThat(created.path("editable").asBoolean()).isTrue();
		assertThat(icloud.ics(FakeICloud.WORK + uid + ".ics")).contains("X-TEAZ-APP:portal");

		// The user's own events: readable, but protected.
		JsonNode dentist = body(mvc.perform(get("/api/entries/dentist").with(portal)).andExpect(status().isOk()));
		assertThat(dentist.path("editable").asBoolean()).isFalse();
		assertThat(dentist.path("addedBy").isNull()).isTrue();
		Map<String, Object> change = Map.of("title", "x", "start", "2026-10-22T10:00", "end", "2026-10-22T11:00");
		send(put("/api/entries/dentist"), portal, change).andExpect(status().isForbidden());
		mvc.perform(delete("/api/entries/dentist").with(portal)).andExpect(status().isForbidden());
		assertThat(icloud.ics("dentist")).contains("SUMMARY:Dentist");

		// Another app's events are protected the same way, also from a token without a client.
		JwtRequestPostProcessor shopping = app("a", "shopping");
		JwtRequestPostProcessor anonymous = jwt().jwt(token -> token.subject("a"));
		assertThat(body(mvc.perform(get("/api/entries/" + uid).with(shopping))).path("editable").asBoolean()).isFalse();
		send(put("/api/entries/" + uid), shopping, change).andExpect(status().isForbidden());
		mvc.perform(delete("/api/entries/" + uid).with(shopping)).andExpect(status().isForbidden());
		mvc.perform(delete("/api/entries/dentist").with(anonymous)).andExpect(status().isForbidden());

		// The app changes its own event; it stays the app's.
		send(put("/api/entries/" + uid), portal, change).andExpect(status().isOk());
		assertThat(icloud.ics(FakeICloud.WORK + uid + ".ics")).contains("SUMMARY:x", "X-TEAZ-APP:portal");
		// The user may change it too, in Calendar.
		JsonNode asUser = read("/api/entries/" + uid, "a");
		assertThat(asUser.path("editable").asBoolean()).isTrue();
		assertThat(asUser.path("addedBy").asString()).isEqualTo("portal");

		mvc.perform(delete("/api/entries/" + uid).with(portal)).andExpect(status().isNoContent());
		assertThat(icloud.ics(FakeICloud.WORK + uid + ".ics")).isNull();
	}
}
