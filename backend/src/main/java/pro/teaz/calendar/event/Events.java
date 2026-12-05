package pro.teaz.calendar.event;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reading the synced occurrences (table event); writing them is the sync's job. */
@Repository
class Events {

	/**
	 * @param allDay   start and end are midnights in calendar.timezone, end exclusive
	 * @param uid      of the event it belongs to; null if it has none
	 * @param editable it can be changed from Teaz (see Ics.editable, and a writable calendar)
	 */
	record Row(long id, long calendarId, String title, String location, boolean allDay, Instant start, Instant end,
			String uid, boolean editable) {
	}

	private final JdbcClient jdbc;

	Events(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Every occurrence overlapping from..to (an event without duration at {@code from} counts too). */
	List<Row> between(String userId, Instant from, Instant to) {
		return jdbc.sql("""
				SELECT e.id, e.calendar_id, e.title, e.location, e.all_day, e.starts_at, e.ends_at, o.uid,
					o.editable AND c.writable AS editable
				FROM event e JOIN calendar_object o ON o.id = e.object_id JOIN calendar c ON c.id = e.calendar_id
				WHERE e.user_id = ? AND e.starts_at < ? AND (e.ends_at > ? OR e.starts_at >= ?)
				ORDER BY e.all_day DESC, e.starts_at, e.ends_at DESC, e.id""")
				.params(userId, utc(to), utc(from), utc(from))
				.query((rs, i) -> new Row(
						rs.getLong("id"),
						rs.getLong("calendar_id"),
						rs.getString("title"),
						rs.getString("location"),
						rs.getBoolean("all_day"),
						rs.getObject("starts_at", OffsetDateTime.class).toInstant(),
						rs.getObject("ends_at", OffsetDateTime.class).toInstant(),
						rs.getString("uid"),
						rs.getBoolean("editable")))
				.list();
	}

	private static OffsetDateTime utc(Instant instant) {
		return instant.atOffset(ZoneOffset.UTC);
	}
}
