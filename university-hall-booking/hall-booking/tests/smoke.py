"""Exercise the project through its public HTTP API using Python's standard library."""
import argparse
import concurrent.futures
import datetime as dt
import json
import os
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid

BASE = os.environ.get("BOOKING_API", "http://localhost:8080/api/v1/")


def call(path, token=None, body=None, method=None, encoded=None, content_type="application/json"):
    if body is not None:
        encoded = json.dumps(body).encode()
    headers = {"Content-Type": content_type}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(BASE + path, data=encoded, headers=headers, method=method)
    try:
        response = urllib.request.urlopen(request, timeout=12)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        data = response.read()
        return response.status, json.loads(data) if "json" in response.headers.get("Content-Type", "") else data


def require(response, expected):
    status, data = response
    if status != expected:
        raise AssertionError(f"Expected HTTP {expected}, received {status}: {str(data)[:400]}")
    return data


def login(account):
    return require(call("auth/login", body={
        "email": account + "@campus.test", "password": "Demo123!",
    }), 200)["token"]


def add_hall(admin, prefix):
    return require(call("admin/halls", admin, {
        "name": prefix + " " + uuid.uuid4().hex[:10],
        "building": "Architecture Demo", "category": "Classroom", "capacity": 80, "equipment": "Projector",
    }), 200)["id"]


def booking(hall, title="Architecture demo"):
    start = dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=30)
    return {
        "hall_id": hall, "title": title, "capacity": 15, "equipment": "",
        "start_at": start.isoformat(), "end_at": (start + dt.timedelta(hours=1)).isoformat(),
    }


def consistency():
    admin, staff, requester, student2 = map(login, ("admin", "staff", "requester", "student2"))
    hall = add_hall(admin, "Concurrency")
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            for attempt in range(1, 51):
                payload = booking(hall, f"Approval race {attempt}")
                paths = [
                    "bookings/" + str(require(call("bookings", token, payload), 201)["id"])
                    for token in (requester, student2)
                ]
                barrier = threading.Barrier(2, timeout=10)

                def approve(path, token):
                    barrier.wait()
                    return call(path + "/approve", token, {})

                tasks = [pool.submit(approve, path, token) for path, token in zip(paths, (admin, staff))]
                results = [task.result() for task in tasks]
                if sorted(result[0] for result in results) != [200, 409]:
                    raise AssertionError(f"Race {attempt} returned {results}")
                loser = next(result[1] for result in results if result[0] == 409)
                if "reserved" not in loser.get("detail", loser.get("title", "")).lower():
                    raise AssertionError(f"Race {attempt} had an unclear conflict: {loser}")
                saved = [require(call(path, admin), 200) for path in paths]
                winners = [row for row in saved if row["status"] in {"APPROVED", "CALENDAR_SYNCED"}]
                if len(winners) != 1:
                    raise AssertionError(f"Race {attempt} persisted {len(winners)} reservations")
                for row in saved:
                    require(call(f"bookings/{row['id']}/cancel", admin, {}), 200)
                print(f"Race {attempt:02}/50: HTTP 200 + 409, one committed reservation", flush=True)
    finally:
        status, _ = call(f"admin/halls/{hall}", admin, method="DELETE")
        if status != 204:
            print(f"Demo hall {hall} retained (HTTP {status}). Check its bookings before removing it.")
    print("PASS: 50 approval races, 50 clear conflicts, zero double allocations.")


