package pro.teaz.calendar.security;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"prod", "test"})
class SecurityConfigTests {

	@Autowired
	MockMvc mvc;

	@Test
	void rejectsRequestWithoutToken() throws Exception {
		mvc.perform(get("/api/account")).andExpect(status().isUnauthorized());
		mvc.perform(get("/api/events?from=2026-10-19&to=2026-10-26")).andExpect(status().isUnauthorized());
		mvc.perform(get("/api/events/today")).andExpect(status().isUnauthorized());
	}

	@Test
	void anyLoggedInUserMayUseIt() throws Exception {
		mvc.perform(get("/api/account").with(jwt())).andExpect(status().isOk());
		mvc.perform(get("/api/events?from=2026-10-19&to=2026-10-26").with(jwt())).andExpect(status().isOk());
	}

	@Test
	void otherAppsMayAddChangeAndDeleteEventsCrossOrigin() throws Exception {
		for (String[] call : new String[][] {{"/api/entries/status", "GET"}, {"/api/entries", "POST"},
				{"/api/entries/ABC-123", "PUT"}, {"/api/entries/ABC-123", "DELETE"}, {"/api/calendars", "GET"},
				{"/api/calendars/default", "PUT"}}) {
			mvc.perform(options(call[0])
					.header("Origin", "https://portal.teaz.pro")
					.header("Access-Control-Request-Method", call[1])
					.header("Access-Control-Request-Headers", "Authorization, Content-Type"))
				.andExpect(status().isOk())
				.andExpect(header().string("Access-Control-Allow-Origin", "https://portal.teaz.pro"));
		}
		mvc.perform(options("/api/entries")
				.header("Origin", "https://evil.example")
				.header("Access-Control-Request-Method", "POST"))
			.andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
		mvc.perform(get("/api/entries/status")).andExpect(status().isUnauthorized());
	}

	@Test
	void onlyTheSharedEndpointsAreSharedCrossOrigin() throws Exception {
		mvc.perform(options("/api/events/today")
				.header("Origin", "https://portal.teaz.pro")
				.header("Access-Control-Request-Method", "GET")
				.header("Access-Control-Request-Headers", "Authorization"))
			.andExpect(status().isOk())
			.andExpect(header().string("Access-Control-Allow-Origin", "https://portal.teaz.pro"));

		mvc.perform(options("/api/events")
				.header("Origin", "https://portal.teaz.pro")
				.header("Access-Control-Request-Method", "GET"))
			.andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
		mvc.perform(options("/api/account")
				.header("Origin", "https://portal.teaz.pro")
				.header("Access-Control-Request-Method", "GET"))
			.andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
		mvc.perform(options("/api/events/today")
				.header("Origin", "https://evil.example")
				.header("Access-Control-Request-Method", "GET"))
			.andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
	}

	/**
	 * Calendar's own page behind Traefik: the browser sends its Origin
	 * (https://calendar.teaz.pro) also same-origin on a POST, while the backend
	 * itself is reached over plain http. With the forwarded headers it must
	 * still be seen as same-origin, not rejected as a foreign CORS request.
	 */
	@Test
	void calendarsOwnPageBehindTheProxyMayAddEvents() throws Exception {
		mvc.perform(post("/api/entries")
				.with(jwt().jwt(token -> token.subject("proxy-user").claim("azp", "calendar")))
				.with(request -> {
					request.setScheme("http");
					request.setServerName("calendar.teaz.pro");
					request.setServerPort(80);
					return request;
				})
				.header("Host", "calendar.teaz.pro")
				.header("Origin", "https://calendar.teaz.pro")
				.header("X-Forwarded-Proto", "https")
				.header("X-Forwarded-Host", "calendar.teaz.pro")
				.header("X-Forwarded-Port", "443")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"title\":\"x\",\"start\":\"2026-10-23T10:00\",\"end\":\"2026-10-23T11:00\"}"))
			// Not connected to iCloud: 409 from the endpoint itself, not 403 from the CORS check.
			.andExpect(status().isConflict());
	}
}
