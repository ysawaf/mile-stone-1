package edu.hall.booking;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Scheduling {
    // Completed reservations retain their historic time allocation.
    public static final String RESERVED = "('APPROVED','CALENDAR_SYNCED','COMPLETED')";

    private final JdbcTemplate db;
    private final ZoneId campusZone;

    public Scheduling(JdbcTemplate db, @Value("${booking.campus-zone}") String campusZone) {
        this.db = db;
        this.campusZone = ZoneId.of(campusZone);
    }

    public String campusZone() {
        return campusZone.getId();
    }

    // Submission, approval, and hall removal serialize on this row.
    public Map<String, Object> lockHall(long id) {
        var halls = db.queryForList("select * from halls where id = ? for update", id);
        if (halls.isEmpty() || !Boolean.TRUE.equals(halls.get(0).get("active"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Hall is unavailable.");
        }
        return halls.get(0);
    }

    public void validate(long hallId, int seats, int hallCapacity, OffsetDateTime start, OffsetDateTime end) {
        if (!end.isAfter(start)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "End date and time must be after the start.");
        }
        if (seats < 1 || seats > hallCapacity) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Event capacity must be between 1 and " + hallCapacity + ".");
        }
        if (start.isBefore(OffsetDateTime.now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Start date and time must be in the future.");
        }

        var firstDay = start.atZoneSameInstant(campusZone).toLocalDate();
        // The end is exclusive, so midnight does not count as part of the following date.
        var lastDay = end.minus(1, ChronoUnit.NANOS).atZoneSameInstant(campusZone).toLocalDate();
        var dayStart = firstDay.atStartOfDay(campusZone).toOffsetDateTime();
        var dayEnd = lastDay.plusDays(1).atStartOfDay(campusZone).toOffsetDateTime();
        boolean reserved = Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from bookings where hall_id = ? and status in %s
                          and start_at < ? and end_at > ?)
            """.formatted(RESERVED), Boolean.class, hallId, dayEnd, dayStart));
        if (reserved) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This hall is already reserved on a selected campus date.");
        }
    }
}
