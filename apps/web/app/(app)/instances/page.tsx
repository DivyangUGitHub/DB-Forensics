'use client';
import Link from 'next/link';
import { useQuery } from '@tanstack/react-query';
import { useOrg } from '@/components/app-shell';
import { EmptyState, ErrorNote, LoadingBlock, PageHeader } from '@/components/common';
import { InstanceHealth, RegisterInstanceDialog } from '@/components/instances';
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { fmtAgo } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { Instance } from '@/lib/types';

export default function InstancesPage() {
  const api = useApi();
  const { isAdmin } = useOrg();
  const q = useQuery({ queryKey: ['instances'], queryFn: () => api<Instance[]>('/instances'), refetchInterval: 15_000 });

  return (
    <>
      <PageHeader title="Instances" description="PostgreSQL databases this organisation monitors. Open one to test it, collect evidence or verify its chain."
        actions={isAdmin && <RegisterInstanceDialog />} />
      <ErrorNote error={q.error} />
      {q.isPending ? <LoadingBlock rows={4} /> : !q.data?.length ? (
        <EmptyState title="No instances registered">
          {isAdmin ? 'Register the first database to monitor.' : 'An administrator registers the databases to monitor.'}
        </EmptyState>
      ) : (
        <div className="overflow-x-auto rounded-lg border bg-card">
          <Table>
            <TableCaption className="sr-only">Monitored instances</TableCaption>
            <TableHeader>
              <TableRow>
                <TableHead scope="col">Name</TableHead>
                <TableHead scope="col">Target</TableHead>
                <TableHead scope="col">State</TableHead>
                <TableHead scope="col">Last evidence</TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {q.data.map((i) => (
                <TableRow key={i.id}>
                  <TableCell><Link href={`/instances/${i.id}`} className="font-medium text-primary hover:underline">{i.name}</Link></TableCell>
                  <TableCell className="font-mono text-xs">{i.username}@{i.host}:{i.port}/{i.database}</TableCell>
                  <TableCell><InstanceHealth i={i} /></TableCell>
                  <TableCell className="text-muted-foreground">{fmtAgo(i.lastCollectAt)}</TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      )}
    </>
  );
}
