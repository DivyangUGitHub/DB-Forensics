'use client';
import { AlertTriangle } from 'lucide-react';
import { EmptyState, Notes, RowsTable, StateBadge } from '@/components/common';
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert';
import { fmtDuration, fmtTime } from '@/lib/format';
import type { DepGraph, GEdge, GNode, Graph } from '@/lib/types';

/**
 * The worst moment's blocking chains as a nested list: each blocker contains the sessions waiting on it. A tree reads the
 * same with a screen reader and a keyboard as on screen, which a drawn graph does not.
 */
function LockTree({ g }: { g: Graph }) {
  const byPid = new Map(g.nodes.map((n) => [n.pid, n]));
  const children = new Map<number, GEdge[]>();
  for (const e of g.edges) children.set(e.blocker, [...(children.get(e.blocker) ?? []), e]);
  const inCycle = new Set(g.cycles.flat());
  const totals = new Map(g.roots.map((r) => [r.pid, r.blockedTotal]));

  const Node = ({ n, edge, seen }: { n: GNode; edge?: GEdge; seen: Set<number> }) => {
    const kids = seen.has(n.pid) ? [] : children.get(n.pid) ?? [];
    const next = new Set(seen).add(n.pid);
    const root = totals.has(n.pid);
    return (
      <li className="relative">
        <div className="rounded-md border bg-card px-3 py-2">
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-mono text-sm font-semibold">pid {n.pid}</span>
            {root && <StateBadge tone="bad">Root blocker · {totals.get(n.pid)} waiting</StateBadge>}
            {inCycle.has(n.pid) && <StateBadge tone="bad">In a wait cycle</StateBadge>}
            {edge?.waitSeconds != null && <StateBadge tone="warn">waiting {fmtDuration(edge.waitSeconds)}</StateBadge>}
          </div>
          <p className="mt-1 text-sm text-muted-foreground">
            {n.usename ?? 'unknown user'} · {n.state ?? 'state unknown'}
            {n.xactSeconds != null && ` · transaction open ${fmtDuration(n.xactSeconds)}`}
            {n.waitsFor ? ` · waits for ${n.waitsFor.kind}${n.waitsFor.relation ? ` on ${n.waitsFor.relation}` : ''}` : ' · not waiting for a lock'}
          </p>
        </div>
        {kids.length > 0 && (
          <ul className="mt-2 ml-4 space-y-2 border-l-2 border-dashed pl-4" aria-label={`Sessions blocked by pid ${n.pid}`}>
            {kids.map((e) => { const c = byPid.get(e.blocked); return c ? <Node key={c.pid} n={c} edge={e} seen={next} /> : null; })}
          </ul>
        )}
      </li>
    );
  };

  const roots = g.roots.map((r) => byPid.get(r.pid)).filter((n): n is GNode => !!n);
  return (
    <ul className="space-y-3" aria-label="Blocking chains, blockers first">
      {roots.map((n) => <Node key={n.pid} n={n} seen={new Set()} />)}
    </ul>
  );
}

export function Locks({ data }: { data: DepGraph }) {
  const d = data.deadlocks;
  return (
    <div className="space-y-6">
      <p className="text-sm">
        <span className="font-medium tabular">{data.snapshotsWithBlocking}</span> of <span className="tabular">{data.snapshotsInWindow}</span> stored
        snapshots show blocking.
        {d.counterFirst != null && <> The deadlock counter went from {d.counterFirst} to {d.counterLast}
          {d.increases.length ? ` (rose at ${d.increases.map((x) => `#${x.seq}, ${fmtTime(x.observedAt)}`).join('; ')})` : ''}.</>}
      </p>
      {!data.peak ? <EmptyState title="No blocking in this window" /> : (
        <>
          <div className="space-y-3">
            <h3 className="text-sm font-medium">Worst moment, {fmtTime(data.peak.observedAt)}</h3>
            {data.peak.cycles.length > 0 && (
              <Alert variant="destructive">
                <AlertTriangle aria-hidden />
                <AlertTitle>Wait cycle</AlertTitle>
                <AlertDescription>Sessions {data.peak.cycles.map((c) => c.join(' → ')).join('; ')} wait on each other: a deadlock in progress.</AlertDescription>
              </Alert>
            )}
            <LockTree g={data.peak} />
          </div>
          <RowsTable caption="What each waiting session is waiting for" rows={data.peak.nodes.filter((n) => n.waitsFor).map((n) => ({
            pid: n.pid, kind: n.waitsFor!.kind, lock: `${n.waitsFor!.locktype} ${n.waitsFor!.mode}`,
            relation: n.waitsFor!.relation, meaning: n.waitsFor!.meaning,
          }))} />
          <RowsTable caption="Blockers across the window" rows={data.blockers.map((b) => ({
            pid: b.pid, waitingSince: b.waitingSince ? fmtTime(b.waitingSince) : 'unknown', firstSeen: fmtTime(b.firstSeen),
            lastSeen: fmtTime(b.lastSeen), snapshots: b.snapshots, maxBlocked: b.maxBlocked,
          }))} />
        </>
      )}
      <Notes notes={data.notes} />
    </div>
  );
}
