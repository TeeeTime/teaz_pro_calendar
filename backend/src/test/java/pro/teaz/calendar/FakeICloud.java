package pro.teaz.calendar;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * A small CalDAV server on localhost that answers like iCloud: Basic auth, a
 * redirect on the entry point, the principal and calendar home (absolute, as
 * on Apple's partition hosts), a calendar with events plus a reminders list
 * and the scheduling inbox that must be skipped, sync-collection with tokens,
 * calendar-multiget, PUT with If-Match / If-None-Match and DELETE with If-Match. Two calendars:
 * "Work", whose content tests change, and "Holidays", shared read-only.
 * MKCALENDAR adds more, which can be renamed and deleted as on the iPhone.
 */
public class FakeICloud implements AutoCloseable {

	public static final String APPLE_ID = "jordan@icloud.com";
	public static final String HOME = "/p07/123/calendars/";
	public static final String WORK = HOME + "work/";
	public static final String HOLIDAYS = HOME + "holidays/";
	private static final Set<String> CALENDARS = Set.of(WORK, HOLIDAYS);

	private static final Pattern TOKEN = Pattern.compile("<d:sync-token>(.*?)</d:sync-token>");
	private static final Pattern HREF = Pattern.compile("<d:href>(.*?)</d:href>");
	private static final Pattern DISPLAYNAME = Pattern.compile("<d:displayname>(.*?)</d:displayname>");

	private record Stored(String etag, String ics) {
	}

	private record Change(int version, String href) {
	}

	private final HttpServer server;
	private final Map<String, Stored> resources = new LinkedHashMap<>();
	private final List<Change> changes = new ArrayList<>();
	/** Calendars made with MKCALENDAR: path to name, in order. */
	private final Map<String, String> made = new LinkedHashMap<>();
	private int version;
	private int oldestToken;
	private String password;
	private Integer failNext;
	private boolean sendEtag;
	/** The hrefs of each calendar-multiget, to check that only changes are fetched. */
	public final List<List<String>> fetched = new ArrayList<>();

	public FakeICloud() throws IOException {
		server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		server.createContext("/", this::handle);
		server.start();
		reset();
	}

	public URI url() {
		return URI.create("http://localhost:" + server.getAddress().getPort() + "/");
	}

	public synchronized void reset() {
		resources.clear();
		changes.clear();
		made.clear();
		fetched.clear();
		version = 0;
		oldestToken = 0;
		password = "abcd-efgh-ijkl-mnop";
		failNext = null;
		sendEtag = true;
	}

	/** Whether a PUT answers with the new ETag; iCloud doesn't always. */
	public synchronized void sendEtagOnPut(boolean send) {
		sendEtag = send;
	}

	/** The stored .ics of {@code work/<name>.ics}, or null. */
	public synchronized String ics(String name) {
		Stored stored = resources.get(name.startsWith("/") ? name : WORK + name + ".ics");
		return stored == null ? null : stored.ics();
	}

	/** Every stored resource of "Work", by href. */
	public synchronized Map<String, String> work() {
		Map<String, String> work = new LinkedHashMap<>();
		resources.forEach((href, stored) -> {
			if (href.startsWith(WORK)) work.put(href, stored.ics());
		});
		return work;
	}

	/** The calendars made with MKCALENDAR: path to name. */
	public synchronized Map<String, String> made() {
		return new LinkedHashMap<>(made);
	}

	/** As on the iPhone: the calendar and its events are gone. */
	public synchronized void deleteCalendar(String path) {
		made.remove(path);
		resources.keySet().removeIf(href -> href.startsWith(path));
	}

	public synchronized void renameCalendar(String path, String name) {
		made.replace(path, name);
	}

	/** The stored resources of a calendar, by href. */
	public synchronized Map<String, String> in(String calendar) {
		Map<String, String> in = new LinkedHashMap<>();
		resources.forEach((href, stored) -> {
			if (href.startsWith(calendar)) in.put(href, stored.ics());
		});
		return in;
	}

	private boolean isCalendar(String path) {
		return CALENDARS.contains(path) || made.containsKey(path);
	}

	/** The calendar a resource would be in, if it can be written: Work and the made ones. */
	private boolean writable(String calendar) {
		return calendar.equals(WORK) || made.containsKey(calendar);
	}

	private static String parent(String href) {
		return href.substring(0, href.lastIndexOf('/') + 1);
	}

	public synchronized void setPassword(String password) {
		this.password = password;
	}

	public synchronized String password() {
		return password;
	}

	/** Adds or changes {@code work/<name>.ics}. */
	public synchronized void put(String name, String... events) {
		putIn(WORK, name, events);
	}

	/** Adds or changes {@code <name>.ics} in a calendar. */
	public synchronized void putIn(String calendar, String name, String... events) {
		String href = calendar + name + ".ics";
		version++;
		resources.put(href, new Stored("\"etag-" + version + "\"", calendar(events)));
		changes.add(new Change(version, href));
	}

	public synchronized void remove(String name) {
		String href = WORK + name + ".ics";
		version++;
		resources.remove(href);
		changes.add(new Change(version, href));
	}

	/** Every sync token handed out so far stops working, as when Apple expires them. */
	public synchronized void expireTokens() {
		oldestToken = version + 1;
	}

	/** Removes an event without it showing up in any sync token's changes. */
	public synchronized void removeSilently(String name) {
		resources.remove(WORK + name + ".ics");
	}

	/** The next request is answered with this status (429, 503, ...). */
	public synchronized void failNext(int status) {
		failNext = status;
	}

	public static String event(String uid, String title, String... lines) {
		return "BEGIN:VEVENT\r\nUID:" + uid + "\r\nSUMMARY:" + title + "\r\n" + String.join("\r\n", lines)
				+ "\r\nEND:VEVENT\r\n";
	}

	private static String calendar(String... events) {
		return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Apple Inc.//iCloud//EN\r\n" + String.join("", events)
				+ "END:VCALENDAR\r\n";
	}

	private synchronized void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			if (failNext != null) {
				int status = failNext;
				failNext = null;
				send(exchange, status, "");
				return;
			}
			String expected = "Basic " + Base64.getEncoder().encodeToString(
					(APPLE_ID + ":" + password).getBytes(StandardCharsets.UTF_8));
			if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
				send(exchange, 401, "");
				return;
			}
			String method = exchange.getRequestMethod();
			String path = exchange.getRequestURI().getPath();
			if (method.equals("PROPFIND") && path.equals("/")) {
				exchange.getResponseHeaders().add("Location", "/entry/");
				send(exchange, 301, "");
			} else if (method.equals("PROPFIND") && path.equals("/entry/")) {
				send(exchange, 207, multistatus(response("/entry/",
						"<d:current-user-principal><d:href>/123/principal/</d:href></d:current-user-principal>")));
			} else if (method.equals("PROPFIND") && path.equals("/123/principal/")) {
				send(exchange, 207, multistatus(response("/123/principal/", "<c:calendar-home-set><d:href>"
						+ url().resolve(HOME) + "</d:href></c:calendar-home-set>")));
			} else if (method.equals("PROPFIND") && path.equals(HOME)) {
				send(exchange, 207, multistatus(
						response(HOME, "<d:resourcetype><d:collection/></d:resourcetype>"),
						response(HOME + "inbox/", "<d:resourcetype><d:collection/><c:schedule-inbox/></d:resourcetype>"),
						response(WORK, "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>"
								+ "<d:displayname>Work</d:displayname><a:calendar-color>#1BADF8FF</a:calendar-color>"
								+ "<c:supported-calendar-component-set><c:comp name=\"VEVENT\"/></c:supported-calendar-component-set>"
								+ "<d:current-user-privilege-set><d:privilege><d:read/></d:privilege>"
								+ "<d:privilege><d:write/></d:privilege></d:current-user-privilege-set>"),
						response(HOLIDAYS, "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>"
								+ "<d:displayname>Holidays</d:displayname>"
								+ "<d:current-user-privilege-set><d:privilege><d:read/></d:privilege></d:current-user-privilege-set>"),
						response(HOME + "reminders/", "<d:resourcetype><d:collection/><c:calendar/></d:resourcetype>"
								+ "<d:displayname>Reminders</d:displayname>"
								+ "<c:supported-calendar-component-set><c:comp name=\"VTODO\"/></c:supported-calendar-component-set>"))
						.replace("</d:multistatus>", madeResponses() + "</d:multistatus>"));
			} else if (method.equals("MKCALENDAR") && path.startsWith(HOME) && path.endsWith("/")
					&& path.indexOf('/', HOME.length()) == path.length() - 1) {
				if (isCalendar(path)) {
					send(exchange, 405, "");
				} else {
					Matcher name = DISPLAYNAME.matcher(body);
					made.put(path, name.find() ? name.group(1).replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&") : "");
					send(exchange, 201, "");
				}
			} else if (method.equals("REPORT") && isCalendar(path) && body.contains("sync-collection")) {
				syncCollection(exchange, path, body);
			} else if (method.equals("REPORT") && isCalendar(path) && body.contains("calendar-multiget")) {
				multiget(exchange, body);
			} else if (method.equals("PUT") && path.startsWith(HOLIDAYS)) {
				send(exchange, 403, "");
			} else if (method.equals("PUT") && writable(parent(path)) && path.endsWith(".ics")) {
				put(exchange, path, body);
			} else if (method.equals("DELETE") && path.startsWith(HOLIDAYS)) {
				send(exchange, 403, "");
			} else if (method.equals("DELETE") && writable(parent(path)) && path.endsWith(".ics")) {
				delete(exchange, path);
			} else {
				send(exchange, 404, "");
			}
		}
	}

	private void put(HttpExchange exchange, String href, String body) throws IOException {
		Stored current = resources.get(href);
		String ifMatch = exchange.getRequestHeaders().getFirst("If-Match");
		String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
		if (("*".equals(ifNoneMatch) && current != null)
				|| (ifMatch != null && (current == null || !ifMatch.equals(current.etag())))) {
			send(exchange, 412, "");
			return;
		}
		version++;
		Stored stored = new Stored("\"etag-" + version + "\"", body);
		resources.put(href, stored);
		changes.add(new Change(version, href));
		if (sendEtag) exchange.getResponseHeaders().add("ETag", stored.etag());
		send(exchange, current == null ? 201 : 204, "");
	}

	private void delete(HttpExchange exchange, String href) throws IOException {
		Stored current = resources.get(href);
		String ifMatch = exchange.getRequestHeaders().getFirst("If-Match");
		if (current == null) {
			send(exchange, 404, "");
			return;
		}
		if (ifMatch != null && !ifMatch.equals(current.etag())) {
			send(exchange, 412, "");
			return;
		}
		version++;
		resources.remove(href);
		changes.add(new Change(version, href));
		send(exchange, 204, "");
	}

	private String madeResponses() {
		StringBuilder responses = new StringBuilder();
		made.forEach((path, name) -> responses.append(response(path,
				"<d:resourcetype><d:collection/><c:calendar/></d:resourcetype><d:displayname>" + name
						.replace("&", "&amp;").replace("<", "&lt;") + "</d:displayname>"
						+ "<c:supported-calendar-component-set><c:comp name=\"VEVENT\"/></c:supported-calendar-component-set>"
						+ "<d:current-user-privilege-set><d:privilege><d:all/></d:privilege></d:current-user-privilege-set>")));
		return responses.toString();
	}

	private void syncCollection(HttpExchange exchange, String calendar, String body) throws IOException {
		Matcher matcher = TOKEN.matcher(body);
		String token = matcher.find() ? matcher.group(1) : "";
		List<String> entries = new ArrayList<>();
		if (token.isEmpty()) {
			resources.forEach((href, stored) -> {
				if (href.startsWith(calendar)) entries.add(response(href, "<d:getetag>" + stored.etag() + "</d:getetag>"));
			});
		} else {
			int since = token.startsWith("v") ? Integer.parseInt(token.substring(1)) : -1;
			if (since < oldestToken) {
				send(exchange, 403, "<?xml version=\"1.0\"?><d:error xmlns:d=\"DAV:\"><d:valid-sync-token/></d:error>");
				return;
			}
			Set<String> hrefs = new LinkedHashSet<>();
			changes.stream().filter(c -> c.version() > since && c.href().startsWith(calendar)).forEach(c -> hrefs.add(c.href()));
			for (String href : hrefs) {
				Stored stored = resources.get(href);
				entries.add(stored == null
						? "<d:response><d:href>" + href + "</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>"
						: response(href, "<d:getetag>" + stored.etag() + "</d:getetag>"));
			}
		}
		send(exchange, 207, multistatusWithToken("<d:sync-token>v" + version + "</d:sync-token>", entries.toArray(String[]::new)));
	}

	private void multiget(HttpExchange exchange, String body) throws IOException {
		List<String> hrefs = new ArrayList<>();
		HREF.matcher(body).results().forEach(m -> hrefs.add(m.group(1)));
		fetched.add(hrefs);
		List<String> entries = new ArrayList<>();
		for (String href : hrefs) {
			Stored stored = resources.get(href);
			entries.add(stored == null
					? "<d:response><d:href>" + href + "</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>"
					: response(href, "<d:getetag>" + stored.etag() + "</d:getetag><c:calendar-data>"
							+ stored.ics().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
							+ "</c:calendar-data>"));
		}
		send(exchange, 207, multistatus(entries.toArray(String[]::new)));
	}

	private static String response(String href, String props) {
		return "<d:response><d:href>" + href + "</d:href><d:propstat><d:prop>" + props
				+ "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>";
	}

	private static String multistatus(String... responses) {
		return multistatusWithToken("", responses);
	}

	private static String multistatusWithToken(String trailer, String... responses) {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><d:multistatus xmlns:d=\"DAV:\" "
				+ "xmlns:c=\"urn:ietf:params:xml:ns:caldav\" xmlns:a=\"http://apple.com/ns/ical/\">"
				+ String.join("", responses) + trailer + "</d:multistatus>";
	}

	private static void send(HttpExchange exchange, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		if (!body.isEmpty()) exchange.getResponseHeaders().add("Content-Type", "application/xml; charset=utf-8");
		exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
		if (bytes.length > 0) {
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
		}
	}

	@Override
	public void close() {
		server.stop(0);
	}
}
