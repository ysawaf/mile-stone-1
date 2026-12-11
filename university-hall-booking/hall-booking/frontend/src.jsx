import React, { useEffect, useState } from 'react';
import { createRoot } from 'react-dom/client';
import './style.css';

const PENDING = ['SUBMITTED', 'UNDER_REVIEW', 'CONFLICT_CHECK_PASSED'];
const RESERVED = ['APPROVED', 'CALENDAR_SYNCED'];
const TABS = {
  Halls: 'halls', Bookings: 'bookings', Calendar: 'schedule',
  Users: 'admin/users', Analytics: 'admin/analytics', Audit: 'admin/audit',
};
const LABELS = {
  SUBMITTED: 'Submitted', UNDER_REVIEW: 'Under Review', CONFLICT_CHECK_PASSED: 'Conflict Check Passed',
  APPROVED: 'Approved', CALENDAR_SYNCED: 'Calendar Synced', COMPLETED: 'Completed',
  REJECTED: 'Rejected', CANCELLED: 'Cancelled',
};

function formValues(event) {
  event.preventDefault();
  return Object.fromEntries(new FormData(event.currentTarget));
}

function dateTime(value, zone, timeStyle = 'short') {
  return new Date(value).toLocaleString(undefined, { dateStyle: 'medium', timeStyle, timeZone: zone });
}

function bookingActions(status, role) {
  if (role === 'REQUESTER') {
    return PENDING.includes(status) || RESERVED.includes(status) ? ['cancel'] : [];
  }
  if (PENDING.includes(status)) {
    return [...(status === 'SUBMITTED' ? ['review'] : []), 'approve', 'reject', 'cancel'];
  }
  return RESERVED.includes(status) ? ['cancel'] : [];
}

