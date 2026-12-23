'use client';
import Link from 'next/link';
import { useQuery } from '@tanstack/react-query';
import { ArrowRight } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { EmptyState, ErrorNote, LoadingBlock, PageHeader, Section, StateBadge, Stat } from '@/components/common';
import { InstanceHealth } from '@/components/instances';
import { Button } from '@/components/ui/button';
import { fmtDateTime } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { AiStatus, Incident, Instance, SecurityStatus } from '@/lib/types';

export default function Overview() {
  const api = useApi();
  const { org, isAdmin, canAudit } = useOrg();
  const instances = useQuery({ queryKey: ['instances'], queryFn: () => api<Instance[]>('/instances'), refetchInterval: 30_000 });
  const incidents = useQuery({ queryKey: ['incidents'], queryFn: () => api<Incident[]>('/incidents') });
  const ai = useQuery({ queryKey: ['ai-status'], queryFn: () => api<AiStatus>('/ai/status') });
  const status = useQuery({
    queryKey: ['security-status'], queryFn: () => api<SecurityStatus>('/security/status'), enabled: isAdmin || canAudit,
  });

  const list = instances.data ?? [];
  const failing = list.filter((i) => i.lastCollectError || i.lastTestOk === false).length;
  const weekAgo = Date.now() - 7 * 86_400_000;
  const recent = (incidents.data ?? []).filter((i) => new Date(i.createdAt).getTime() > weekAgo).length;
  const nameOf = (id: string) => list.find((i) => i.id === id)?.name ?? 'unknown instance';

  return (
    <>
      <PageHeader title={org.name} description="Monitored PostgreSQL instances, open investigations and the state of the evidence." />
      <ErrorNote error={instances.error ?? incidents.error} />

      <dl className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
        <Stat label="Instances" value={instances.isPending ? '…' : list.length}
          hint={`${list.filter((i) => i.collecting).length} collecting evidence`} />
        <Stat label="Needing attention" value={instances.isPending ? '…' : failing} hint="failed test or collection" />
        <Stat label="Incidents this week" value={incidents.isPending ? '…' : recent} hint={`${incidents.data?.length ?? 0} in total`} />
        <Stat label="AI copilot" value={ai.data ? (ai.data.enabled ? 'On' : 'Off') : '…'}
          hint={ai.data?.enabled ? `${ai.data.provider} ${ai.data.model}` : 'Every other feature works without it'} />
      </dl>

      <div className="grid gap-8 lg:grid-cols-5">
        <Section title="Recent incidents" className="lg:col-span-3"
          actions={<Button asChild variant="outline" size="sm"><Link href="/incidents">All incidents <ArrowRight aria-hidden /></Link></Button>}>
          {incidents.isPending ? <LoadingBlock /> : !incidents.data?.length ? (
            <EmptyState title="No incidents yet">Open one from the Incidents page to analyse a time window.</EmptyState>
          ) : (
            <ul className="divide-y rounded-lg border bg-card">
              {incidents.data.slice(0, 6).map((i) => (
                <li key={i.id}>
                  <Link href={`/incidents/${i.id}`} className="flex flex-col gap-0.5 px-4 py-3 hover:bg-muted/60 sm:flex-row sm:items-center sm:justify-between">
                    <span className="font-medium">{i.title}</span>
                    <span className="text-sm text-muted-foreground">{nameOf(i.instanceId)} · {fmtDateTime(i.windowStart)}</span>
                  </Link>
                </li>
              ))}
            </ul>
          )}
        </Section>

        <Section title="Instance health" className="lg:col-span-2"
          actions={<Button asChild variant="outline" size="sm"><Link href="/instances">Manage <ArrowRight aria-hidden /></Link></Button>}>
          {instances.isPending ? <LoadingBlock /> : !list.length ? (
            <EmptyState title="No instances">An administrator registers the databases to monitor.</EmptyState>
          ) : (
            <ul className="divide-y rounded-lg border bg-card">
              {list.map((i) => (
                <li key={i.id} className="flex items-center justify-between gap-3 px-4 py-3">
                  <Link href={`/instances/${i.id}`} className="min-w-0 truncate font-medium hover:underline">{i.name}</Link>
                  <InstanceHealth i={i} />
                </li>
              ))}
            </ul>
          )}
        </Section>
      </div>

      {status.data && (
        <Section title="Protection" description="What the deployment reports about its own safeguards.">
          <dl className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
            <div className="rounded-lg border bg-card p-4">
              <dt className="text-sm text-muted-foreground">Tenant isolation in the database</dt>
              <dd className="mt-2">{status.data.tenantIsolation?.rowLevelSecurity && status.data.tenantIsolation.restrictedLogin
                ? <StateBadge tone="ok">Row-level security, restricted login</StateBadge>
                : <StateBadge tone="warn">Not fully enforced</StateBadge>}</dd>
            </div>
            <div className="rounded-lg border bg-card p-4">
              <dt className="text-sm text-muted-foreground">Evidence retention</dt>
              <dd className="mt-2 text-sm">{status.data.evidenceRetention
                ? status.data.evidenceRetention.retentionDays === 0 ? 'Kept indefinitely'
                  : `${status.data.evidenceRetention.retentionDays} days, ${status.data.evidenceRetention.partitions} monthly partitions`
                : 'Unknown'}</dd>
            </div>
            <div className="rounded-lg border bg-card p-4">
              <dt className="text-sm text-muted-foreground">Stored credentials</dt>
              <dd className="mt-2">{status.data.credentialsOnOlderKeys === 0
                ? <StateBadge tone="ok">All on the current key</StateBadge>
                : <StateBadge tone="warn">{status.data.credentialsOnOlderKeys} on an older key</StateBadge>}</dd>
            </div>
          </dl>
        </Section>
      )}
    </>
  );
}
