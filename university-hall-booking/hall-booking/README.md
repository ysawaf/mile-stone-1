# University Event & Hall Booking System

## Start locally

Start Docker Desktop. Open PowerShell in the extracted `hall-booking` folder, next to `docker-compose.yml`, and run:

```powershell
docker compose up --build -d
docker compose ps
```

Open [Campus Spaces](http://localhost:8080) and [Mailpit](http://localhost:8025). The local demo accounts all use the password `Demo123!`.

| Account | Role |
| --- | --- |
| `requester@campus.test` | Submit and view your own requests |
| `student2@campus.test` | Second requester for demonstrations |
| `admin@campus.test` | Review, approve, reject and cancel requests. Manage halls, categories and users |
| `staff@campus.test` | Review, approve, reject and cancel requests |

For an upgrade, copy the new source into your original project folder or set `COMPOSE_PROJECT_NAME` to the original project name before running Compose and the demos. The application migrates the existing schema on startup. PostgreSQL stores bookings, documents and status history in the named `dbdata` volume. Use `docker compose down` when you want to stop the project and retain that volume. Sign in again after upgrading if your old session expires.

## Booking and hall rules

- A requester chooses a public hall and submits the title, start and end date/time, attendee count, and optional document up to 5 MB. The server requires a future start and an end strictly after the start. Attendee count must fit the hall.
- A confirmed reservation blocks any campus date that it touches, including for requests with non-overlapping hours on the same day. A booking ending exactly at midnight does not block the next day. Campus dates use `Africa/Cairo` by default. Set `CAMPUS_ZONE` to another IANA zone when deploying for another campus. Pending requests do not hold dates.
- Admins and staff can review, approve, reject or cancel eligible bookings from **Bookings**. If they approve a newly submitted request directly, the same transaction records **Under Review**, **Conflict Check Passed** and **Approved** in order. If validation fails, it records no approval or intermediate steps from that action.
- Admins add categories and configure halls through **Manage halls**. Removal hides a hall from discovery while preserving its audit and booking records. An ongoing or upcoming reservation blocks removal. A removed hall can be restored by saving it with its original name.
- **History & document** shows the timestamped transitions and offers the document download to the requester who owns it and to staff or admins. Public room listings and the schedule expose hall information and occupied times.

```text
Submitted → Under Review → Conflict Check Passed → Approved → Calendar Synced → Completed
```

Rejection ends a pending request. Cancellation ends a pending or confirmed booking and releases its dates. The worker records **Calendar Synced** after calendar delivery and **Completed** after a synced event ends. Use **Refresh bookings** to see background transitions.

## Two quality attributes to demonstrate live

Install Python 3 and run the commands from the same PowerShell folder while Docker Compose is up.

| Quality attribute | Command | What demonstrates it |
| --- | --- | --- |
| Consistency | `py -3 tests/smoke.py consistency` | An admin and a staff account race to approve the same hall slot 50 times. Each round verifies HTTP 200 for one request, HTTP 409 with a reservation conflict for the other, and exactly one persisted reservation. |
| Backend availability | `py -3 tests/smoke.py availability` | The script saves a booking, kills the API process inside its Docker container, verifies that Docker increases the restart count, and reads the same booking and history after automatic recovery. The API pauses briefly during this demo. |

Use `python3` in place of `py -3` on macOS or Linux. The scripts create dedicated demo halls and cancel their bookings after passing. You can also run `py -3 tests/smoke.py workflow` to exercise the booking rules, a 5 MB attachment, calendar sync and hall removal. Use the default Cairo time zone and local calendar for that workflow check.

## How the services work

The React frontend runs behind Nginx. Spring Boot provides the REST API, with separate catalog, scheduling, workflow, identity and delivery components. The API locks the hall row before checking dates and uses a PostgreSQL exclusion constraint to guard overlapping reserved intervals. Booking status, history, audit and notification jobs commit together. The outbox worker retries failed email and calendar jobs independently, with retry intervals capped at five minutes. SMTP delivery can repeat if the worker crashes after sending but before recording success.

Mailpit handles SMTP in the local demo. To see retry behavior, run `docker compose stop mail`, make a booking change, then run `docker compose start mail` and check Mailpit after the retry. The default calendar writes a persistent local export available from **Calendar**. To use an external service, set `CALENDAR_URL` in a Compose `.env` file and optionally set `CALENDAR_TOKEN` for bearer authentication. The adapter calls idempotent `PUT /events/{bookingId}` and `DELETE /events/{bookingId}` on that base URL. PUT includes `id`, `hall`, `start` and `end`. A 2xx response completes delivery, and DELETE also accepts 404. The local export is updated after configured external delivery succeeds. A calendar outage leaves the approval committed and the delivery queued for retry.

The Compose configuration binds the demo endpoints to localhost. The default accounts are for local use.