function App() {
  const [user, setUser] = useState(() => JSON.parse(sessionStorage.getItem('user') || 'null'));
  const [tab, setTab] = useState(user ? 'Halls' : 'Sign in');
  const [rows, setRows] = useState([]);
  const [categories, setCategories] = useState([]);
  const [zone, setZone] = useState('Africa/Cairo');
  const [selectedHall, setSelectedHall] = useState(null);
  const [detail, setDetail] = useState(null);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);

  async function request(path, { method = 'GET', body, download = false, signal } = {}) {
    const headers = user ? { Authorization: 'Bearer ' + user.token } : {};
    const options = { method, headers, signal, cache: 'no-store' };
    if (body instanceof FormData) {
      options.body = body;
    } else if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
      options.body = JSON.stringify(body);
    }
    const response = await fetch('/api/v1/' + path, options);
    if (response.status === 401 && user) {
      sessionStorage.removeItem('user');
      setUser(null);
      setTab('Sign in');
      throw new Error('Your session ended. Sign in again.');
    }
    if (!response.ok) {
      const data = response.headers.get('content-type')?.includes('json')
        ? await response.json().catch(() => ({})) : {};
      const fallback = response.status === 413 ? 'The attachment must be 5 MB or smaller.'
        : response.status >= 500 ? 'The booking service is temporarily unavailable.'
        : 'The request could not be completed.';
      throw new Error(data.detail || data.title || data.message || fallback);
    }
    if (download) return response.blob();
    return response.status === 204 ? null : response.json();
  }

  async function load(currentTab, signal) {
    if (currentTab === 'Manage halls') {
      const [halls, names] = await Promise.all([
        request('halls', { signal }), request('admin/categories', { signal }),
      ]);
      setRows(halls);
      setCategories(names);
    } else if (TABS[currentTab]) {
      setRows(await request(TABS[currentTab], { signal }));
    }
  }

  useEffect(() => {
    const controller = new AbortController();
    request('settings', { signal: controller.signal })
      .then(settings => setZone(settings.campus_zone)).catch(() => {});
    return () => controller.abort();
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    load(tab, controller.signal).catch(problem => {
      if (problem.name !== 'AbortError') setError(problem.message);
    });
    return () => controller.abort();
  }, [tab, user]);

  async function run(action) {
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await action();
    } catch (problem) {
      setError(problem.message);
    } finally {
      setBusy(false);
    }
  }

  function navigate(next) {
    if (next === tab) return;
    setRows([]);
    setSelectedHall(null);
    setDetail(null);
    setError('');
    setNotice('');
    setTab(next);
  }

  function login(event) {
    const body = formValues(event);
    run(async () => {
      const account = await request('auth/login', { method: 'POST', body });
      sessionStorage.setItem('user', JSON.stringify(account));
      navigate('Halls');
      setUser(account);
    });
  }

  function submit(event) {
    const { document, ...values } = formValues(event);
    run(async () => {
      const start = new Date(values.start_at);
      const end = new Date(values.end_at);
      if (!(end > start)) throw new Error('End date and time must be after the start.');
      const booking = {
        ...values, hall_id: selectedHall.id, capacity: Number(values.capacity),
        start_at: start.toISOString(), end_at: end.toISOString(),
      };
      let body = booking;
      if (document.size) {
        if (document.size > 5 * 1024 * 1024) throw new Error('The attachment must be 5 MB or smaller.');
        body = new FormData();
        body.append('booking', new Blob([JSON.stringify(booking)], { type: 'application/json' }));
        body.append('document', document);
      }
      const saved = await request('bookings', { method: 'POST', body });
      navigate('Bookings');
      setNotice('Request #' + saved.id + ' submitted.');
    });
  }

  function updateBooking(booking, action) {
    const needsReason = action === 'reject' || action === 'cancel';
    const reason = needsReason ? window.prompt(action === 'reject' ? 'Reject this request? Enter an optional reason.'
      : 'Cancel this booking? Enter an optional reason.') : '';
    if (reason === null) return;
    run(async () => {
      const saved = await request('bookings/' + booking.id + '/' + action, { method: 'POST', body: { reason } });
      if (detail?.id === booking.id) setDetail(saved);
      await load('Bookings');
      setNotice('Booking #' + booking.id + ' · ' + LABELS[saved.status]);
    });
  }

  function downloadDocument() {
    run(async () => {
      const file = await request('bookings/' + detail.id + '/document', { download: true });
      const url = URL.createObjectURL(file);
      const link = document.createElement('a');
      link.href = url;
      link.download = detail.document;
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    });
  }

  const navigation = user
    ? ['Halls', 'Bookings', 'Calendar', ...(user.role === 'ADMIN' ? ['Manage halls', 'Users', 'Analytics', 'Audit'] : [])]
    : ['Sign in', 'Halls', 'Calendar'];

  return <>
    <header>
      <strong>Campus Spaces</strong>
      <span>University event & hall booking</span>
      {user && <button disabled={busy} onClick={() => {
        sessionStorage.removeItem('user');
        setUser(null);
        navigate('Sign in');
      }}>Sign out · {user.role}</button>}
    </header>
    <main>
      <nav aria-label="Main navigation">
        {navigation.map(item => <button key={item} className={tab === item ? 'active' : ''}
          disabled={busy} onClick={() => navigate(item)}>{item}</button>)}
      </nav>
      <h1>{tab}</h1>
      {error && <p className="error" role="alert">{error}</p>}
      {notice && <p className="notice" role="status">{notice}</p>}

      {tab === 'Sign in' && <section className="login">
        <form onSubmit={login}>
          <label>Email<input name="email" type="email" defaultValue="requester@campus.test" autoComplete="username" required /></label>
          <label>Password<input name="password" type="password" defaultValue="Demo123!" autoComplete="current-password" required /></label>
          <button disabled={busy}>Sign in</button>
        </form>
        <small>Demo accounts at campus.test use Demo123!</small>
      </section>}

      {tab === 'Halls' && !selectedHall && <>
        <form className="filters" onSubmit={event => {
          const filters = new URLSearchParams(formValues(event));
          if (!filters.get('capacity')) filters.delete('capacity');
          run(async () => setRows(await request('halls?' + filters)));
        }}>
          <label>Minimum seats<input name="capacity" type="number" min="0" /></label>
          <label>Building<input name="building" /></label>
          <label>Equipment<input name="equipment" /></label>
          <button disabled={busy}>Search</button>
        </form>
        <div className="cards">
          {rows.map(hall => <article key={hall.id}>
            <small>{hall.category} · {hall.building}</small>
            <h2>{hall.name}</h2>
            <p>{hall.capacity} seats</p>
            {hall.equipment && <p>{hall.equipment}</p>}
            {user?.role === 'REQUESTER' && <button disabled={busy}
              onClick={() => { setError(''); setSelectedHall(hall); }}>Request hall</button>}
          </article>)}
        </div>
      </>}
      {tab === 'Halls' && selectedHall && <article>
        <button className="secondary" disabled={busy} onClick={() => { setError(''); setSelectedHall(null); }}>Back to halls</button>
        <h2>Request {selectedHall.name}</h2>
        <p>Enter times in your device’s time zone. Reservations are checked by campus date ({zone}).</p>
        <form onSubmit={submit}>
          <label>Event title<input name="title" required /></label>
          <div className="form-row">
            <label>Start<input name="start_at" type="datetime-local" required /></label>
            <label>End<input name="end_at" type="datetime-local" required /></label>
          </div>
          <label>Attendees<input name="capacity" type="number" min="1" max={selectedHall.capacity} required /></label>
          <label>Equipment requested<input name="equipment" /></label>
          <label>Event poster or document (optional, up to 5 MB)<input name="document" type="file" /></label>
          <button disabled={busy}>{busy ? 'Submitting…' : 'Submit request'}</button>
        </form>
      </article>}

      {tab === 'Manage halls' && user?.role === 'ADMIN' && <>
        <article><h2>Add hall category</h2>
          <form onSubmit={event => {
            const body = formValues(event);
            const form = event.currentTarget;
            run(async () => {
              const saved = await request('admin/categories', { method: 'POST', body });
              await load('Manage halls');
              form.reset();
              setNotice('Category available · ' + saved.name);
            });
          }}>
            <label>Category name<input name="name" required /></label>
            <button disabled={busy}>Add category</button>
          </form>
        </article>
        <article><h2>Add or update a hall</h2>
          <p>Use the same hall name to update its details or restore a removed hall.</p>
          <form onSubmit={event => {
            const body = formValues(event);
            const form = event.currentTarget;
            run(async () => {
              const hall = await request('admin/halls', { method: 'POST', body });
              await load('Manage halls');
              form.reset();
              setNotice('Hall saved · ' + hall.name);
            });
          }}>
            <div className="form-row">
              <label>Hall name<input name="name" required /></label>
              <label>Building or location<input name="building" required /></label>
            </div>
            <div className="form-row">
              <label>Category<select name="category" required defaultValue="">
                <option value="" disabled>Select a category</option>
                {categories.map(name => <option key={name}>{name}</option>)}
              </select></label>
              <label>Capacity<input name="capacity" type="number" min="1" required /></label>
            </div>
            <label>Equipment<input name="equipment" /></label>
            <button disabled={busy}>Save hall</button>
          </form>
        </article>
        <div className="cards">{rows.map(hall => <article key={hall.id}>
          <h2>{hall.name}</h2><p>{hall.building} · {hall.category} · {hall.capacity} seats</p>
          <button className="danger" disabled={busy} onClick={() => {
            if (window.confirm('Remove ' + hall.name + ' from the hall catalog?')) {
              run(async () => {
                await request('admin/halls/' + hall.id, { method: 'DELETE' });
                await load('Manage halls');
                setNotice('Hall removed · ' + hall.name);
              });
            }
          }}>Remove hall</button>
        </article>)}</div>
      </>}

      {tab === 'Bookings' && <>
        <button className="secondary" disabled={busy} onClick={() => run(async () => {
          await load('Bookings');
          if (detail) setDetail(await request('bookings/' + detail.id));
        })}>Refresh bookings</button>
        {detail && <article className="detail">
          <h2>Booking #{detail.id} history</h2>
          <p>{detail.title} · {LABELS[detail.status]}</p>
          <ol>{detail.history.map(entry => <li key={entry.id}>
            <strong>{LABELS[entry.status] || entry.status}</strong> · <time dateTime={entry.ts}>{dateTime(entry.ts, zone, 'medium')}</time>
            <small> · {entry.actor ? 'User #' + entry.actor : 'System'}</small>
          </li>)}</ol>
          {detail.document && <button disabled={busy} onClick={downloadDocument}>Download {detail.document}</button>}
          <button className="secondary" disabled={busy} onClick={() => setDetail(null)}>Close</button>
        </article>}
        <div className="cards">{rows.map(booking => <article key={booking.id}>
          <small>#{booking.id} · {LABELS[booking.status] || booking.status}</small>
          <h2>{booking.title}</h2>
          <p>{booking.hall_name} · {booking.capacity} attendees</p>
          <p>{dateTime(booking.start_at, zone)} – {dateTime(booking.end_at, zone)}</p>
          {booking.equipment && <p>Equipment · {booking.equipment}</p>}
          {booking.reason && <p>{booking.reason}</p>}
          <button className="secondary" disabled={busy} onClick={() => run(async () => {
            setDetail(await request('bookings/' + booking.id));
          })}>History & document</button>
          {bookingActions(booking.status, user?.role).map(action => <button key={action}
            className={['reject', 'cancel'].includes(action) ? 'danger' : ''}
            disabled={busy} onClick={() => updateBooking(booking, action)}>
            {{ review: 'Start review', approve: 'Approve', reject: 'Reject', cancel: 'Cancel' }[action]}
          </button>)}
        </article>)}</div>
      </>}

      {tab === 'Calendar' && <>
        <p>Campus times ({zone}) · <a href="/api/v1/calendar.ics">Download synced calendar</a></p>
        {rows.length === 0 && <p>No upcoming reservations.</p>}
        <div className="cards">{rows.map((slot, index) => <article key={index}>
          <h2>{slot.hall_name}</h2>
          <p>{dateTime(slot.start_at, zone)} – {dateTime(slot.end_at, zone)}</p>
        </article>)}</div>
      </>}

      {['Users', 'Analytics', 'Audit'].includes(tab) && <div className="cards">{rows.map((row, index) => <article key={row.id || index}>
        <h2>{row.name || row.action || 'Record #' + row.id}</h2>
        {Object.entries(row).filter(([key]) => !['name', 'action', 'role'].includes(key)).map(([key, value]) =>
          <p key={key}><small>{key.replaceAll('_', ' ')} · </small>{key === 'ts' ? dateTime(value, zone) : String(value ?? 'System')}</p>
        )}
        {tab === 'Users' && <label>Role<select value={row.role} disabled={busy} onChange={event => {
          const role = event.target.value;
          run(async () => {
            await request('admin/users/' + row.id + '/role', { method: 'PUT', body: { role } });
            await load('Users');
          });
        }}>{['REQUESTER', 'STAFF', 'ADMIN'].map(role => <option key={role}>{role}</option>)}</select></label>}
      </article>)}</div>}
    </main>
  </>;
}

createRoot(document.getElementById('root')).render(<App />);
