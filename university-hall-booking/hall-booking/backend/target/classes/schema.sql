CREATE EXTENSION IF NOT EXISTS btree_gist @@
CREATE TABLE IF NOT EXISTS users (
    id bigserial PRIMARY KEY, email text UNIQUE NOT NULL, name text NOT NULL,
    password text NOT NULL, role text NOT NULL CHECK (role IN ('REQUESTER','STAFF','ADMIN'))
) @@
CREATE TABLE IF NOT EXISTS app_secrets (name text PRIMARY KEY, value text NOT NULL) @@
CREATE TABLE IF NOT EXISTS hall_categories (name text PRIMARY KEY CHECK (length(trim(name)) > 0)) @@
CREATE TABLE IF NOT EXISTS halls (
    id bigserial PRIMARY KEY, name text UNIQUE NOT NULL, building text NOT NULL,
    category text NOT NULL, capacity int NOT NULL CHECK (capacity > 0), equipment text NOT NULL,
    active boolean NOT NULL DEFAULT true
) @@
ALTER TABLE halls ADD COLUMN IF NOT EXISTS active boolean NOT NULL DEFAULT true @@
CREATE TABLE IF NOT EXISTS bookings (
    id bigserial PRIMARY KEY, hall_id bigint REFERENCES halls, requester_id bigint REFERENCES users,
    title text NOT NULL, start_at timestamptz NOT NULL, end_at timestamptz NOT NULL,
    capacity int NOT NULL, equipment text NOT NULL, status text NOT NULL DEFAULT 'SUBMITTED',
    reason text, CHECK (end_at > start_at)
) @@
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                   WHERE conrelid = 'bookings'::regclass AND conname = 'no_reserved_overlap') THEN
        ALTER TABLE bookings ADD CONSTRAINT no_reserved_overlap
            EXCLUDE USING gist (hall_id WITH =, tstzrange(start_at, end_at, '[)') WITH &&)
            WHERE (status IN ('APPROVED','CALENDAR_SYNCED','COMPLETED'));
        ALTER TABLE bookings DROP CONSTRAINT IF EXISTS no_overlap;
    END IF;
END
$$ @@
CREATE INDEX IF NOT EXISTS bookings_hall_status_times ON bookings(hall_id, status, start_at, end_at) @@
CREATE TABLE IF NOT EXISTS history (
    id bigserial PRIMARY KEY, booking_id bigint REFERENCES bookings, actor bigint REFERENCES users,
    status text, ts timestamptz DEFAULT clock_timestamp()
) @@
ALTER TABLE history ALTER COLUMN ts SET DEFAULT clock_timestamp() @@
CREATE INDEX IF NOT EXISTS history_booking ON history(booking_id, id) @@
CREATE TABLE IF NOT EXISTS audit (
    id bigserial PRIMARY KEY, actor bigint, action text, resource text, ts timestamptz DEFAULT clock_timestamp()
) @@
ALTER TABLE audit ALTER COLUMN ts SET DEFAULT clock_timestamp() @@
CREATE TABLE IF NOT EXISTS booking_documents (
    booking_id bigint PRIMARY KEY REFERENCES bookings, filename text NOT NULL,
    content bytea NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 5242880)
) @@
CREATE TABLE IF NOT EXISTS outbox (
    id bigserial PRIMARY KEY, booking_id bigint REFERENCES bookings, recipient text, body text,
    status text DEFAULT 'PENDING', attempts int DEFAULT 0, next_try timestamptz DEFAULT now(),
    kind text NOT NULL DEFAULT 'EMAIL'
) @@
ALTER TABLE outbox ADD COLUMN IF NOT EXISTS kind text NOT NULL DEFAULT 'EMAIL' @@
CREATE INDEX IF NOT EXISTS outbox_pending ON outbox(kind, next_try, id) WHERE status = 'PENDING' @@
CREATE UNIQUE INDEX IF NOT EXISTS outbox_calendar_once ON outbox(booking_id, kind) WHERE kind <> 'EMAIL' @@
CREATE TABLE IF NOT EXISTS calendar_events (booking_id bigint PRIMARY KEY REFERENCES bookings) @@
INSERT INTO halls(name,building,category,capacity,equipment) VALUES
    ('Grand Auditorium','Main Campus','Auditorium',300,'Projector, Microphone'),
    ('Innovation Lab','Engineering','Workshop',60,'Projector, WiFi'),
    ('Seminar Room','Science','Classroom',40,'Whiteboard, WiFi')
ON CONFLICT DO NOTHING @@
INSERT INTO hall_categories(name) SELECT DISTINCT category FROM halls WHERE trim(category) <> ''
ON CONFLICT DO NOTHING @@
INSERT INTO outbox(booking_id, kind)
SELECT id, 'CALENDAR_UPSERT' FROM bookings WHERE status = 'APPROVED'
ON CONFLICT DO NOTHING @@
