package pro.teaz.calendar.sync;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Writing iCalendar data (RFC 5545) for events made or changed in Teaz.
 *
 * <p>A change edits the stored .ics line by line instead of parsing and
 * printing it again: only the properties Teaz manages are replaced, everything
 * else (alarms, URL, attachments, Apple's own X- properties) stays exactly as
 * iCloud had it. Times are written in UTC, which every client shows in its own
 * zone; all-day events as dates.
 */
public final class Ics {

	/** What Teaz sets on an event. All-day: start and end are midnights in the zone, end exclusive. */
	public record Draft(String title, String location, String notes, boolean allDay, Instant start, Instant end) {
	}

	/** UIDs that can be part of a URL path as they are (no slash, no spaces); iCloud's are UUIDs. */
	private static final Pattern URL_SAFE_UID = Pattern.compile("[A-Za-z0-9@._:+=~-]{1,200}");
	private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
	private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
	// Replaced on a change. X-APPLE-STRUCTURED-LOCATION is Apple's map pin for LOCATION; only with a new location.
	private static final Set<String> MANAGED = Set.of("SUMMARY", "DESCRIPTION", "DTSTART", "DTEND", "DURATION", "DTSTAMP",
			"LAST-MODIFIED", "SEQUENCE");
	private static final Set<String> WITH_LOCATION = Set.of("LOCATION", "X-APPLE-STRUCTURED-LOCATION");
	private static final int MAX_LINE_OCTETS = 75;

	private Ics() {
	}

	/**
	 * Whether Teaz may change this resource: exactly one event, not recurring,
	 * not an invitation (changing one would notify its attendees, or be
	 * overwritten by the organizer's next update), with a UID usable in a URL.
	 */
	static boolean editable(String ics, Occurrences.Parsed parsed) {
		if (parsed.uid() == null || parsed.recurring() || parsed.occurrences().size() != 1) return false;
		if (!URL_SAFE_UID.matcher(parsed.uid()).matches()) return false;
		List<String> event = topLevelEventLines(unfold(ics));
		if (event == null) return false;
		return event.stream().map(Ics::name).noneMatch(name -> name.equals("ORGANIZER") || name.equals("ATTENDEE"));
	}

	/** Which Teaz app added the event (its Keycloak client id); missing on the user's own events. */
	public static final String APP = "X-TEAZ-APP";

	/** A new calendar object with one event. */
	public static String create(String uid, Draft draft, Instant now, ZoneId zone) {
		return create(uid, draft, null, now, zone);
	}

	/** @param app the Teaz app adding it, kept in {@link #APP}; null: the user */
	public static String create(String uid, Draft draft, String app, Instant now, ZoneId zone) {
		List<String> lines = new ArrayList<>(List.of("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Teaz//Calendar//EN",
				"BEGIN:VEVENT", "UID:" + uid, "CREATED:" + UTC.format(now), "SEQUENCE:0"));
		if (app != null) lines.add(APP + ":" + escape(app));
		lines.addAll(properties(draft, now, zone, true));
		lines.addAll(List.of("END:VEVENT", "END:VCALENDAR"));
		return fold(lines);
	}

	/**
	 * The stored resource with the draft's values, a new DTSTAMP and LAST-MODIFIED
	 * and SEQUENCE one up. Only for {@link #editable} resources.
	 *
	 * @param locationChanged also replace LOCATION, dropping Apple's map pin for the old one
	 */
	public static String update(String ics, Draft draft, boolean locationChanged, Instant now, ZoneId zone) {
		List<String> lines = unfold(ics);
		List<String> out = new ArrayList<>();
		int sequence = 0;
		int depth = 0;
		boolean inEvent = false;
		for (String line : lines) {
			String name = name(line);
			if (name.equals("BEGIN")) {
				depth++;
				out.add(line);
				if (depth == 2 && value(line).equalsIgnoreCase("VEVENT")) {
					inEvent = true;
					// Properties come before an event's components (alarms); right after BEGIN they always do.
					out.add("@PROPERTIES@");
				}
				continue;
			}
			if (name.equals("END")) {
				if (depth == 2) inEvent = false;
				depth--;
				out.add(line);
				continue;
			}
			// Only the event's own properties; an alarm has a DESCRIPTION of its own.
			if (inEvent && depth == 2) {
				if (name.equals("SEQUENCE")) sequence = parseInt(value(line));
				if (MANAGED.contains(name) || (locationChanged && WITH_LOCATION.contains(name))) continue;
			}
			out.add(line);
		}
		List<String> properties = new ArrayList<>(properties(draft, now, zone, locationChanged));
		properties.add("SEQUENCE:" + (sequence + 1));
		int marker = out.indexOf("@PROPERTIES@");
		if (marker < 0) throw new IllegalArgumentException("No event to change.");
		out.remove(marker);
		out.addAll(marker, properties);
		return fold(out);
	}

	/** The event's own text property (unescaped), e.g. DESCRIPTION; null if missing or empty. */
	public static String text(String ics, String property) {
		List<String> event = topLevelEventLines(unfold(ics));
		if (event == null) return null;
		for (String line : event) {
			if (name(line).equals(property)) {
				String text = unescape(value(line)).strip();
				return text.isEmpty() ? null : text;
			}
		}
		return null;
	}

	private static List<String> properties(Draft draft, Instant now, ZoneId zone, boolean withLocation) {
		List<String> lines = new ArrayList<>();
		lines.add("DTSTAMP:" + UTC.format(now));
		lines.add("LAST-MODIFIED:" + UTC.format(now));
		lines.add("SUMMARY:" + escape(draft.title()));
		if (withLocation && draft.location() != null) lines.add("LOCATION:" + escape(draft.location()));
		if (draft.notes() != null) lines.add("DESCRIPTION:" + escape(draft.notes()));
		if (draft.allDay()) {
			lines.add("DTSTART;VALUE=DATE:" + DATE.format(LocalDate.ofInstant(draft.start(), zone)));
			lines.add("DTEND;VALUE=DATE:" + DATE.format(LocalDate.ofInstant(draft.end(), zone)));
		} else {
			lines.add("DTSTART:" + UTC.format(draft.start()));
			lines.add("DTEND:" + UTC.format(draft.end()));
		}
		return lines;
	}

	/** The lines of the only top-level VEVENT, without its components; null unless there's exactly one. */
	private static List<String> topLevelEventLines(List<String> lines) {
		List<String> event = null;
		int events = 0;
		int depth = 0;
		for (String line : lines) {
			String name = name(line);
			if (name.equals("BEGIN")) {
				depth++;
				if (depth == 2 && value(line).equalsIgnoreCase("VEVENT")) {
					events++;
					event = new ArrayList<>();
				}
			} else if (name.equals("END")) {
				depth--;
			} else if (depth == 2 && event != null && events == 1) {
				event.add(line);
			}
		}
		return events == 1 ? event : null;
	}

	/** Content lines with folding undone (RFC 5545 3.1). */
	static List<String> unfold(String ics) {
		String text = ics.replace("\r\n", "\n").replace('\r', '\n').replaceAll("\n[ \t]", "");
		List<String> lines = new ArrayList<>();
		for (String line : text.split("\n")) {
			if (!line.isEmpty()) lines.add(line);
		}
		return lines;
	}

	/** CRLF line ends, lines longer than 75 octets folded without splitting a character. */
	static String fold(List<String> lines) {
		StringBuilder out = new StringBuilder();
		for (String line : lines) {
			int octets = 0;
			for (int i = 0; i < line.length(); ) {
				int codePoint = line.codePointAt(i);
				int size = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8).length;
				if (octets + size > MAX_LINE_OCTETS) {
					out.append("\r\n ");
					octets = 1;
				}
				out.appendCodePoint(codePoint);
				octets += size;
				i += Character.charCount(codePoint);
			}
			out.append("\r\n");
		}
		return out.toString();
	}

	/** The property name, upper case: up to the first ';' or ':'. */
	private static String name(String line) {
		int end = 0;
		while (end < line.length() && line.charAt(end) != ';' && line.charAt(end) != ':') end++;
		return line.substring(0, end).toUpperCase(Locale.ROOT);
	}

	/** Everything after the first ':' that isn't inside a quoted parameter value. */
	private static String value(String line) {
		boolean quoted = false;
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == '"') quoted = !quoted;
			else if (c == ':' && !quoted) return line.substring(i + 1);
		}
		return "";
	}

	static String escape(String text) {
		return text.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r\n", "\n")
				.replace("\r", "\n").replace("\n", "\\n");
	}

	static String unescape(String value) {
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '\\' && i + 1 < value.length()) {
				char next = value.charAt(++i);
				out.append(next == 'n' || next == 'N' ? '\n' : next);
			} else {
				out.append(c);
			}
		}
		return out.toString();
	}

	private static int parseInt(String value) {
		try {
			return Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			return 0;
		}
	}
}