def workflow():
    admin, requester = map(login, ("admin", "requester"))
    category = "Demo category " + uuid.uuid4().hex[:8]
    require(call("admin/categories", admin, {"name": category}), 201)
    assert category in require(call("admin/categories", admin), 200)
    hall = add_hall(admin, "Workflow")
    payload = booking(hall)
    midday = dt.datetime.fromisoformat(payload["start_at"]).replace(hour=10, minute=0, second=0, microsecond=0)
    payload.update(start_at=midday.isoformat(), end_at=(midday + dt.timedelta(hours=1)).isoformat())
    require(call("bookings", requester, {**payload, "end_at": payload["start_at"]}), 400)
    require(call("bookings", requester, {**payload, "capacity": 81}), 400)
    rejected = require(call("bookings", requester, payload), 201)
    rejected = require(call(f"bookings/{rejected['id']}/reject", admin, {"reason": "Demo rejection"}), 200)
    assert rejected["status"] == "REJECTED" and rejected["reason"] == "Demo rejection"

    boundary = "hall-demo-" + uuid.uuid4().hex
    poster = b"x" * (5 * 1024 * 1024)
    parts = [
        f'--{boundary}\r\nContent-Disposition: form-data; name="booking"\r\nContent-Type: application/json\r\n\r\n'.encode(),
        json.dumps(payload).encode(),
        f'\r\n--{boundary}\r\nContent-Disposition: form-data; name="document"; filename="poster.pdf"\r\nContent-Type: application/pdf\r\n\r\n'.encode(),
        poster,
        f'\r\n--{boundary}--\r\n'.encode(),
    ]
    saved = require(call("bookings", requester, method="POST", encoded=b"".join(parts),
                         content_type="multipart/form-data; boundary=" + boundary), 201)
    path = f"bookings/{saved['id']}"
    assert require(call(path + "/document", requester), 200) == poster
    require(call(path + "/review", admin, {}), 200)
    approved = require(call(path + "/approve", admin, {}), 200)
    assert [entry["status"] for entry in approved["history"]] == [
        "SUBMITTED", "UNDER_REVIEW", "CONFLICT_CHECK_PASSED", "APPROVED",
    ]
    assert all(entry["ts"] for entry in approved["history"])
    same_day_payload = {
        **payload,
        "start_at": (dt.datetime.fromisoformat(payload["start_at"]) + dt.timedelta(minutes=90)).isoformat(),
        "end_at": (dt.datetime.fromisoformat(payload["end_at"]) + dt.timedelta(minutes=90)).isoformat(),
    }
    require(call("bookings", requester, same_day_payload), 409)
    require(call(f"admin/halls/{hall}", admin, method="DELETE"), 409)
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        latest = require(call(path, admin), 200)
        if latest["status"] == "CALENDAR_SYNCED":
            break
        time.sleep(1)
    else:
        raise AssertionError("Calendar did not sync within 30 seconds. Run this check with the default local calendar.")
    assert latest["history"][-1]["status"] == "CALENDAR_SYNCED"
    assert f"UID:booking-{saved['id']}@campus.test".encode() in require(call("calendar.ics"), 200)
    require(call(path + "/cancel", admin, {"reason": "Demo cancellation"}), 200)
    require(call(f"admin/halls/{hall}", admin, method="DELETE"), 204)
    assert hall not in {row["id"] for row in require(call("halls"), 200)}
    print("PASS: category, dates, capacity, 5 MB upload and download, approval, day conflict, calendar sync, cancellation and hall removal.")


def docker(*args, check=True):
    return subprocess.run(["docker", *args], check=check, text=True, capture_output=True, timeout=30)


def restart_count(container):
    return int(docker("inspect", "--format", "{{.RestartCount}}", container).stdout.strip())


def availability():
    admin, requester = map(login, ("admin", "requester"))
    hall = add_hall(admin, "Restart")
    saved = require(call("bookings", requester, booking(hall, "Durable crash demonstration")), 201)
    path = f"bookings/{saved['id']}"
    container = docker("compose", "ps", "-q", "api").stdout.strip()
    if not container:
        raise AssertionError("No running Compose API container. Run this from the project folder.")

    before = restart_count(container)
    print(f"Saved booking #{saved['id']}, restart count {before}. Crashing the API process.", flush=True)
    crash = docker("compose", "exec", "-T", "api", "sh", "-c", "kill -KILL 1", check=False)
    if crash.returncode and "kill:" in crash.stderr:
        raise AssertionError(f"Could not crash the API process: {crash.stderr.strip()}")

    deadline = time.monotonic() + 90
    recovered = None
    while time.monotonic() < deadline:
        if restart_count(container) > before:
            try:
                status, candidate = call(path, requester)
                if status == 200:
                    recovered = candidate
                    break
            except (urllib.error.URLError, TimeoutError, OSError):
                pass
        time.sleep(1)
    if recovered is None:
        raise AssertionError("API did not restart and return the saved booking within 90 seconds.")
    for key in ("id", "hall_id", "title", "status", "start_at", "end_at", "history"):
        if recovered[key] != saved[key]:
            raise AssertionError(f"Committed booking field changed after restart: {key}")
    print(f"PASS: restart count {restart_count(container)}. Booking #{saved['id']} and its history survived.")
    require(call(path + "/cancel", admin, {}), 200)
    require(call(f"admin/halls/{hall}", admin, method="DELETE"), 204)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", choices=["consistency", "availability", "workflow"], default="consistency", nargs="?")
    scenario = parser.parse_args().scenario
    {"consistency": consistency, "availability": availability, "workflow": workflow}[scenario]()
