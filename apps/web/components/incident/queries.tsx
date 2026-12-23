'use client';
import { useState } from 'react';
import { useOrg } from '@/components/app-shell';
import { EmptyState, Notes, RowsTable, StateBadge, confidenceTone } from '@/components/common';
import { Button } from '@/components/ui/button';
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { fmtNum, fmtTime } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { PlanSummary, QueryReport } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

type Plan = { queryId: string; text: string; summary: PlanSummary };

export function Queries({ data, instanceId }: { data: QueryReport; instanceId: string }) {
  const api = useApi();
  const { canWrite } = useOrg();
  const [plan, setPlan] = useState<Plan>();
  const capture = useAction(async (queryId: string) => {
    const r = await api<{ evidenceId: string; normalizedText: string }>(`/instances/${instanceId}/plans`, post({ queryId }));
    const summary = await api<PlanSummary>(`/evidence/${r.evidenceId}/plan-summary`);
    return { queryId, text: r.normalizedText, summary };
  }, { success: (p) => `Plan for ${p.queryId} captured and stored as evidence`, onSuccess: (p) => setPlan(p) });

  const PlanButton = ({ id }: { id: string }) => canWrite
    ? <Button variant="outline" size="xs" onClick={() => capture.mutate(id)} disabled={capture.isPending} aria-label={`Capture plan for query ${id}`}>Capture plan</Button>
    : null;

  return (
    <div className="space-y-6">
      <p className="text-sm text-muted-foreground">
        Window {fmtTime(data.windowStart)} to {fmtTime(data.windowEnd)} ({data.snapshotsInWindow} snapshots), compared with the same length
        before it from {fmtTime(data.baselineStart)} ({data.snapshotsInBaseline} snapshots).
      </p>

      <div className="space-y-2">
        <h3 className="text-sm font-medium">Changes in average time per call</h3>
        {!data.changes.length ? <EmptyState title="Nothing to compare">No query ran often enough in both periods.</EmptyState> : (
          <div className="overflow-x-auto rounded-lg border bg-card">
            <Table>
              <TableCaption className="sr-only">Queries whose average time changed, largest extra time first</TableCaption>
              <TableHeader>
                <TableRow>
                  <TableHead scope="col">Query id</TableHead><TableHead scope="col">Change</TableHead>
                  <TableHead scope="col" className="text-right">Calls</TableHead><TableHead scope="col" className="text-right">Avg ms now</TableHead>
                  <TableHead scope="col" className="text-right">Avg ms before</TableHead><TableHead scope="col" className="text-right">Ratio</TableHead>
                  <TableHead scope="col" className="text-right">Extra ms</TableHead><TableHead scope="col">Confidence</TableHead>
                  {canWrite && <TableHead scope="col"><span className="sr-only">Actions</span></TableHead>}
                </TableRow>
              </TableHeader>
              <TableBody>
                {data.changes.map((c) => (
                  <TableRow key={c.queryId} title={c.note}>
                    <TableCell className="font-mono text-xs">{c.queryId}</TableCell>
                    <TableCell>{c.status}</TableCell>
                    <TableCell className="text-right tabular">{fmtNum(c.calls)}</TableCell>
                    <TableCell className="text-right tabular">{fmtNum(c.meanMs, 2)}</TableCell>
                    <TableCell className="text-right tabular">{fmtNum(c.baselineMeanMs, 2)}</TableCell>
                    <TableCell className="text-right tabular">{c.ratio != null ? `${fmtNum(c.ratio, 1)}×` : ''}</TableCell>
                    <TableCell className="text-right tabular">{fmtNum(c.impactMs)}</TableCell>
                    <TableCell><StateBadge tone={confidenceTone(c.confidence)}>{c.confidence}</StateBadge></TableCell>
                    {canWrite && <TableCell><PlanButton id={c.queryId} /></TableCell>}
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </div>
        )}
      </div>

      <div className="space-y-2">
        <h3 className="text-sm font-medium">Where the time went</h3>
        {!data.top.length ? <EmptyState title="No statement activity stored">Is pg_stat_statements installed on the instance?</EmptyState> : (
          <div className="overflow-x-auto rounded-lg border bg-card">
            <Table>
              <TableCaption className="sr-only">Statements by total time in the window</TableCaption>
              <TableHeader>
                <TableRow>
                  <TableHead scope="col">Query id</TableHead><TableHead scope="col" className="text-right">Calls</TableHead>
                  <TableHead scope="col" className="text-right">Total ms</TableHead><TableHead scope="col" className="text-right">Avg ms</TableHead>
                  <TableHead scope="col" className="text-right">Rows</TableHead><TableHead scope="col">Share of time</TableHead>
                  {canWrite && <TableHead scope="col"><span className="sr-only">Actions</span></TableHead>}
                </TableRow>
              </TableHeader>
              <TableBody>
                {data.top.map((r) => (
                  <TableRow key={r.queryId}>
                    <TableCell className="font-mono text-xs">{r.queryId}</TableCell>
                    <TableCell className="text-right tabular">{fmtNum(r.calls)}</TableCell>
                    <TableCell className="text-right tabular">{fmtNum(r.totalMs, 1)}</TableCell>
                    <TableCell className="text-right tabular">{fmtNum(r.meanMs, 2)}</TableCell>
                    <TableCell className="text-right tabular">{fmtNum(r.rows)}</TableCell>
                    <TableCell>
                      <div className="flex items-center gap-2">
                        <div className="h-1.5 w-20 overflow-hidden rounded-full bg-muted" aria-hidden>
                          <div className="h-full rounded-full bg-primary" style={{ width: `${Math.min(100, r.sharePct)}%` }} />
                        </div>
                        <span className="tabular text-sm">{fmtNum(r.sharePct)} %</span>
                      </div>
                    </TableCell>
                    {canWrite && <TableCell><PlanButton id={r.queryId} /></TableCell>}
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </div>
        )}
      </div>

      {plan && (
        <section aria-labelledby="plan-h" className="space-y-4 rounded-lg border bg-card p-4">
          <h3 id="plan-h" className="font-medium">Plan for query <span className="font-mono">{plan.queryId}</span>
            <span className="ml-2 text-sm font-normal text-muted-foreground">estimated, captured {fmtTime(plan.summary.capturedAt)}</span></h3>
          <div>
            <p className="text-xs text-muted-foreground">Statement as the server recorded it (shown now, not stored):</p>
            <pre className="mt-1 overflow-x-auto rounded-md bg-muted p-3 font-mono text-xs whitespace-pre-wrap">{plan.text}</pre>
          </div>
          <RowsTable caption="Plan steps" rows={plan.summary.nodes.map((n) => ({
            step: n.nodeType, on: n.relation ?? n.index, estRows: n.planRows != null ? Math.round(n.planRows) : null,
            cost: n.totalCost != null ? Math.round(n.totalCost) : null, condition: n.condition,
          }))} />
          {!plan.summary.findings.length ? <p className="text-sm">No rule matched this plan. That is not proof that it is efficient.</p>
            : plan.summary.findings.map((f, i) => (
              <div key={i} className="space-y-1 text-sm">
                <p className="flex flex-wrap items-center gap-2 font-medium">{f.finding} <StateBadge tone={confidenceTone(f.confidence)}>{f.confidence}</StateBadge></p>
                <p>{f.evidence}</p>
                <Notes notes={f.alternatives.map((a) => `Could also be: ${a}`)} />
                <p className="text-muted-foreground">Next step: {f.nextStep}</p>
              </div>
            ))}
          <p className="text-xs text-muted-foreground">{plan.summary.limitations}</p>
        </section>
      )}
      <Notes notes={data.notes} />
    </div>
  );
}
