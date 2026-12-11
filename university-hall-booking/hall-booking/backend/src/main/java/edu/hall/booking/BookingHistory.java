package edu.hall.booking;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class BookingHistory {
    private final JdbcTemplate db;

    public BookingHistory(JdbcTemplate db) {
        this.db = db;
    }

    // Call inside the booking transaction so history and notifications commit with the state.
    public void record(Long actor, long bookingId, String status) {
        db.update("insert into history(booking_id, actor, status) values (?, ?, ?)", bookingId, actor, status);
        db.update("insert into audit(actor, action, resource) values (?, ?, ?)",
            actor, status, "booking/" + bookingId);
        db.update("""
            insert into outbox(booking_id, recipient, body)
            select b.id, u.email, ? from bookings b join users u on u.id = b.requester_id where b.id = ?
            """, "Booking #" + bookingId + " · " + status.replace('_', ' '), bookingId);
    }

    public void change(Long actor, long bookingId, String status, String reason) {
        db.update("update bookings set status = ?, reason = ? where id = ?", status, reason, bookingId);
        record(actor, bookingId, status);
    }

    public void queueCalendar(long bookingId, String kind) {
        db.update("insert into outbox(booking_id, kind) values (?, ?) on conflict do nothing", bookingId, kind);
    }
}
