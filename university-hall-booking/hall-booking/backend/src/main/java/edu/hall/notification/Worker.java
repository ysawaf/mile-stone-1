package edu.hall.notification;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.Map;

import edu.hall.booking.BookingHistory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSender;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("worker")
public class Worker {
    private static final Logger LOG = LoggerFactory.getLogger(Worker.class);
    private final JdbcTemplate db;
    private final MailSender mail;
    private final CalendarDelivery calendar;
    private final BookingHistory history;
    private final TransactionTemplate transaction;

    public Worker(JdbcTemplate db, MailSender mail, CalendarDelivery calendar,
                  BookingHistory history, TransactionTemplate transaction) {
        this.db = db;
        this.mail = mail;
        this.calendar = calendar;
        this.history = history;
        this.transaction = transaction;
    }

    @Scheduled(fixedDelay = 1000)
    public void pollEmail() {
        for (int i = 0; i < 10 && Boolean.TRUE.equals(transaction.execute(tx -> sendEmail())); i++) {
            // Process each notification in its own transaction.
        }
    }

    private boolean sendEmail() {
        var jobs = db.queryForList("""
            select * from outbox where kind = 'EMAIL' and status = 'PENDING' and next_try <= now()
            order by id limit 1 for update skip locked
            """);
        if (jobs.isEmpty()) {
            return false;
        }
        var job = jobs.get(0);
        var message = new SimpleMailMessage();
        message.setFrom("booking@campus.test");
        message.setTo((String) job.get("recipient"));
        message.setSubject("Campus booking update #" + job.get("id"));
        message.setText((String) job.get("body"));
        try {
            mail.send(message);
        } catch (MailException failure) {
            retry(job);
            return false;
        }
        sent(job);
        return true;
    }

    @Scheduled(fixedDelay = 1000)
    public void pollCalendar() {
        for (int i = 0; i < 10 && Boolean.TRUE.equals(transaction.execute(tx -> syncCalendar())); i++) {
            // Independent of SMTP and ordered per booking.
        }
    }

    private boolean syncCalendar() {
        var jobs = db.queryForList("""
            select o.* from outbox o where o.kind <> 'EMAIL' and o.status = 'PENDING'
              and o.next_try <= now()
              and not exists (
                  select 1 from outbox previous where previous.booking_id = o.booking_id
                    and previous.kind <> 'EMAIL' and previous.status = 'PENDING' and previous.id < o.id
              )
            order by o.id limit 1 for update of o skip locked
            """);
        if (jobs.isEmpty()) {
            return false;
        }
        var job = jobs.get(0);
        long id = ((Number) job.get("booking_id")).longValue();
        boolean remove = job.get("kind").equals("CALENDAR_DELETE");
        String status = db.queryForObject("select status from bookings where id = ?", String.class, id);
        if (!remove && !"APPROVED".equals(status)) {
            sent(job);
            return true;
        }
        var event = db.queryForObject("""
            select h.name, b.start_at, b.end_at from bookings b join halls h on h.id = b.hall_id where b.id = ?
            """, (rs, row) -> new CalendarDelivery.Event(id, rs.getString("name"),
                rs.getObject("start_at", OffsetDateTime.class), rs.getObject("end_at", OffsetDateTime.class)), id);
        try {
            calendar.publish(event, remove);
        } catch (IOException | IllegalArgumentException failure) {
            retry(job);
            return false;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            retry(job);
            return false;
        }

        // No booking lock is held during the external call. A concurrent cancellation can still commit.
        if (remove) {
            db.update("delete from calendar_events where booking_id = ?", id);
        } else if (db.update("""
            update bookings set status = 'CALENDAR_SYNCED' where id = ? and status = 'APPROVED'
            """, id) == 1) {
            db.update("insert into calendar_events(booking_id) values (?) on conflict do nothing", id);
            history.record(null, id, "CALENDAR_SYNCED");
        }
        sent(job);
        return true;
    }

    @Scheduled(fixedDelay = 5000)
    public void completeEvents() {
        transaction.executeWithoutResult(tx -> {
            var ids = db.queryForList("""
                select id from bookings where status = 'CALENDAR_SYNCED' and end_at <= now()
                order by end_at limit 50 for update skip locked
                """, Long.class);
            for (long id : ids) {
                history.change(null, id, "COMPLETED", null);
            }
        });
    }

    private void retry(Map<String, Object> job) {
        db.update("""
            update outbox set attempts = attempts + 1,
                next_try = now() + least(300, power(2, least(attempts + 1, 9))) * interval '1 second'
            where id = ?
            """, job.get("id"));
        LOG.warn("Delivery queued for retry. Outbox ID {}, kind {}", job.get("id"), job.get("kind"));
    }

    private void sent(Map<String, Object> job) {
        db.update("update outbox set status = 'SENT' where id = ?", job.get("id"));
    }
}
