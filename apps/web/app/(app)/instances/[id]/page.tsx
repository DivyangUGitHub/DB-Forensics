'use client';
import { useState } from 'react';
import type { FormEvent } from 'react';
import Link from 'next/link';
import { useParams } from 'next/navigation';
import { useQuery } from '@tanstack/react-query';
import { toast } from 'sonner';
import { Camera, CirclePlay, CircleStop, KeyRound, PlugZap, ShieldCheck } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { EmptyState, ErrorNote, Hash, LoadingBlock, PageHeader, RowsTable, Section, StateBadge } from '@/components/common';
import { InstanceHealth } from '@/components/instances';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle, DialogTrigger } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { fmtAgo, fmtDateTime } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { Activity, Incident, Instance, Verify } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

function Detail({ label, children }: { label: string; children: React.ReactNode }) {
  return (
    <div className="grid grid-cols-[8rem_1fr] gap-2 py-2 text-sm">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="min-w-0 break-words">{children}</dd>
    </div>
  );
}

function RotateCredentials({ id }: { id: string }) {
  const api = useApi();
  const [open, setOpen] = useState(false);
  const rotate = useAction((b: { username?: string; password: string }) => api(`/instances/${id}/credentials`, post(b)), {
    invalidate: [['instance', id], ['instances']], success: 'Credentials replaced. Test the connection again.',
    onSuccess: () => setOpen(false),
  });
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const f = new FormData(e.currentTarget);
    const username = String(f.get('username') ?? '').trim();
    rotate.mutate({ password: String(f.get('password')), ...(username ? { username } : {}) });
  };
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild><Button variant="outline"><KeyRound aria-hidden /> Replace credentials</Button></DialogTrigger>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>Replace stored credentials</DialogTitle>
          <DialogDescription>The old password is overwritten and never shown. The last connection test is cleared.</DialogDescription>
        </DialogHeader>
        <form id="rotate" onSubmit={submit} className="space-y-4">
          <div className="space-y-1.5">
            <Label htmlFor="rc-user">New username (optional)</Label>
            <Input id="rc-user" name="username" maxLength={63} autoComplete="off" />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="rc-pass">New password</Label>
            <Input id="rc-pass" name="password" type="password" required maxLength={256} autoComplete="new-password" />
          </div>
        </form>
        <DialogFooter><Button type="submit" form="rotate" disabled={rotate.isPending}>Replace</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export default function InstancePage() {
  const { id } = useParams<{ id: string }>();
  const api = useApi();
  const { canWrite, isAdmin } = useOrg();
  const inst = useQuery({ queryKey: ['instance', id], queryFn: () => api<Instance>(`/instances/${id}`), refetchInterval: 15_000 });
  const incidents = useQuery({ queryKey: ['incidents'], queryFn: () => api<Incident[]>('/incidents') });
  const [verify, setVerify] = useState<Verify>();
  const [activity, setActivity] = useState<Activity>();

  const inv = [['instance', id], ['instances']];
  const test = useAction(() => api<{ ok: boolean; message: string }>(`/instances/${id}/test-connection`, post()), {
    invalidate: inv, success: (r) => (r.ok ? 'Connection works' : undefined),
    onSuccess: (r) => { if (!r.ok) toast.error(`Connection failed: ${r.message}`); },
  });
  const collect = useAction(() => api<{ seq: number }>(`/instances/${id}/collect`, post()), {
    invalidate: inv, success: (r) => `Stored evidence record #${r.seq}`,
  });
  const toggle = useAction((on: boolean) => api(`/instances/${id}/collectors/${on ? 'start' : 'stop'}`, post()), {
    invalidate: inv, success: (_r, on) => (on ? 'Collector started' : 'Collector stopped'),
  });
  const check = useAction(() => api<Verify>(`/instances/${id}/evidence/verify`), { onSuccess: (r) => setVerify(r) });
  const snap = useAction(() => api<Activity>(`/instances/${id}/activity`), { onSuccess: (r) => setActivity(r) });

  if (inst.isPending) return <LoadingBlock rows={5} />;
  if (inst.error) return <ErrorNote error={inst.error} title="Instance not found" />;
  const i = inst.data;
  const mine = (incidents.data ?? []).filter((n) => n.instanceId === id);

  return (
    <>
      <PageHeader title={i.name} description={<span className="font-mono">{i.username}@{i.host}:{i.port}/{i.database}</span>}
        actions={<>
          {canWrite && <Button variant="outline" onClick={() => test.mutate()} disabled={test.isPending}><PlugZap aria-hidden /> Test connection</Button>}
          {canWrite && <Button variant="outline" onClick={() => collect.mutate()} disabled={collect.isPending}><Camera aria-hidden /> Collect now</Button>}
          {canWrite && (i.collecting
            ? <Button variant="outline" onClick={() => toggle.mutate(false)} disabled={toggle.isPending}><CircleStop aria-hidden /> Stop collector</Button>
            : <Button onClick={() => toggle.mutate(true)} disabled={toggle.isPending}><CirclePlay aria-hidden /> Start collector</Button>)}
        </>} />

      <div className="grid gap-6 lg:grid-cols-2">
        <Section title="State">
          <dl className="divide-y rounded-lg border bg-card px-4">
            <Detail label="Health"><InstanceHealth i={i} /></Detail>
            <Detail label="Connection">
              {i.lastTestAt ? <>{i.lastTestOk ? 'Worked' : 'Failed'} {fmtAgo(i.lastTestAt)}{i.lastTestMessage ? `: ${i.lastTestMessage}` : ''}</> : 'Never tested'}
            </Detail>
            <Detail label="Collector">{i.collecting ? 'Running on the schedule' : 'Off'}</Detail>
            <Detail label="Last evidence">{i.lastCollectAt ? `${fmtDateTime(i.lastCollectAt)} (${fmtAgo(i.lastCollectAt)})` : 'None yet'}</Detail>
            {i.lastCollectError && <Detail label="Last error"><span className="text-destructive">{i.lastCollectError}</span></Detail>}
            <Detail label="TLS">{i.sslmode}</Detail>
          </dl>
          {isAdmin && <RotateCredentials id={id} />}
        </Section>

        <Section title="Evidence chain" description="Recomputes every stored record's hash from the first one, or from the last retention checkpoint.">
          <div className="space-y-3 rounded-lg border bg-card p-4">
            <Button variant="outline" onClick={() => check.mutate()} disabled={check.isPending}>
              <ShieldCheck aria-hidden /> {check.isPending ? 'Verifying…' : 'Verify chain'}
            </Button>
            <div aria-live="polite">
              {verify && (verify.ok ? (
                <div className="space-y-2 text-sm">
                  <StateBadge tone="ok">Intact</StateBadge>
                  <p>{verify.records.toLocaleString()} records recompute{verify.prunedThroughSeq != null ? `, continuing from checkpoint #${verify.prunedThroughSeq} after retention` : ''}.</p>
                  {verify.headHash && <p>Head hash <Hash value={verify.headHash} copy /></p>}
                </div>
              ) : (
                <div className="space-y-2 text-sm" role="alert">
                  <StateBadge tone="bad">Broken</StateBadge>
                  <p>At record #{verify.brokenAtSeq}: {verify.problem}. The evidence was changed outside DBForensics.</p>
                </div>
              ))}
            </div>
          </div>
        </Section>
      </div>

      <Section title="Live activity" description="Read now from the database and shown here only; not stored as evidence."
        actions={<Button variant="outline" size="sm" onClick={() => snap.mutate()} disabled={snap.isPending}>{snap.isPending ? 'Reading…' : 'Read activity'}</Button>}>
        {!activity ? <EmptyState title="No snapshot on screen">Read the current sessions, open transactions, blocking and top statements.</EmptyState> : (
          <div className="space-y-6">
            <p className="text-sm text-muted-foreground">Read at {fmtDateTime(activity.collectedAt)}.</p>
            <RowsTable caption="Sessions by state" rows={activity.sessionsByState} />
            <RowsTable caption="Open transactions" rows={activity.longTransactions} empty="No open transactions." />
            <RowsTable caption="Blocked sessions" rows={activity.blocking} empty="Nothing is blocked." />
            <RowsTable caption="Database counters" rows={activity.database} />
            <RowsTable caption="Top statements by total time" rows={activity.topStatements} />
            {activity.statementsNote && <p className="text-sm text-muted-foreground">{activity.statementsNote}</p>}
          </div>
        )}
      </Section>

      <Section title="Incidents on this instance">
        {!mine.length ? <EmptyState title="No incidents for this instance" /> : (
          <ul className="divide-y rounded-lg border bg-card">
            {mine.map((n) => (
              <li key={n.id}>
                <Link href={`/incidents/${n.id}`} className="flex flex-col px-4 py-3 hover:bg-muted/60 sm:flex-row sm:justify-between">
                  <span className="font-medium">{n.title}</span>
                  <span className="text-sm text-muted-foreground">{fmtDateTime(n.windowStart)}</span>
                </Link>
              </li>
            ))}
          </ul>
        )}
      </Section>
    </>
  );
}
