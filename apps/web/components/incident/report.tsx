'use client';
import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { AlertTriangle, FileText } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { EmptyState, ErrorNote, Hash, LoadingBlock, Notes, RowsTable, StateBadge, confidenceTone } from '@/components/common';
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert';
import { Button } from '@/components/ui/button';
import { fmtDateTime, fmtTime } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { RcReport } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

type Summary = { id: string; createdAt: string; engine: string; findingCount: number; reportSha256: string };

function ReportView({ rc }: { rc: RcReport }) {
  const r = rc.report.report;
  return (
    <article className="space-y-5 rounded-lg border bg-card p-4 sm:p-6">
      <header className="space-y-2">
        <h3 className="text-lg font-semibold">{rc.report.incidentTitle}</h3>
        <div className="flex flex-wrap items-center gap-2 text-sm text-muted-foreground">
          <span>Generated {fmtDateTime(rc.report.generatedAt)} by the {r.engine} engine from {rc.report.evidenceDigest.snapshots} snapshots.</span>
          {rc.sha256Ok ? <StateBadge tone="ok">Checksum verified</StateBadge> : <StateBadge tone="bad">Checksum does not match</StateBadge>}
        </div>
        <p className="text-sm text-muted-foreground">Evidence digest <Hash value={rc.report.evidenceDigest.sha256} copy /> · report <Hash value={rc.sha256} copy /></p>
      </header>
      {!r.integrity.ok && (
        <Alert variant="destructive">
          <AlertTriangle aria-hidden />
          <AlertTitle>Evidence chain broken</AlertTitle>
          <AlertDescription>At record #{r.integrity.brokenAtSeq}: {r.integrity.problem}</AlertDescription>
        </Alert>
      )}
      <p className="text-base font-medium">{r.summary}</p>
      <p className="text-xs text-muted-foreground">No AI was used: every finding comes from a fixed, tested rule and cites the evidence behind it.</p>
      {r.findings.map((f, i) => (
        <section key={i} className="space-y-2 border-t pt-4">
          <h4 className="flex flex-wrap items-center gap-2 font-medium">{f.title}
            <StateBadge tone={confidenceTone(f.confidence)}>{f.confidence} confidence</StateBadge>
            <span className="text-xs font-normal text-muted-foreground">{f.rule} · {f.basis}</span>
          </h4>
          <p className="text-sm">{f.statement}</p>
          <p className="text-xs text-muted-foreground">
            {f.firstSeen && `Seen ${fmtTime(f.firstSeen)} to ${fmtTime(f.lastSeen ?? f.firstSeen)}. `}
            Evidence: {f.evidenceIds.map((e) => e.slice(0, 8)).join(', ') || 'none'}{f.evidenceOmitted ? ` and ${f.evidenceOmitted} more` : ''}
          </p>
          <Notes notes={[...f.recommendations.map((x) => `Investigate: ${x}`), ...f.alternatives.map((x) => `Could also be: ${x}`),
            ...f.limitations.map((x) => `Limitation: ${x}`)]} />
        </section>
      ))}
      <RowsTable caption="Every rule and its outcome" rows={r.checks.map((c) => ({ rule: c.rule, outcome: c.outcome, reason: c.reason }))} />
      <Notes notes={r.limitations} />
    </article>
  );
}

export function Reports({ incidentId }: { incidentId: string }) {
  const api = useApi();
  const { canWrite } = useOrg();
  const [shown, setShown] = useState<RcReport>();
  const list = useQuery({ queryKey: ['reports', incidentId], queryFn: () => api<Summary[]>(`/incidents/${incidentId}/reports`) });
  const generate = useAction(() => api<RcReport>(`/incidents/${incidentId}/reports`, post()), {
    invalidate: [['reports', incidentId]], success: 'Report generated and stored', onSuccess: (r) => setShown(r),
  });
  const open = useAction((id: string) => api<RcReport>(`/reports/${id}`), { onSuccess: (r) => setShown(r) });

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-sm text-muted-foreground">Reports are stored with a checksum that is re-verified every time one is opened.</p>
        {canWrite && <Button onClick={() => generate.mutate()} disabled={generate.isPending}><FileText aria-hidden /> {generate.isPending ? 'Analysing…' : 'Generate report'}</Button>}
      </div>
      <ErrorNote error={list.error} />
      {list.isPending ? <LoadingBlock rows={2} /> : !list.data?.length ? <EmptyState title="No reports yet" /> : (
        <ul className="divide-y rounded-lg border bg-card">
          {list.data.map((s) => (
            <li key={s.id} className="flex flex-wrap items-center justify-between gap-2 px-4 py-2.5 text-sm">
              <span>{fmtDateTime(s.createdAt)} · {s.findingCount} finding{s.findingCount === 1 ? '' : 's'} · <Hash value={s.reportSha256} /></span>
              <Button variant="outline" size="sm" onClick={() => open.mutate(s.id)}>Open</Button>
            </li>
          ))}
        </ul>
      )}
      {shown && <ReportView rc={shown} />}
    </div>
  );
}
