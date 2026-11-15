'use client';
import { useCallback, useEffect, useRef, useState } from 'react';

type Org = { id: string; name: string };
type Instance = {
  id: string; name: string; host: string; port: number; database: string; username: string; sslmode: string;
  lastTestOk: boolean | null; lastTestAt: string | null; lastTestMessage: string | null;
};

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

type Row = Record<string, string | number | null>;
type Activity = { collectedAt: string; statementsNote?: string } & Record<string, Row[] | string | undefined>;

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
  const [error, setError] = useState<string>();
  const [activity, setActivity] = useState<{ name: string; data: Activity }>();
  const authForm = useRef<HTMLFormElement>(null);

  const guard = async (fn: () => Promise<void>) => {
    setError(undefined);
    try { await fn(); } catch (e) { setError((e as Error).message); }
  };

  const load = useCallback((t: string) => guard(async () => {
    const o = await call<Org[]>('/organisations', {}, t);
    setOrgs(o);
    setInstances(o.length ? await call<Instance[]>('/instances', {}, t) : []);
  }), []);

  useEffect(() => { if (token) load(token); }, [token, load]);

  const auth = (mode: 'login' | 'register') => guard(async () => {
    const f = Object.fromEntries(new FormData(authForm.current!)) as Record<string, string>;
    if (mode === 'register') await call('/auth/register', { method: 'POST', body: JSON.stringify(f) });
    const r = await call<{ accessToken: string }>('/auth/login', { method: 'POST', body: JSON.stringify(f) });
    setToken(r.accessToken);
  });

  const submit = (path: string, build: (f: Record<string, string>) => unknown) => (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = e.currentTarget;
    guard(async () => {
      const f = Object.fromEntries(new FormData(form)) as Record<string, string>;
      await call(path, { method: 'POST', body: JSON.stringify(build(f)) }, token);
      form.reset();
      await load(token!);
    });
  };

  const test = (id: string) => guard(async () => {
    await call(`/instances/${id}/test-connection`, { method: 'POST' }, token);
    await load(token!);
  });

  const snapshot = (i: Instance) => guard(async () => {
    setActivity({ name: i.name, data: await call<Activity>(`/instances/${i.id}/activity`, {}, token) });
  });

  return (
    <main>
      <h1>DBForensics</h1>
      {error && <p role="alert" style={{ color: 'crimson' }}>{error}</p>}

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
              <thead><tr><th align="left">Name</th><th align="left">Target</th><th align="left">Last test</th><th /></tr></thead>
              <tbody>
                {instances.map((i) => (
                  <tr key={i.id}>
                    <td>{i.name}</td>
                    <td>{i.username}@{i.host}:{i.port}/{i.database} ({i.sslmode})</td>
                    <td>{i.lastTestAt ? `${i.lastTestOk ? 'OK' : 'FAILED'}: ${i.lastTestMessage}` : 'never'}</td>
                    <td><button onClick={() => test(i.id)}>Test</button> <button onClick={() => snapshot(i)}>Activity</button></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {activity && (
            <section>
              <h3>Activity: {activity.name} <small>({activity.data.collectedAt})</small></h3>
              <Rows title="Sessions by state" rows={activity.data.sessionsByState} />
              <Rows title="Open transactions" rows={activity.data.longTransactions} />
              <Rows title="Blocked sessions" rows={activity.data.blocking} />
              <Rows title="Database counters" rows={activity.data.database} />
              <Rows title="Top statements by total time" rows={activity.data.topStatements} />
              {activity.data.statementsNote && <p>{activity.data.statementsNote}</p>}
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
