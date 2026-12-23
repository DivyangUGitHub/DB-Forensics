'use client';
import { useCallback, useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import SecurityPanel from './SecurityPanel';
import type { Api } from './SecurityPanel';

type Org = { id: string; name: string; role: string };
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
type GNode = {
  pid: number; depth: number; usename: string | null; state: string | null; waitEvent: string | null; xactSeconds: number | null;
  waitsFor: { locktype: string; mode: string; relation: string | null; kind: string; meaning: string } | null;
};
type GEdge = { blocker: number; blocked: number; waitSeconds: number | null };
type Graph = {
  evidenceId: string; observedAt: string; nodes: GNode[]; edges: GEdge[];
  roots: { pid: number; blockedTotal: number; longestChain: number[] }[]; cycles: number[][];
};
type DepGraph = {
  snapshotsInWindow: number; snapshotsWithBlocking: number; peak: Graph | null;
  blockers: { pid: number; waitingSince: string | null; firstSeen: string; lastSeen: string; snapshots: number; maxBlocked: number }[];
  deadlocks: { counterFirst: number | null; counterLast: number | null; increases: { seq: number; observedAt: string; from: number; to: number }[] };
  notes: string[];
};
type QRow = { queryId: string; calls: number; totalMs: number; meanMs: number; rows: number; sharePct: number };
type QChange = {
  queryId: string; status: string; calls: number; meanMs: number; baselineMeanMs: number | null; ratio: number | null;
  impactMs: number; confidence: string; note: string;
};
type QueryReport = {
  windowStart: string; windowEnd: string; baselineStart: string; snapshotsInWindow: number; snapshotsInBaseline: number;
  top: QRow[]; changes: QChange[]; notes: string[];
};
type PlanSummary = {
  evidenceId: string; capturedAt: string; limitations: string;
  nodes: { nodeType: string; relation: string | null; index: string | null; planRows: number | null; totalCost: number | null; condition: string | null }[];
  findings: { finding: string; confidence: string; evidence: string; alternatives: string[]; nextStep: string }[];
};
type Replay = {
  id: string; incidentId: string | null; scenario: string; seed: number; status: string; exact: boolean;
  createdAt: string; finishedAt: string | null; error: string | null;
};
type Finding = {
  rule: string; title: string; confidence: string; basis: string; statement: string; evidenceIds: string[]; evidenceOmitted: number;
  firstSeen: string | null; lastSeen: string | null; alternatives: string[]; recommendations: string[]; limitations: string[];
};
type RcReport = {
  sha256: string; sha256Ok: boolean;
  report: {
    reportId: string; generatedAt: string; incidentTitle: string; evidenceDigest: { snapshots: number; truncated: boolean; sha256: string };
    report: {
      engine: string; summary: string; findings: Finding[]; limitations: string[];
      checks: { rule: string; outcome: string; reason: string }[];
      coverage: { snapshots: number; maxGapSeconds: number | null; expectedIntervalSeconds: number };
      integrity: { ok: boolean; records: number; brokenAtSeq: number | null; problem: string | null };
    };
  };
};
type AiStatus = { enabled: boolean; provider: string; model: string };
type AiRow = {
  id: string; incidentId: string; provider: string; model: string; status: 'queued' | 'running' | 'done' | 'failed';
  createdAt: string; finishedAt: string | null; inputTokens: number; outputTokens: number;
  toolCalls: number; refusedCalls: number; error: string | null;
};
type AiOutput = {
  summary: string; nextSteps: string[]; caveats: string[];
  findings: { statement: string; confidence: string; evidenceIds: string[]; droppedCitations: string[]; supported: boolean }[];
  diagnosticSql: { index: number; sql: string; purpose: string; review: 'proposed' | 'rejected'; reviewReason: string }[];
  validation: { droppedCitations: number; unsupportedFindings: number; rejectedSql: number; evidenceIdsSeen: number };
};
type AiDetail = {
  investigation: AiRow; output: AiOutput | null; notice: string;
  sqlDecisions: { sqlIndex: number; decision: 'approved' | 'rejected'; note: string | null; decidedAt: string }[];
};
type AiAudit = { id: number; at: string; kind: string; detailJson: string };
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

function GraphView({ g }: { g: Graph }) {
  const colW = 240, rowH = 100, nodeW = 200, nodeH = 76;
  const cols = new Map<number, GNode[]>();
  g.nodes.forEach((n) => cols.set(n.depth, [...(cols.get(n.depth) ?? []), n]));
  const pos = new Map<number, { x: number; y: number }>();
  let maxRows = 0;
  cols.forEach((arr, d) => {
    arr.forEach((n, i) => pos.set(n.pid, { x: 20 + d * colW, y: 20 + i * rowH }));
    maxRows = Math.max(maxRows, arr.length);
  });
  const maxDepth = Math.max(0, ...g.nodes.map((n) => n.depth));
  const rootPids = new Set(g.roots.map((r) => r.pid));
  const cyclePids = new Set(g.cycles.flat());
  return (
    <div style={{ overflowX: 'auto' }}>
      <svg width={40 + (maxDepth + 1) * colW} height={40 + maxRows * rowH} role="img" aria-label="lock wait graph">
        <defs>
          <marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto">
            <path d="M0,0 L10,5 L0,10 z" fill="currentColor" />
          </marker>
        </defs>
        {g.edges.map((e, i) => {
          const a = pos.get(e.blocker), b = pos.get(e.blocked);
          if (!a || !b) return null;
          const same = a.x === b.x;
          const x1 = same ? a.x + nodeW / 2 : a.x + nodeW, y1 = same ? a.y + nodeH : a.y + nodeH / 2;
          const x2 = same ? b.x + nodeW / 2 : b.x, y2 = same ? b.y : b.y + nodeH / 2;
          return (
            <g key={i}>
              <line x1={x1} y1={y1} x2={x2} y2={y2} stroke="currentColor" markerEnd="url(#arrow)" />
              <text x={(x1 + x2) / 2} y={(y1 + y2) / 2 - 4} fontSize="11" textAnchor="middle" fill="currentColor">
                {e.waitSeconds != null ? `${e.waitSeconds.toFixed(0)}s` : ''}
              </text>
            </g>
          );
        })}
        {g.nodes.map((n) => {
          const p = pos.get(n.pid)!;
          const tag = cyclePids.has(n.pid) ? 'in a wait cycle' : rootPids.has(n.pid) ? 'root blocker' : 'blocked';
          return (
            <g key={n.pid}>
              <rect x={p.x} y={p.y} width={nodeW} height={nodeH} rx="6" fill="none" stroke="currentColor"
                strokeWidth={rootPids.has(n.pid) || cyclePids.has(n.pid) ? 2.5 : 1} />
              <text x={p.x + 8} y={p.y + 18} fontSize="12" fontWeight="bold" fill="currentColor">pid {n.pid}, {tag}</text>
              <text x={p.x + 8} y={p.y + 36} fontSize="11" fill="currentColor">
                {(n.state ?? 'state unknown')}{n.xactSeconds != null ? `, open ${n.xactSeconds.toFixed(0)}s` : ''}
              </text>
              <text x={p.x + 8} y={p.y + 54} fontSize="11" fill="currentColor">
                {n.waitsFor ? `waits: ${n.waitsFor.kind}${n.waitsFor.relation ? ` on ${n.waitsFor.relation}` : ''}` : 'not waiting for a lock'}
              </text>
            </g>
          );
        })}
      </svg>
    </div>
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
  const [dep, setDep] = useState<{ title: string; data: DepGraph }>();
  const [qrep, setQrep] = useState<{ title: string; instanceId: string; data: QueryReport }>();
  const [plan, setPlan] = useState<{ queryId: string; text: string; summary: PlanSummary }>();
  const [replays, setReplays] = useState<Replay[]>([]);
  const [replayView, setReplayView] = useState<string>();
  const [rc, setRc] = useState<RcReport>();
  const [ai, setAi] = useState<AiStatus>();
  const [aiView, setAiView] = useState<{ title: string; detail: AiDetail; audit?: AiAudit[] }>();
  const authForm = useRef<HTMLFormElement>(null);

  const guard = useCallback(async (fn: () => Promise<void>) => {
    setError(undefined);
    try { await fn(); } catch (e) { setError((e as Error).message); }
  }, []);
  const api = useCallback(<T,>(path: string, init?: RequestInit) => call<T>(path, init ?? {}, token), [token]) as Api;

  const load = useCallback((t: string) => guard(async () => {
    const o = await call<Org[]>('/organisations', {}, t);
    setOrgs(o);
    if (o.length) {
      setInstances(await call<Instance[]>('/instances', {}, t));
      setIncidents(await call<Incident[]>('/incidents', {}, t));
      setReplays(await call<Replay[]>('/replays', {}, t));
      setAi(await call<AiStatus>('/ai/status', {}, t)); // needs membership, like everything but organisation setup
    }
  }), [guard]);

  useEffect(() => { if (token) load(token); }, [token, load]);

  useEffect(() => {
    if (!token || !replays.some((r) => r.status === 'queued' || r.status === 'running')) return;
    const timer = setTimeout(() => load(token), 3000);
    return () => clearTimeout(timer);
  }, [token, replays, load]);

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

  const showGraph = (inc: Incident) => guard(async () => {
    setDep({ title: inc.title, data: await call<DepGraph>(`/incidents/${inc.id}/dependency-graph`, {}, token) });
  });

  const showQueries = (inc: Incident) => guard(async () => {
    setPlan(undefined);
    setQrep({ title: inc.title, instanceId: inc.instanceId, data: await call<QueryReport>(`/incidents/${inc.id}/queries`, {}, token) });
  });
  const capturePlan = (instanceId: string, queryId: string) => guard(async () => {
    const r = await call<{ evidenceId: string; normalizedText: string }>(`/instances/${instanceId}/plans`,
      { method: 'POST', body: JSON.stringify({ queryId }) }, token);
    const summary = await call<PlanSummary>(`/evidence/${r.evidenceId}/plan-summary`, {}, token);
    setPlan({ queryId, text: r.normalizedText, summary });
  });

  const makeReport = (inc: Incident) => guard(async () => {
    setRc(await call<RcReport>(`/incidents/${inc.id}/reports`, { method: 'POST' }, token));
  });

  const openInvestigation = async (title: string, id: string) => {
    setAiView({ title, detail: await call<AiDetail>(`/ai/investigations/${id}`, {}, token) });
  };
  const investigate = (inc: Incident) => guard(async () => {
    const r = await call<{ id: string }>(`/ai/incidents/${inc.id}/investigate`, { method: 'POST' }, token);
    await openInvestigation(inc.title, r.id);
  });
  const lastInvestigation = (inc: Incident) => guard(async () => {
    const rows = await call<AiRow[]>(`/ai/incidents/${inc.id}/investigations`, {}, token);
    if (!rows.length) { setNotice(`${inc.title}: no AI investigations yet`); return; }
    await openInvestigation(inc.title, rows[0].id);
  });
  const showAiAudit = () => guard(async () => {
    if (!aiView) return;
    const audit = await call<AiAudit[]>(`/ai/investigations/${aiView.detail.investigation.id}/audit`, {}, token);
    setAiView({ ...aiView, audit });
  });
  const decideSql = (index: number, decision: 'approved' | 'rejected') => guard(async () => {
    if (!aiView) return;
    const id = aiView.detail.investigation.id;
    await call(`/ai/investigations/${id}/sql/${index}/decision`, { method: 'POST', body: JSON.stringify({ decision }) }, token);
    await openInvestigation(aiView.title, id);
  });

  const aiActive = aiView && (aiView.detail.investigation.status === 'queued' || aiView.detail.investigation.status === 'running');
  useEffect(() => {
    if (!aiActive || !aiView) return;
    const timer = setTimeout(() => guard(() => openInvestigation(aiView.title, aiView.detail.investigation.id)), 2000);
    return () => clearTimeout(timer);
  });

  const viewReplay = (r: Replay) => guard(async () => {
    const detail = await call<unknown>(`/replays/${r.id}`, {}, token);
    setReplayView(JSON.stringify(detail, null, 2));
  });

  const nameOf = (id: string) => instances.find((i) => i.id === id)?.name ?? id;

  const role = orgs?.[0]?.role;
  const canWrite = role === 'ORGANISATION_ADMIN' || role === 'INVESTIGATOR';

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
          <p>Your role in {orgs[0].name}: <strong>{orgs[0].role}</strong></p>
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
                    <td><button onClick={() => showTimeline(n)}>Timeline</button> <button onClick={() => showGraph(n)}>Graph</button> <button onClick={() => showQueries(n)}>Queries</button> <button onClick={() => makeReport(n)}>Report</button>{' '}
                      <button onClick={() => investigate(n)} disabled={!ai?.enabled}>Investigate with AI</button>{' '}
                      <button onClick={() => lastInvestigation(n)}>Last AI result</button></td>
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

          {dep && (
            <section>
              <h3>Lock dependencies: {dep.title}</h3>
              <p>
                {dep.data.snapshotsWithBlocking} of {dep.data.snapshotsInWindow} stored snapshots in this window show blocking.
                {dep.data.deadlocks.counterFirst != null
                  ? ` Deadlock counter: ${dep.data.deadlocks.counterFirst} to ${dep.data.deadlocks.counterLast}${dep.data.deadlocks.increases.length ? ` (rose at ${dep.data.deadlocks.increases.map((d) => `#${d.seq}`).join(', ')})` : ''}.`
                  : ''}
              </p>
              {dep.data.peak ? (
                <>
                  <h4>Worst moment: {new Date(dep.data.peak.observedAt).toLocaleTimeString()} (arrows point from blocker to blocked)</h4>
                  <GraphView g={dep.data.peak} />
                  {dep.data.peak.cycles.length > 0 && <p role="alert">Wait cycle between pids {dep.data.peak.cycles.map((c) => c.join(', ')).join(' | ')}.</p>}
                  <Rows title="What each waiting session is waiting for" rows={dep.data.peak.nodes.filter((n) => n.waitsFor).map((n) => ({
                    pid: n.pid, kind: n.waitsFor!.kind, lock: `${n.waitsFor!.locktype} ${n.waitsFor!.mode}`,
                    relation: n.waitsFor!.relation, meaning: n.waitsFor!.meaning,
                  }))} />
                  <Rows title="Blockers across the window" rows={dep.data.blockers.map((b) => ({
                    pid: b.pid, waitingSince: b.waitingSince ? new Date(b.waitingSince).toLocaleTimeString() : 'unknown', firstSeen: new Date(b.firstSeen).toLocaleTimeString(), lastSeen: new Date(b.lastSeen).toLocaleTimeString(),
                    snapshots: b.snapshots, maxBlocked: b.maxBlocked,
                  }))} />
                </>
              ) : <p>No blocking in the stored snapshots of this window.</p>}
              <ul>{dep.data.notes.map((n, i) => <li key={i}><small>{n}</small></li>)}</ul>
            </section>
          )}

          {qrep && (
            <section>
              <h3>Queries: {qrep.title}</h3>
              <p>
                Window {new Date(qrep.data.windowStart).toLocaleTimeString()} to {new Date(qrep.data.windowEnd).toLocaleTimeString()}
                ({qrep.data.snapshotsInWindow} snapshots), compared with the same length before it, from{' '}
                {new Date(qrep.data.baselineStart).toLocaleTimeString()} ({qrep.data.snapshotsInBaseline} snapshots).
              </p>
              <h4>Changes in average time per call</h4>
              {qrep.data.changes.length === 0 ? <p>No query ran often enough in this window to compare.</p> : (
                <table cellPadding={4}>
                  <thead><tr><th align="left">query id</th><th align="left">status</th><th align="left">calls</th><th align="left">avg ms now</th>
                    <th align="left">avg ms before</th><th align="left">x</th><th align="left">extra ms in window</th><th align="left">confidence</th><th /></tr></thead>
                  <tbody>
                    {qrep.data.changes.map((c) => (
                      <tr key={c.queryId} title={c.note}>
                        <td><code>{c.queryId}</code></td><td>{c.status}</td><td>{c.calls}</td><td>{c.meanMs.toFixed(2)}</td>
                        <td>{c.baselineMeanMs != null ? c.baselineMeanMs.toFixed(2) : ''}</td>
                        <td>{c.ratio != null ? c.ratio.toFixed(1) : ''}</td><td>{c.impactMs.toFixed(0)}</td><td>{c.confidence}</td>
                        <td><button onClick={() => capturePlan(qrep.instanceId, c.queryId)}>Capture plan</button></td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
              <h4>Where the time went in this window</h4>
              {qrep.data.top.length === 0 ? <p>No statement activity stored in this window (is pg_stat_statements installed?).</p> : (
                <table cellPadding={4}>
                  <thead><tr><th align="left">query id</th><th align="left">calls</th><th align="left">total ms</th><th align="left">avg ms</th>
                    <th align="left">rows</th><th align="left">share %</th><th /></tr></thead>
                  <tbody>
                    {qrep.data.top.map((r) => (
                      <tr key={r.queryId}>
                        <td><code>{r.queryId}</code></td><td>{r.calls}</td><td>{r.totalMs.toFixed(1)}</td><td>{r.meanMs.toFixed(2)}</td>
                        <td>{r.rows}</td><td>{r.sharePct.toFixed(0)}</td>
                        <td><button onClick={() => capturePlan(qrep.instanceId, r.queryId)}>Capture plan</button></td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
              {plan && (
                <div>
                  <h4>Plan for query {plan.queryId} <small>(estimated, captured {new Date(plan.summary.capturedAt).toLocaleTimeString()})</small></h4>
                  <p><small>Statement as the server recorded it (shown now, not stored):</small></p>
                  <pre style={{ whiteSpace: 'pre-wrap' }}>{plan.text}</pre>
                  <Rows title="Plan steps" rows={plan.summary.nodes.map((n) => ({
                    step: n.nodeType, on: n.relation ?? n.index, estRows: n.planRows != null ? Math.round(n.planRows) : null,
                    cost: n.totalCost != null ? Math.round(n.totalCost) : null, condition: n.condition,
                  }))} />
                  {plan.summary.findings.length === 0 ? <p>No rule matched this plan. That is not proof that it is efficient.</p> : plan.summary.findings.map((f, i) => (
                    <div key={i}>
                      <p><strong>{f.finding}</strong> (confidence: {f.confidence})<br />{f.evidence}</p>
                      <ul>{f.alternatives.map((a, j) => <li key={j}><small>Could also be: {a}</small></li>)}</ul>
                      <p><small>Next step: {f.nextStep}</small></p>
                    </div>
                  ))}
                  <p><small>{plan.summary.limitations}</small></p>
                </div>
              )}
              <ul>{qrep.data.notes.map((n, i) => <li key={i}><small>{n}</small></li>)}</ul>
            </section>
          )}

          {rc && (
            <section>
              <h3>Root-cause report: {rc.report.incidentTitle}</h3>
              <p><small>
                Engine {rc.report.report.engine}, generated {new Date(rc.report.generatedAt).toLocaleString()} from{' '}
                {rc.report.evidenceDigest.snapshots} stored snapshots (digest <code>{rc.report.evidenceDigest.sha256.slice(0, 12)}</code>).
                Report checksum {rc.sha256Ok ? 'verified' : 'DOES NOT MATCH'}. No AI was used: every finding comes from a fixed rule.
              </small></p>
              {!rc.report.report.integrity.ok && (
                <p role="alert">Evidence chain broken at record #{rc.report.report.integrity.brokenAtSeq}: {rc.report.report.integrity.problem}</p>
              )}
              <p><strong>{rc.report.report.summary}</strong></p>
              {rc.report.report.findings.map((f, i) => (
                <div key={i}>
                  <h4>{f.title} <small>({f.rule}; confidence {f.confidence}; {f.basis})</small></h4>
                  <p>{f.statement}</p>
                  <p><small>
                    {f.firstSeen ? `Seen ${new Date(f.firstSeen).toLocaleTimeString()} to ${new Date(f.lastSeen ?? f.firstSeen).toLocaleTimeString()}. ` : ''}
                    Evidence: {f.evidenceIds.map((e) => e.slice(0, 8)).join(', ') || 'none'}{f.evidenceOmitted ? ` and ${f.evidenceOmitted} more` : ''}
                  </small></p>
                  <ul>
                    {f.recommendations.map((r, j) => <li key={`r${j}`}>Investigate: {r}</li>)}
                    {f.alternatives.map((a, j) => <li key={`a${j}`}><small>Could also be: {a}</small></li>)}
                    {f.limitations.map((l, j) => <li key={`l${j}`}><small>Limitation: {l}</small></li>)}
                  </ul>
                </div>
              ))}
              <Rows title="Every rule and its outcome" rows={rc.report.report.checks.map((c) => ({ rule: c.rule, outcome: c.outcome, reason: c.reason }))} />
              <ul>{rc.report.report.limitations.map((l, i) => <li key={i}><small>{l}</small></li>)}</ul>
            </section>
          )}

          <p><small>
            AI copilot: {ai?.enabled ? `${ai.provider} (${ai.model})` : 'off. No AI provider is configured; everything else works without one.'}
          </small></p>

          {aiView && (() => {
            const d = aiView.detail, inv = d.investigation, out = d.output;
            const decided = (i: number) => d.sqlDecisions.find((x) => x.sqlIndex === i);
            return (
              <section aria-live="polite">
                <h3>AI investigation: {aiView.title}</h3>
                <p role="note"><strong>{d.notice}</strong></p>
                <p><small>
                  Status {inv.status}. {inv.provider} {inv.model}. {inv.toolCalls} tool calls, {inv.refusedCalls} refused,{' '}
                  {inv.inputTokens + inv.outputTokens} tokens.
                </small></p>
                {inv.error && <p role="alert">Failed: {inv.error}</p>}
                {out && (
                  <>
                    <p>{out.summary}</p>
                    <p><small>
                      Checks outside the model: {out.validation.droppedCitations} citations dropped because the model never retrieved them,{' '}
                      {out.validation.unsupportedFindings} findings without evidence lowered to low confidence,{' '}
                      {out.validation.rejectedSql} SQL suggestions rejected.
                    </small></p>
                    {out.findings.map((f, i) => (
                      <div key={i}>
                        <p>{f.statement} <small>(confidence {f.confidence}{f.supported ? '' : '; NOT backed by retrieved evidence'})</small></p>
                        <p><small>
                          Evidence: {f.evidenceIds.map((e) => e.slice(0, 8)).join(', ') || 'none'}
                          {f.droppedCitations.length ? `. Dropped: ${f.droppedCitations.map((e) => e.slice(0, 8)).join(', ')}` : ''}
                        </small></p>
                      </div>
                    ))}
                    {out.nextSteps.length > 0 && <><h4>Suggested next steps</h4><ul>{out.nextSteps.map((s, i) => <li key={i}>{s}</li>)}</ul></>}
                    {out.diagnosticSql.length > 0 && (
                      <>
                        <h4>Suggested diagnostic SQL</h4>
                        <p><small>DBForensics never runs these. Approving one only records that a person reviewed it.</small></p>
                        {out.diagnosticSql.map((s) => {
                          const dec = decided(s.index);
                          return (
                            <div key={s.index}>
                              <p><small>{s.purpose}. Review: {s.review} ({s.reviewReason})</small></p>
                              <pre>{s.sql}</pre>
                              {dec ? <p><small>Decision: {dec.decision} at {new Date(dec.decidedAt).toLocaleString()}</small></p> : (
                                <p>
                                  <button onClick={() => decideSql(s.index, 'approved')} disabled={s.review !== 'proposed'}>Approve</button>{' '}
                                  <button onClick={() => decideSql(s.index, 'rejected')}>Reject</button>
                                </p>
                              )}
                            </div>
                          );
                        })}
                      </>
                    )}
                    {out.caveats.length > 0 && <ul>{out.caveats.map((c, i) => <li key={i}><small>Caveat: {c}</small></li>)}</ul>}
                  </>
                )}
                <button onClick={showAiAudit}>Show audit trail</button>
                {aiView.audit && <Rows title="AI audit trail" rows={aiView.audit.map((a) => ({ at: new Date(a.at).toLocaleTimeString(), kind: a.kind, detail: a.detailJson }))} />}
              </section>
            );
          })()}

          <h2>Replays</h2>
          <p><small>
            A replay rebuilds the shape of an incident on synthetic data in a throwaway database on a separate, isolated instance.
            It is approximate, never exact, and never touches a monitored database.
          </small></p>
          {replays.length === 0 ? <p>No replays yet.</p> : (
            <table cellPadding={6}>
              <thead><tr><th align="left">Scenario</th><th align="left">Seed</th><th align="left">Status</th><th align="left">Started</th><th /></tr></thead>
              <tbody>
                {replays.map((r) => (
                  <tr key={r.id}>
                    <td>{r.scenario}</td><td>{r.seed}</td>
                    <td>{r.status}{r.error ? `: ${r.error}` : ''}{r.exact ? ' (exact)' : ' (approximate)'}</td>
                    <td>{new Date(r.createdAt).toLocaleTimeString()}</td>
                    <td><button onClick={() => viewReplay(r)}>View</button></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {canWrite && <form onSubmit={submit('/replays', (f) => ({
            scenario: f.scenario,
            seed: f.seed ? Number(f.seed) : null,
            depth: f.depth ? Number(f.depth) : null,
            repeat: Number(f.repeat),
            incidentId: f.incidentId || null,
          }))}>
            <h3>Run a replay</h3>
            <select name="scenario" defaultValue="LOCK_CHAIN">
              <option value="LOCK_CHAIN">LOCK_CHAIN: sessions blocking in a line</option>
              <option value="DEADLOCK">DEADLOCK: two sessions locking in opposite order</option>
              <option value="SLOW_QUERY">SLOW_QUERY: a query that loses its index</option>
            </select>{' '}
            <label>seed <input name="seed" type="number" placeholder="1" style={{ width: 70 }} /></label>{' '}
            <label>depth <input name="depth" type="number" min={2} max={5} placeholder="auto" style={{ width: 70 }} /></label>{' '}
            <label>runs <input name="repeat" type="number" min={1} max={3} defaultValue={2} style={{ width: 50 }} /></label>{' '}
            <select name="incidentId" defaultValue="">
              <option value="">no incident</option>
              {incidents.map((n) => <option key={n.id} value={n.id}>{n.title}</option>)}
            </select>{' '}
            <button type="submit">Start</button>
            <p><small>Depth applies to LOCK_CHAIN; with an incident and no depth, the incident's longest blocking chain is used. Runs repeat the scenario to check it reproduces.</small></p>
          </form>}
          {replayView && <pre style={{ whiteSpace: 'pre-wrap' }}>{replayView}</pre>}

          {role === 'ORGANISATION_ADMIN' && <form onSubmit={submit('/instances', (f) => ({ ...f, port: Number(f.port) }))}>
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
          </form>}

          {(role === 'ORGANISATION_ADMIN' || role === 'AUDITOR') && (
            <SecurityPanel api={api} guard={guard} canManage={role === 'ORGANISATION_ADMIN'} />
          )}
        </>
      )}
    </main>
  );
}
