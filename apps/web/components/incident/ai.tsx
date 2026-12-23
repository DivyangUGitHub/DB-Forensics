'use client';
import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Bot } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { EmptyState, ErrorNote, LoadingBlock, Notes, RowsTable, StateBadge, confidenceTone } from '@/components/common';
import { Button } from '@/components/ui/button';
import { fmtDateTime, fmtTime } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { AiAudit, AiDetail, AiRow, AiStatus } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

const statusTone = { queued: 'neutral', running: 'info', done: 'ok', failed: 'bad' } as const;

function Investigation({ id }: { id: string }) {
  const api = useApi();
  const { canWrite } = useOrg();
  const [audit, setAudit] = useState<AiAudit[]>();
  const q = useQuery({
    queryKey: ['ai', id], queryFn: () => api<AiDetail>(`/ai/investigations/${id}`),
    refetchInterval: (query) => { const s = query.state.data?.investigation.status; return s === 'queued' || s === 'running' ? 2000 : false; },
  });
  const decide = useAction(({ index, decision }: { index: number; decision: 'approved' | 'rejected' }) =>
    api(`/ai/investigations/${id}/sql/${index}/decision`, post({ decision })), { invalidate: [['ai', id]], success: 'Decision recorded' });
  const loadAudit = useAction(() => api<AiAudit[]>(`/ai/investigations/${id}/audit`), { onSuccess: (a) => setAudit(a) });

  if (q.isPending) return <LoadingBlock rows={3} />;
  if (q.error) return <ErrorNote error={q.error} />;
  const d = q.data, inv = d.investigation, out = d.output;
  const decided = (i: number) => d.sqlDecisions.find((x) => x.sqlIndex === i);
  return (
    <article className="space-y-4 rounded-lg border bg-card p-4 sm:p-6" aria-live="polite" aria-busy={inv.status === 'running'}>
      <div className="rounded-md border border-warning/40 bg-warning-muted p-3 text-sm text-warning" role="note">{d.notice}</div>
      <p className="flex flex-wrap items-center gap-2 text-sm text-muted-foreground">
        <StateBadge tone={statusTone[inv.status]}>{inv.status}</StateBadge>
        {inv.provider} {inv.model} · {inv.toolCalls} tool calls, {inv.refusedCalls} refused · {inv.inputTokens + inv.outputTokens} tokens · started {fmtTime(inv.createdAt)}
      </p>
      {inv.error && <p role="alert" className="text-sm text-destructive">Failed: {inv.error}</p>}
      {out && (
        <>
          <p className="font-medium">{out.summary}</p>
          <p className="text-xs text-muted-foreground">
            Checked outside the model: {out.validation.droppedCitations} citations dropped because the model never retrieved them,
            {' '}{out.validation.unsupportedFindings} findings without evidence lowered to low confidence, {out.validation.rejectedSql} SQL suggestions rejected.
          </p>
          {out.findings.map((f, i) => (
            <div key={i} className="space-y-1 border-t pt-3 text-sm">
              <p>{f.statement}</p>
              <p className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                <StateBadge tone={confidenceTone(f.confidence)}>{f.confidence}</StateBadge>
                {!f.supported && <StateBadge tone="warn">Not backed by retrieved evidence</StateBadge>}
                Evidence: {f.evidenceIds.map((e) => e.slice(0, 8)).join(', ') || 'none'}
              </p>
            </div>
          ))}
          {out.nextSteps.length > 0 && <div className="space-y-1"><h4 className="text-sm font-medium">Suggested next steps</h4><Notes notes={out.nextSteps} /></div>}
          {out.diagnosticSql.length > 0 && (
            <div className="space-y-3">
              <h4 className="text-sm font-medium">Suggested diagnostic SQL</h4>
              <p className="text-xs text-muted-foreground">DBForensics never runs these. Approving one only records that a person reviewed it.</p>
              {out.diagnosticSql.map((s) => {
                const dec = decided(s.index);
                return (
                  <div key={s.index} className="space-y-2 rounded-md border p-3">
                    <p className="text-sm">{s.purpose} <StateBadge tone={s.review === 'proposed' ? 'neutral' : 'bad'}>{s.review}</StateBadge></p>
                    <p className="text-xs text-muted-foreground">{s.reviewReason}</p>
                    <pre className="overflow-x-auto rounded bg-muted p-2 font-mono text-xs">{s.sql}</pre>
                    {dec ? <p className="text-xs">Decision: {dec.decision}, {fmtDateTime(dec.decidedAt)}</p> : canWrite && (
                      <div className="flex gap-2">
                        <Button size="sm" variant="outline" disabled={s.review !== 'proposed' || decide.isPending}
                          onClick={() => decide.mutate({ index: s.index, decision: 'approved' })}>Approve</Button>
                        <Button size="sm" variant="outline" disabled={decide.isPending}
                          onClick={() => decide.mutate({ index: s.index, decision: 'rejected' })}>Reject</Button>
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}
          <Notes notes={out.caveats.map((c) => `Caveat: ${c}`)} />
        </>
      )}
      <Button variant="outline" size="sm" onClick={() => loadAudit.mutate()}>Show audit trail</Button>
      {audit && <RowsTable caption="AI audit trail" rows={audit.map((a) => ({ at: fmtTime(a.at), kind: a.kind, detail: a.detailJson }))} />}
    </article>
  );
}

export function AiPanel({ incidentId }: { incidentId: string }) {
  const api = useApi();
  const { canWrite } = useOrg();
  const status = useQuery({ queryKey: ['ai-status'], queryFn: () => api<AiStatus>('/ai/status') });
  const runs = useQuery({ queryKey: ['ai-runs', incidentId], queryFn: () => api<AiRow[]>(`/ai/incidents/${incidentId}/investigations`) });
  const [open, setOpen] = useState<string>();
  const start = useAction(() => api<{ id: string }>(`/ai/incidents/${incidentId}/investigate`, post()), {
    invalidate: [['ai-runs', incidentId]], success: 'Investigation started', onSuccess: (r) => setOpen(r.id),
  });
  const shown = open ?? runs.data?.[0]?.id;

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <p className="max-w-prose text-sm text-muted-foreground">
          {status.data?.enabled
            ? `The copilot (${status.data.provider} ${status.data.model}) reads this incident's evidence through read-only tools. It never gets credentials, a shell or SQL execution.`
            : 'The AI copilot is off: no provider is configured. Every other part of the investigation works without it.'}
        </p>
        {canWrite && <Button onClick={() => start.mutate()} disabled={!status.data?.enabled || start.isPending}><Bot aria-hidden /> Investigate with AI</Button>}
      </div>
      {runs.data && runs.data.length > 1 && (
        <ul className="flex flex-wrap gap-2" aria-label="Earlier investigations">
          {runs.data.map((r) => (
            <li key={r.id}><Button size="sm" variant={r.id === shown ? 'secondary' : 'outline'} aria-pressed={r.id === shown} onClick={() => setOpen(r.id)}>
              {fmtTime(r.createdAt)} · {r.status}</Button></li>
          ))}
        </ul>
      )}
      {runs.isPending ? <LoadingBlock rows={2} /> : shown ? <Investigation id={shown} /> : <EmptyState title="No AI investigations for this incident" />}
    </div>
  );
}
