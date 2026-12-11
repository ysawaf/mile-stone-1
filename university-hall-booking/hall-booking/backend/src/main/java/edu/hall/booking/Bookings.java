package edu.hall.booking;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import edu.hall.identity.Auth.User;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Bookings {
    private static final Set<String> PENDING = Set.of("SUBMITTED", "UNDER_REVIEW", "CONFLICT_CHECK_PASSED");
    private static final Set<String> CANCELLABLE = Set.of(
        "SUBMITTED", "UNDER_REVIEW", "CONFLICT_CHECK_PASSED", "APPROVED", "CALENDAR_SYNCED");

    private final JdbcTemplate db;
    private final Scheduling scheduling;
    private final BookingHistory history;

    public Bookings(JdbcTemplate db, Scheduling scheduling, BookingHistory history) {
        this.db = db;
        this.scheduling = scheduling;
        this.history = history;
    }

    public record Request(Long hall_id, String title, OffsetDateTime start_at, OffsetDateTime end_at,
                          Integer capacity, String equipment) {}
    public record Document(String name, byte[] content) {}

    public List<Map<String, Object>> list(User user) {
        String query = "select b.*, h.name hall_name from bookings b join halls h on h.id = b.hall_id";
        return user.role().equals("REQUESTER")
            ? db.queryForList(query + " where b.requester_id = ? order by b.id desc", user.id())
            : db.queryForList(query + " order by b.id desc");
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ, noRollbackFor = AccessDenied.class)
    public Map<String, Object> get(User user, long id) {
        var booking = requireAccess(user, id, false);
        booking.put("history", db.queryForList("""
            select id, actor, status, ts from history where booking_id = ? order by id
            """, id));
        booking.put("document", db.query("""
            select filename from booking_documents where booking_id = ?
            """, rs -> rs.next() ? rs.getString("filename") : null, id));
        return booking;
    }

    public Document document(User user, long id) {
        requireAccess(user, id, false);
        return db.query("select filename, content from booking_documents where booking_id = ?", rs -> {
            if (!rs.next()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This booking has no attachment.");
            }
            return new Document(rs.getString("filename"), rs.getBytes("content"));
        }, id);
    }

    private Map<String, Object> requireAccess(User user, long id, boolean lock) {
        var rows = db.queryForList("select * from bookings where id = ?" + (lock ? " for update" : ""), id);
        if (rows.isEmpty() || (user.role().equals("REQUESTER")
            && ((Number) rows.get(0).get("requester_id")).longValue() != user.id())) {
            deny(user, id);
        }
        return rows.get(0);
    }

    private void deny(User user, long id) {
        db.update("insert into audit(actor, action, resource) values (?, 'DENIED', ?)",
            user.id(), "booking/" + id);
        throw new AccessDenied();
    }

    @Transactional
    public Map<String, Object> create(User user, Request request, Document document) {
        if (request.hall_id() == null || request.capacity() == null || request.start_at() == null
            || request.end_at() == null || request.title() == null || request.title().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a hall, title, dates, and capacity.");
        }
        var hall = scheduling.lockHall(request.hall_id());
        scheduling.validate(request.hall_id(), request.capacity(), ((Number) hall.get("capacity")).intValue(),
            request.start_at(), request.end_at());

        long id = db.queryForObject("""
            insert into bookings(hall_id, requester_id, title, start_at, end_at, capacity, equipment)
            values (?, ?, ?, ?, ?, ?, ?) returning id
            """, Long.class, request.hall_id(), user.id(), request.title().strip(), request.start_at(), request.end_at(),
            request.capacity(), request.equipment() == null ? "" : request.equipment().strip());
        if (document != null) {
            db.update("insert into booking_documents(booking_id, filename, content) values (?, ?, ?)",
                id, document.name(), document.content());
        }
        history.record(user.id(), id, "SUBMITTED");
        return get(user, id);
    }

    // A denied request commits only its audit record. All workflow failures roll back.
    @Transactional(noRollbackFor = AccessDenied.class)
    public Map<String, Object> transition(User user, long id, String action, String reason) {
        var booking = requireAccess(user, id, true);
        if (user.role().equals("REQUESTER") && !action.equals("cancel")) {
            deny(user, id);
        }
        String status = (String) booking.get("status");
        switch (action) {
            case "review" -> {
                requireState(status.equals("SUBMITTED"));
                history.change(user.id(), id, "UNDER_REVIEW", null);
            }
            case "approve" -> {
                requireState(PENDING.contains(status));
                long hallId = ((Number) booking.get("hall_id")).longValue();
                var hall = scheduling.lockHall(hallId);
                scheduling.validate(hallId, ((Number) booking.get("capacity")).intValue(),
                    ((Number) hall.get("capacity")).intValue(), time(id, "start_at"), time(id, "end_at"));
                if (status.equals("SUBMITTED")) {
                    history.change(user.id(), id, "UNDER_REVIEW", null);
                }
                if (!status.equals("CONFLICT_CHECK_PASSED")) {
                    history.change(user.id(), id, "CONFLICT_CHECK_PASSED", null);
                }
                history.change(user.id(), id, "APPROVED", null);
                history.queueCalendar(id, "CALENDAR_UPSERT");
            }
            case "reject" -> {
                requireState(PENDING.contains(status));
                history.change(user.id(), id, "REJECTED", reason);
            }
            case "cancel" -> {
                requireState(CANCELLABLE.contains(status));
                history.change(user.id(), id, "CANCELLED", reason);
                if (status.equals("APPROVED") || status.equals("CALENDAR_SYNCED")) {
                    history.queueCalendar(id, "CALENDAR_DELETE");
                }
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown booking action.");
        }
        return get(user, id);
    }

    private OffsetDateTime time(long id, String column) {
        return db.queryForObject("select " + column + " from bookings where id = ?",
            (rs, row) -> rs.getObject(1, OffsetDateTime.class), id);
    }

    private static void requireState(boolean allowed) {
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This action is unavailable for the current status.");
        }
    }

    private static class AccessDenied extends ResponseStatusException {
        AccessDenied() {
            super(HttpStatus.FORBIDDEN, "Access denied.");
        }
    }
}
