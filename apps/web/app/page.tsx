'use client';
import { useCallback, useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';

type Org = { id: string; name: string };
type Instance = {
  id: string; name: string; host: string; port: number; database: string; username: string; sslmode: string;
  lastTestOk: boolean | null; lastTestAt: string | null; lastTestMessage: string | null;
  collecting: boolean; lastCollectAt: string | null; lastCollectError: string | null;
};
type Incident = { id: string; instanceId: string; title: string; windowStart: string; windowEnd: string; createdAt: string };
type Point = {
  id: string; seq: number; observedAt: string; hash: string;
  blockedSessions: number | null; longestXactSeconds: number | null; deadlocks: number | null;
};
type Verify = { ok: boolean; records: number; headHash?: string | null; brokenAtSeq?: number; problem?: string };
type Row = Record<string, string | number | null>;
type Activity = { collectedAt: string; statementsNote?: string } & Record<string, Row[] | string | undefined>;

async function call<T>(path: string, init: RequestInit = {}, token?: string): Promise<T> {
  const r = await fetch(`/api/v1${path}`, {
    ...init,
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
  });
  if (!r.ok) {
    const p = await r.json().catch(() => null);
    throw new Error(p?.detail ?? `${r.status} ${r.statusText}`);
  }
  const text = await r.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

function Rows({ title, rows }: { title: string; rows?: Row[] | string }) {
  if (typeof rows === 'string' || !rows) return null;
  return (
    <>
      <h4>{title}</h4>
      {rows.length === 0 ? <p>None right now.</p> : (
        <table cellPadding={4}>
          <thead><tr>{Object.keys(rows[0]).map((k) => <th key={k} align="left">{k}</th>)}</tr></thead>
          <tbody>{rows.map((r, i) => <tr key={i}>{Object.values(r).map((v, j) => <td key={j}>{String(v ?? '')}</td>)}</tr>)}</tbody>
        </table>
      )}
    </>
  );
}

export default function Home() {
  // shortcut: token lives in memory only (safe from XSS theft, lost on reload); upgrade with refresh tokens in Phase 9.
  const [token, setToken] = useState<string>();
  const [orgs, setOrgs] = useState<Org[]>();
  const [instances, setInstances] = useState<Instance[]>([]);
  const [incidents, setIncidents] = useState<Incident[]>([]);
  const [error, setError] = useState<string>();
  const [notice, setNotice] = useState<string>();
  const [activity, setActivity] = useState<{ name: string; data: Activity }>();
  const [timeline, setTimeline] = useState<{ title: string; points: Point[] }>();
  const authForm = useRef<HTMLFormElement>(null);

  const guard = async (fn: () => Promise<void>) => {
    setError(undefined);
    try { await fn(); } catch (e) { setError((e as Error).message); }
  };

  const load = useCallback((t: string) => guard(async () => {
    const o = await call<Org[]>('/organisations', {}, t);
    setOrgs(o);
    if (o.length) {
      setInstances(await call<Instance[]>('/instances', {}, t));
      setIncidents(await call<Incident[]>('/incidents', {}, t));
    }
  }), []);

  useEffect(() => { if (token) load(token); }, [token, load]);

  const auth = (mode: 'login' | 'register') => guard(async () => {
    const f = Object.fromEntries(new FormData(authForm.current!)) as Record<string, string>;
    if (mode === 'register') await call('/auth/register', { method: 'POST', body: JSON.stringify(f) });
    const r = await call<{ accessToken: string }>('/auth/login', { method: 'POST', body: JSON.stringify(f) });
    setToken(r.accessToken);
  });

  const submit = (path: string, build: (f: Record<string, string>) => unknown) => (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = e.currentTarget;
    guard(async () => {
      const f = Object.fromEntries(new FormData(form)) as Record<string, string>;
      await call(path, { method: 'POST', body: JSON.stringify(build(f)) }, token);
      form.reset();
      await load(token!);
    });
  };

  const test = (i: Instance) => guard(async () => {
    await call(`/instances/${i.id}/test-connection`, { method: 'POST' }, token);
    await load(token!);
  });
  const snapshot = (i: Instance) => guard(async () => {
    setActivity({ name: i.name, data: await call<Activity>(`/instances/${i.id}/activity`, {}, token) });
  });
  const collectNow = (i: Instance) => guard(async () => {
    const r = await call<{ seq: number }>(`/instances/${i.id}/collect`, { method: 'POST' }, token);
    setNotice(`${i.name}: stored evidence record #${r.seq}`);
    await load(token!);
  });
  const toggleCollector = (i: Instance) => guard(async () => {
    await call(`/instances/${i.id}/collectors/${i.collecting ? 'stop' : 'start'}`, { method: 'POST' }, token);
    await load(token!);
  });
  const verify = (i: Instance) => guard(async () => {
    const v = await call<Verify>(`/instances/${i.id}/evidence/verify`, {}, token);
    setNotice(v.ok
      ? `${i.name}: chain intact, ${v.records} records`
      : `${i.name}: CHAIN BROKEN at record #${v.brokenAtSeq} (${v.problem})`);
  });
  const showTimeline = (inc: Incident) => guard(async () => {
    setTimeline({ title: inc.title, points: await call<Point[]>(`/incidents/${inc.id}/timeline`, {}, token) });
  });

  const nameOf = (id: string) => instances.find((i) => i.id === id)?.name ?? id;

  return (
    <main>
      <h1>DBForensics</h1>
      {error && <p role="alert" style={{ color: 'crimson' }}>{error}</p>}
      {notice && <p>{notice}</p>}

      {!token && (
        <form ref={authForm} onSubmit={(e) => { e.preventDefault(); auth('login'); }}>
          <h2>Sign in</h2>
          <p><input name="email" type="email" placeholder="email" required /></p>
          <p><input name="password" type="password" placeholder="password (12+ chars)" minLength={12} required /></p>
          <button type="submit">Log in</button>{' '}
          <button type="button" onClick={() => auth('register')}>Register and log in</button>
        </form>
      )}

      {token && orgs && orgs.length === 0 && (
        <form onSubmit={submit('/organisations', (f) => ({ name: f.name }))}>
          <h2>Create your organisation</h2>
          <input name="name" placeholder="organisation name" required maxLength={100} />{' '}
          <button type="submit">Create</button>
        </form>
      )}

      {token && orgs && orgs.length > 0 && (
        <>
          <h2>{orgs[0].name}: database instances</h2>
          {instances.length === 0 ? <p>No instances registered yet.</p> : (
            <table cellPadding={6}>
              <thead><tr><th align="left">Name</th><th align="left">Target</th><th align="left">Status</th><th /></tr></thead>
              <tbody>
                {instances.map((i) => (
                  <tr key={i.id}>
                    <td>{i.name}</td>
                    <td>{i.username}@{i.host}:{i.port}/{i.database} ({i.sslmode})</td>
                    <td>
                      <div>Test: {i.lastTestAt ? `${i.lastTestOk ? 'OK' : 'FAILED'}: ${i.lastTestMessage}` : 'never'}</div>
                      <div>
                        Collector: {i.collecting ? 'ON' : 'off'}
                        {i.lastCollectAt ? `, last stored ${new Date(i.lastCollectAt).toLocaleTimeString()}` : ''}
                        {i.lastCollectError ? `, last error: ${i.lastCollectError}` : ''}
                      </div>
                    </td>
                    <td>
                      <button onClick={() => test(i)}>Test</button>{' '}
                      <button onClick={() => snapshot(i)}>Activity</button>{' '}
                      <button onClick={() => collectNow(i)}>Collect now</button>{' '}
                      <button onClick={() => toggleCollector(i)}>{i.collecting ? 'Stop collector' : 'Start collector'}</button>{' '}
                      <button onClick={() => verify(i)}>Verify chain</button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          {activity && (
            <section>
              <h3>Activity: {activity.name} <small>({activity.data.collectedAt}, live, not stored)</small></h3>
              <Rows title="Sessions by state" rows={activity.data.sessionsByState} />
              <Rows title="Open transactions" rows={activity.data.longTransactions} />
              <Rows title="Blocked sessions" rows={activity.data.blocking} />
              <Rows title="Database counters" rows={activity.data.database} />
              <Rows title="Top statements by total time" rows={activity.data.topStatements} />
              {activity.data.statementsNote && <p>{activity.data.statementsNote}</p>}
            </section>
          )}

          <h2>Incidents</h2>
          {incidents.length === 0 ? <p>No incidents yet.</p> : (
            <table cellPadding={6}>
              <thead><tr><th align="left">Title</th><th align="left">Instance</th><th align="left">Window</th><th /></tr></thead>
              <tbody>
                {incidents.map((n) => (
                  <tr key={n.id}>
                    <td>{n.title}</td>
                    <td>{nameOf(n.instanceId)}</td>
                    <td>{new Date(n.windowStart).toLocaleString()} to {new Date(n.windowEnd).toLocaleString()}</td>
                    <td><button onClick={() => showTimeline(n)}>Timeline</button></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {instances.length > 0 && (
            <form onSubmit={submit('/incidents', (f) => ({
              instanceId: f.instanceId,
              title: f.title,
              windowStart: new Date(Date.now() - Number(f.minutes) * 60000).toISOString(),
              windowEnd: new Date().toISOString(),
            }))}>
              <h3>Open an incident</h3>
              <select name="instanceId" required>{instances.map((i) => <option key={i.id} value={i.id}>{i.name}</option>)}</select>{' '}
              <input name="title" placeholder="title" required maxLength={200} />{' '}
              <label>last <input name="minutes" type="number" defaultValue={30} min={1} max={1440} required style={{ width: 60 }} /> minutes</label>{' '}
              <button type="submit">Create</button>
            </form>
          )}

          {timeline && (
            <section>
              <h3>Timeline: {timeline.title}</h3>
              {timeline.points.length === 0 ? <p>No stored evidence in this window. Start a collector or press Collect now.</p> : (
                <table cellPadding={4}>
                  <thead><tr>
                    <th align="left">#</th><th align="left">observed</th><th align="left">blocked sessions</th>
                    <th align="left">longest open xact (s)</th><th align="left">deadlocks (counter)</th><th align="left">hash</th>
                  </tr></thead>
                  <tbody>
                    {timeline.points.map((p) => (
                      <tr key={p.id}>
                        <td>{p.seq}</td>
                        <td>{new Date(p.observedAt).toLocaleTimeString()}</td>
                        <td>{p.blockedSessions ?? ''}</td>
                        <td>{p.longestXactSeconds != null ? p.longestXactSeconds.toFixed(1) : ''}</td>
                        <td>{p.deadlocks ?? ''}</td>
                        <td><code>{p.hash.slice(0, 12)}</code></td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </section>
          )}

          <form onSubmit={submit('/instances', (f) => ({ ...f, port: Number(f.port) }))}>
            <h3>Register an instance</h3>
            <p>Use a least-privilege monitoring role. Superuser roles are refused.</p>
            <p>
              <input name="name" placeholder="name" required />{' '}
              <input name="host" placeholder="host" required />{' '}
              <input name="port" type="number" defaultValue={5432} min={1} max={65535} required />
            </p>
            <p>
              <input name="database" placeholder="database" required />{' '}
              <input name="username" placeholder="username" required />{' '}
              <input name="password" type="password" placeholder="password" required />
            </p>
            <p>
              <label>SSL mode{' '}
                <select name="sslmode" defaultValue="verify-full">
                  <option>verify-full</option><option>verify-ca</option><option>require</option><option>disable</option>
                </select>
              </label>{' '}
              <button type="submit">Register</button>
            </p>
          </form>
        </>
      )}
    </main>
  );
}
