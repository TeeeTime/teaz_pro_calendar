package pro.teaz.calendar.sync;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.Test;

class IcsTests {

	static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
	static final Instant NOW = Instant.parse("2026-10-21T10:00:00Z");

	@Test
	void longLinesAreFoldedAtOctetsWithoutSplittingCharacters() {
		String title = "Grüße ".repeat(30) + "😀 end";
		String ics = Ics.create("U1", new Ics.Draft(title, null, null, false, NOW, NOW.plusSeconds(3600)), NOW, BERLIN);
		for (String line : ics.split("\r\n")) {
			assertThat(line.getBytes(StandardCharsets.UTF_8).length).as(line).isLessThanOrEqualTo(75);
		}
		assertThat(Ics.text(ics, "SUMMARY")).isEqualTo(title.strip());
		// What ical4j reads back is the same.
		assertThat(Occurrences.parse(ics, BERLIN, NOW.minusSeconds(86400), NOW.plusSeconds(86400)).occurrences().getFirst()
				.title()).isEqualTo(title.strip());
	}

	@Test
	void textIsEscapedAndUnescaped() {
		String notes = "a,b;c\\d\nnext line";
		assertThat(Ics.escape(notes)).isEqualTo("a\\,b\\;c\\\\d\\nnext line");
		assertThat(Ics.unescape(Ics.escape(notes))).isEqualTo(notes);
	}

	@Test
	void onlySingleEventsWithoutAttendeesAreEditable() {
		String single = Ics.create("U1", new Ics.Draft("A", null, null, true, NOW, NOW.plusSeconds(86400)), NOW, BERLIN);
		assertThat(Ics.editable(single, parsed(single))).isTrue();

		String invitation = single.replace("SEQUENCE:0", "SEQUENCE:0\r\nATTENDEE:mailto:x@example.com");
		assertThat(Ics.editable(invitation, parsed(invitation))).isFalse();

		String slash = single.replace("UID:U1", "UID:a/b");
		assertThat(Ics.editable(slash, parsed(slash))).isFalse();

		String recurring = single.replace("SEQUENCE:0", "SEQUENCE:0\r\nRRULE:FREQ=DAILY;COUNT=3");
		assertThat(Ics.editable(recurring, parsed(recurring))).isFalse();
	}

	@Test
	void anUpdateGoesBeforeTheAlarmsOfTheEvent() {
		String ics = Ics.fold(List.of("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:U1", "SUMMARY:Old", "DTSTART:20261021T100000Z",
				"BEGIN:VALARM", "DESCRIPTION:Alarm", "END:VALARM", "END:VEVENT", "END:VCALENDAR"));
		String updated = Ics.update(ics, new Ics.Draft("New", null, null, false, NOW, NOW), false, NOW, BERLIN);
		List<String> lines = Ics.unfold(updated);
		assertThat(lines.indexOf("SUMMARY:New")).isBetween(lines.indexOf("BEGIN:VEVENT"), lines.indexOf("BEGIN:VALARM"));
		assertThat(lines).contains("DESCRIPTION:Alarm", "SEQUENCE:1").doesNotContain("SUMMARY:Old");
	}

	private static Occurrences.Parsed parsed(String ics) {
		return Occurrences.parse(ics, BERLIN, NOW.minusSeconds(10 * 86400), NOW.plusSeconds(10 * 86400));
	}
}
