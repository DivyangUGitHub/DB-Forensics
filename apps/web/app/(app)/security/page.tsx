'use client';
import { useState } from 'react';
import type { FormEvent, ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { KeyRound, ShieldCheck, UserPlus } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { EmptyState, ErrorNote, Hash, LoadingBlock, PageHeader, Section, StateBadge } from '@/components/common';
import { Button } from '@/components/ui/button';
import { Dialog, DialogClose, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle, DialogTrigger } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { fmtDateTime, roleLabel } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { ChainCheck, Issued, Member, SecEvent, SecurityStatus, ServiceAccount } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

const ROLES = ['ORGANISATION_ADMIN', 'INVESTIGATOR', 'VIEWER', 'AUDITOR'] as const;
const SERVICE_ROLES = ['INVESTIGATOR', 'VIEWER', 'AUDITOR'] as const;

/** Asks before an action that cannot be undone from the interface. */
function Confirm({ trigger, title, description, action, onConfirm }: {
  trigger: ReactNode; title: string; description: string; action: string; onConfirm: () => void;
}) {
  return (
    <Dialog>
      <DialogTrigger asChild>{trigger}</DialogTrigger>
      <DialogContent>
        <DialogHeader><DialogTitle>{title}</DialogTitle><DialogDescription>{description}</DialogDescription></DialogHeader>
        <DialogFooter>
          <DialogClose asChild><Button variant="outline">Cancel</Button></DialogClose>
          <DialogClose asChild><Button variant="destructive" onClick={onConfirm}>{action}</Button></DialogClose>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function StatusCard({ s }: { s: SecurityStatus }) {
  const iso = s.tenantIsolation;
  const ret = s.evidenceRetention;
  const item = (label: string, value: ReactNode) => (
    <div className="flex flex-col gap-1 py-2.5 sm:flex-row sm:items-center sm:justify-between">
      <dt className="text-sm text-muted-foreground">{label}</dt><dd className="text-sm">{value}</dd>
    </div>
  );
  return (
    <dl className="divide-y rounded-lg border bg-card px-4">
      {item('Tenant isolation', iso?.rowLevelSecurity && iso.restrictedLogin ? <StateBadge tone="ok">Database row-level security</StateBadge> : <StateBadge tone="warn">{iso?.detail ?? 'unknown'}</StateBadge>)}
      {item('Policy engine', s.policyEngine)}
      {item('Credential encryption key', <><Hash value={s.encryptionKeyId} /> {s.credentialsOnOlderKeys > 0
        ? <StateBadge tone="warn">{s.credentialsOnOlderKeys} on an older key</StateBadge> : <StateBadge tone="ok">all current</StateBadge>}</>)}
      {item('Metadata database TLS', s.metadataDbTlsRequired ? <StateBadge tone="ok">Required</StateBadge> : <StateBadge tone="neutral">Not required</StateBadge>)}
      {item('Login lockout', `${s.loginLockout.failures} failures lock an account for ${s.loginLockout.windowMinutes} minutes`)}
      {s.previousJwtSecretAccepted && item('Token signing', <StateBadge tone="warn">Rotation in progress</StateBadge>)}
      {ret && item('Evidence retention', ret.retentionDays === 0 ? 'Kept indefinitely'
        : `${ret.retentionDays} days · ${ret.partitions} partitions · ${ret.checkpoints} checkpoints`)}
    </dl>
  );
}

function Members({ canManage }: { canManage: boolean }) {
  const api = useApi();
  const members = useQuery({ queryKey: ['members'], queryFn: () => api<Member[]>('/organisations/members') });
  const inv = [['members']];
  const add = useAction((b: { email: string; role: string }) => api('/organisations/members', post(b)), { invalidate: inv, success: 'Member added' });
  const role = useAction(({ id, role: r }: { id: string; role: string }) => api(`/organisations/members/${id}/role`, { method: 'PUT', body: JSON.stringify({ role: r }) }),
    { invalidate: inv, success: 'Role changed' });
  const remove = useAction((id: string) => api(`/organisations/members/${id}`, { method: 'DELETE' }), { invalidate: inv, success: 'Member removed' });
  const [newRole, setNewRole] = useState('VIEWER');

  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = e.currentTarget;
    add.mutate({ email: String(new FormData(form).get('email')), role: newRole }, { onSuccess: () => form.reset() });
  };

  return (
    <Section title="Members" description="Viewers read everything except security. Investigators also collect evidence, open incidents and run replays. Auditors read, including this page. Administrators do everything.">
      <ErrorNote error={members.error} />
      {members.isPending ? <LoadingBlock /> : (
        <div className="overflow-x-auto rounded-lg border bg-card">
          <Table>
            <TableCaption className="sr-only">Members of this organisation</TableCaption>
            <TableHeader><TableRow>
              <TableHead scope="col">Email</TableHead><TableHead scope="col">Role</TableHead><TableHead scope="col">Since</TableHead>
              {canManage && <TableHead scope="col"><span className="sr-only">Actions</span></TableHead>}
            </TableRow></TableHeader>
            <TableBody>
              {members.data?.map((m) => (
                <TableRow key={m.id}>
                  <TableCell className="font-medium">{m.email}</TableCell>
                  <TableCell>
                    {canManage ? (
                      <Select value={m.role} onValueChange={(r) => role.mutate({ id: m.id, role: r })}>
                        <SelectTrigger size="sm" aria-label={`Role for ${m.email}`}><SelectValue /></SelectTrigger>
                        <SelectContent>{ROLES.map((r) => <SelectItem key={r} value={r}>{roleLabel[r]}</SelectItem>)}</SelectContent>
                      </Select>
                    ) : roleLabel[m.role]}
                  </TableCell>
                  <TableCell className="tabular">{fmtDateTime(m.createdAt)}</TableCell>
                  {canManage && (
                    <TableCell>
                      <Confirm trigger={<Button size="sm" variant="ghost" aria-label={`Remove ${m.email}`}>Remove</Button>}
                        title={`Remove ${m.email}?`} description="They lose access on their next request. The account itself is kept and can be added again."
                        action="Remove member" onConfirm={() => remove.mutate(m.id)} />
                    </TableCell>
                  )}
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      )}
      {canManage && (
        <form onSubmit={submit} className="flex flex-col gap-3 rounded-lg border bg-card p-4 sm:flex-row sm:items-end">
          <div className="flex-1 space-y-1.5">
            <Label htmlFor="am-email">Email of a registered person</Label>
            <Input id="am-email" name="email" type="email" required maxLength={254} />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="am-role">Role</Label>
            <Select value={newRole} onValueChange={setNewRole}>
              <SelectTrigger id="am-role" className="w-full sm:w-44"><SelectValue /></SelectTrigger>
              <SelectContent>{ROLES.map((r) => <SelectItem key={r} value={r}>{roleLabel[r]}</SelectItem>)}</SelectContent>
            </Select>
          </div>
          <Button type="submit" disabled={add.isPending}><UserPlus aria-hidden /> Add member</Button>
        </form>
      )}
    </Section>
  );
}

function ServiceAccounts({ canManage }: { canManage: boolean }) {
  const api = useApi();
  const accounts = useQuery({ queryKey: ['service-accounts'], queryFn: () => api<ServiceAccount[]>('/service-accounts') });
  const [issued, setIssued] = useState<{ account: string } & Issued>();
  const [svcRole, setSvcRole] = useState('VIEWER');
  const inv = [['service-accounts']];
  const create = useAction((b: { name: string; role: string; ttlDays: number }) => api<Issued>('/service-accounts', post(b)),
    { invalidate: inv, onSuccess: (r, b) => setIssued({ account: b.name, ...r }) });
  const newKey = useAction((a: ServiceAccount) => api<Issued>(`/service-accounts/${a.id}/keys`, post({})),
    { invalidate: inv, onSuccess: (r, a) => setIssued({ account: a.name, ...r }) });
  const revoke = useAction(({ a, k }: { a: string; k: string }) => api(`/service-accounts/${a}/keys/${k}`, { method: 'DELETE' }), { invalidate: inv, success: 'Key revoked' });
  const disable = useAction((a: string) => api(`/service-accounts/${a}`, { method: 'DELETE' }), { invalidate: inv, success: 'Service account disabled' });

  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = e.currentTarget;
    const f = new FormData(form);
    create.mutate({ name: String(f.get('name')), role: svcRole, ttlDays: Number(f.get('ttlDays')) }, { onSuccess: () => form.reset() });
  };

  return (
    <Section title="Service accounts" description="For pipelines and other workloads. A key is exchanged at POST /api/v1/auth/token for a 15-minute token. Service accounts are never administrators.">
      {issued && (
        <div role="status" className="space-y-2 rounded-lg border-2 border-warning bg-warning-muted p-4 text-sm">
          <p className="font-medium text-warning">New key for {issued.account}. {issued.notice}</p>
          <code className="block rounded bg-card p-2 font-mono text-xs break-all select-all">{issued.key}</code>
          <p className="flex flex-wrap items-center gap-3">
            Expires {fmtDateTime(issued.expiresAt)}.
            <Button size="sm" variant="outline" onClick={() => navigator.clipboard.writeText(issued.key)}>Copy key</Button>
            <Button size="sm" onClick={() => setIssued(undefined)}>I have stored it</Button>
          </p>
        </div>
      )}
      <ErrorNote error={accounts.error} />
      {accounts.isPending ? <LoadingBlock /> : !accounts.data?.length ? <EmptyState title="No service accounts" /> : (
        <ul className="space-y-3">
          {accounts.data.map((a) => (
            <li key={a.id} className="rounded-lg border bg-card p-4">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <p className="font-medium">{a.name} <span className="text-sm font-normal text-muted-foreground">· {roleLabel[a.role]}</span>
                  {a.disabledAt && <span className="ml-2"><StateBadge tone="neutral">Disabled {fmtDateTime(a.disabledAt)}</StateBadge></span>}</p>
                {canManage && !a.disabledAt && (
                  <div className="flex gap-2">
                    <Button size="sm" variant="outline" onClick={() => newKey.mutate(a)}><KeyRound aria-hidden /> New key</Button>
                    <Confirm trigger={<Button size="sm" variant="ghost">Disable</Button>} title={`Disable ${a.name}?`}
                      description="Every key stops working at once. This cannot be undone." action="Disable account" onConfirm={() => disable.mutate(a.id)} />
                  </div>
                )}
              </div>
              <ul className="mt-3 space-y-1.5 text-sm">
                {!a.keys.length && <li className="text-muted-foreground">No keys.</li>}
                {a.keys.map((k) => (
                  <li key={k.id} className="flex flex-wrap items-center gap-2">
                    <code className="font-mono text-xs">{k.prefix}…</code>
                    {k.revokedAt ? <StateBadge tone="neutral">revoked {fmtDateTime(k.revokedAt)}</StateBadge> : <span className="text-muted-foreground">expires {fmtDateTime(k.expiresAt)}</span>}
                    <span className="text-muted-foreground">{k.lastUsedAt ? `last used ${fmtDateTime(k.lastUsedAt)}` : 'never used'}</span>
                    {canManage && !k.revokedAt && !a.disabledAt && (
                      <Confirm trigger={<Button size="xs" variant="ghost" aria-label={`Revoke key ${k.prefix}`}>Revoke</Button>}
                        title={`Revoke key ${k.prefix}…?`} description="Workloads using it are refused from their next request." action="Revoke key"
                        onConfirm={() => revoke.mutate({ a: a.id, k: k.id })} />
                    )}
                  </li>
                ))}
              </ul>
            </li>
          ))}
        </ul>
      )}
      {canManage && (
        <form onSubmit={submit} className="grid gap-3 rounded-lg border bg-card p-4 sm:grid-cols-4 sm:items-end">
          <div className="space-y-1.5 sm:col-span-2">
            <Label htmlFor="sa-name">Name</Label>
            <Input id="sa-name" name="name" required maxLength={100} pattern="[A-Za-z0-9 ._\-]+" aria-describedby="sa-name-hint" />
            <p id="sa-name-hint" className="text-xs text-muted-foreground">Letters, digits, spaces, dots, dashes and underscores.</p>
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="sa-role">Role</Label>
            <Select value={svcRole} onValueChange={setSvcRole}>
              <SelectTrigger id="sa-role" className="w-full"><SelectValue /></SelectTrigger>
              <SelectContent>{SERVICE_ROLES.map((r) => <SelectItem key={r} value={r}>{roleLabel[r]}</SelectItem>)}</SelectContent>
            </Select>
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="sa-ttl">Key lifetime (days)</Label>
            <Input id="sa-ttl" name="ttlDays" type="number" min={1} max={365} defaultValue={90} required />
          </div>
          <div className="sm:col-span-4"><Button type="submit" disabled={create.isPending}>Create service account</Button></div>
        </form>
      )}
    </Section>
  );
}

function SecurityLog() {
  const api = useApi();
  const [check, setCheck] = useState<ChainCheck>();
  const events = useQuery({ queryKey: ['security-events'], queryFn: () => api<SecEvent[]>('/security/events?limit=200') });
  const verify = useAction(() => api<ChainCheck>('/security/events/verify'), { onSuccess: (r) => setCheck(r) });
  return (
    <Section title="Security log" description="Every sign-in, refusal and change, hash-chained per organisation."
      actions={<Button variant="outline" size="sm" onClick={() => verify.mutate()} disabled={verify.isPending}><ShieldCheck aria-hidden /> Verify integrity</Button>}>
      <div aria-live="polite">
        {check && (check.ok
          ? <p className="text-sm"><StateBadge tone="ok">Intact</StateBadge> {check.checked} events, every hash recomputes.</p>
          : <p className="text-sm" role="alert"><StateBadge tone="bad">Broken</StateBadge> at event {check.brokenAtSeq}: {check.problem}. The log was changed outside the application.</p>)}
      </div>
      <ErrorNote error={events.error} />
      {events.isPending ? <LoadingBlock /> : !events.data?.length ? <EmptyState title="No events yet" /> : (
        <div className="max-h-[32rem] overflow-auto rounded-lg border bg-card">
          <Table>
            <TableCaption className="sr-only">Security events, newest first</TableCaption>
            <TableHeader className="sticky top-0 bg-card"><TableRow>
              <TableHead scope="col">#</TableHead><TableHead scope="col">Time</TableHead><TableHead scope="col">Event</TableHead>
              <TableHead scope="col">Subject</TableHead><TableHead scope="col">Address</TableHead><TableHead scope="col">Detail</TableHead>
            </TableRow></TableHeader>
            <TableBody>
              {events.data.map((e) => (
                <TableRow key={e.seq}>
                  <TableCell className="tabular">{e.seq}</TableCell>
                  <TableCell className="tabular whitespace-nowrap">{fmtDateTime(e.at)}</TableCell>
                  <TableCell><StateBadge tone={/FAILED|DENIED|ALERT|REJECTED/.test(e.kind) ? 'warn' : 'neutral'}>{e.kind}</StateBadge></TableCell>
                  <TableCell className="max-w-48 truncate" title={e.subject ?? ''}>{e.subject ?? ''}</TableCell>
                  <TableCell className="font-mono text-xs">{e.ip ?? ''}</TableCell>
                  <TableCell><code className="block max-w-md truncate font-mono text-xs" title={e.detailJson}>{e.detailJson}</code></TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      )}
    </Section>
  );
}

export default function SecurityPage() {
  const api = useApi();
  const { isAdmin, canAudit } = useOrg();
  const status = useQuery({ queryKey: ['security-status'], queryFn: () => api<SecurityStatus>('/security/status'), enabled: isAdmin || canAudit });
  if (!isAdmin && !canAudit) return <ErrorNote error={new Error('Only administrators and auditors can see security settings.')} title="Not available for your role" />;
  return (
    <>
      <PageHeader title="Security" description={isAdmin ? 'People, workload access and the tamper-evident log.' : 'Auditor view: read-only.'} />
      <Section title="Status">
        <ErrorNote error={status.error} />
        {status.isPending ? <LoadingBlock /> : status.data && <StatusCard s={status.data} />}
      </Section>
      <Members canManage={isAdmin} />
      <ServiceAccounts canManage={isAdmin} />
      <SecurityLog />
    </>
  );
}
