package edu.hall.catalog;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;

import edu.hall.booking.Scheduling;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Catalog {
    private final JdbcTemplate db;
    private final Scheduling scheduling;

    public Catalog(JdbcTemplate db, Scheduling scheduling) {
        this.db = db;
        this.scheduling = scheduling;
    }

    public record Hall(String name, String building, String category, Integer capacity, String equipment) {}
    public record Category(String name) {}

    public Object halls(int capacity, String building, String equipment) {
        return db.queryForList("""
            select id, name, building, category, capacity, equipment from halls
            where active and capacity >= ? and building ilike ? and equipment ilike ?
            order by capacity, name
            """, capacity, "%" + building + "%", "%" + equipment + "%");
    }

    public Object categories() {
        return db.queryForList("select name from hall_categories order by name", String.class);
    }

    public Object addCategory(Category category) {
        String name = required(category.name());
        db.update("insert into hall_categories(name) values (?) on conflict do nothing", name);
        return Map.of("name", name);
    }

    @Transactional
    public Object save(Hall hall) {
        String category = required(hall.category());
        if (!Boolean.TRUE.equals(db.queryForObject(
            "select exists(select 1 from hall_categories where name = ?)", Boolean.class, category))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Add the hall category first.");
        }
        if (hall.capacity() == null || hall.capacity() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Hall capacity must be at least 1.");
        }
        String name = required(hall.name());
        String building = required(hall.building());
        String equipment = hall.equipment() == null ? "" : hall.equipment().strip();
        db.update("""
            insert into halls(name, building, category, capacity, equipment) values (?, ?, ?, ?, ?)
            on conflict (name) do nothing
            """, name, building, category, hall.capacity(), equipment);
        long id = db.queryForObject("select id from halls where name = ? for update", Long.class, name);
        if (Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from bookings where hall_id = ? and status in %s
                and end_at > now() and capacity > ?)
            """.formatted(Scheduling.RESERVED), Boolean.class, id, hall.capacity()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Capacity is below an existing reservation.");
        }
        return db.queryForMap("""
            update halls set building = ?, category = ?, capacity = ?, equipment = ?, active = true
            where id = ? returning *
            """, building, category, hall.capacity(), equipment, id);
    }

    @Transactional
    public void remove(long id) {
        scheduling.lockHall(id);
        if (Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from bookings where hall_id = ? and status in %s and end_at > now())
            """.formatted(Scheduling.RESERVED), Boolean.class, id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "This hall has a current or upcoming reservation. Cancel it before removing the hall.");
        }
        db.update("update halls set active = false where id = ?", id);
    }

    public Object schedule() {
        // Show occupancy without exposing requester identities, titles, documents, or booking IDs.
        return db.queryForList("""
            select h.name hall_name, b.start_at, b.end_at
            from bookings b join halls h on h.id = b.hall_id
            where b.status in ('APPROVED','CALENDAR_SYNCED') and b.end_at > now()
            order by b.start_at, h.name
            """);
    }

    public String calendar() {
        var format = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
        String stamp = format.format(OffsetDateTime.now());
        var calendar = new StringBuilder("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Campus Spaces//Booking//EN\r\n");
        db.query("""
            select b.id, b.start_at, b.end_at
            from calendar_events c join bookings b on b.id = c.booking_id
            where b.status in ('CALENDAR_SYNCED','COMPLETED')
            order by b.start_at, b.id
            """, rs -> {
                calendar.append("BEGIN:VEVENT\r\nUID:booking-").append(rs.getLong("id")).append("@campus.test\r\n")
                    .append("DTSTAMP:").append(stamp).append("\r\n")
                    .append("DTSTART:").append(format.format(rs.getObject("start_at", OffsetDateTime.class))).append("\r\n")
                    .append("DTEND:").append(format.format(rs.getObject("end_at", OffsetDateTime.class))).append("\r\n")
                    .append("SUMMARY:Campus hall reserved\r\nEND:VEVENT\r\n");
            });
        return calendar.append("END:VCALENDAR\r\n").toString();
    }

    public Object analytics() {
        return db.queryForList("""
            select h.name, count(b.id) bookings,
                count(b.id) filter (where b.status in %s) approved
            from halls h left join bookings b on h.id = b.hall_id
            group by h.id order by h.name
            """.formatted(Scheduling.RESERVED));
    }

    private static String required(String value) {
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Name, building, and category are required.");
        }
        return value.strip();
    }
}
