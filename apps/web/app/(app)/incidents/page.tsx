'use client';
import { useState } from 'react';
import type { FormEvent } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useQuery } from '@tanstack/react-query';
import { Plus } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { EmptyState, ErrorNote, LoadingBlock, PageHeader } from '@/components/common';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle, DialogTrigger } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { fmtDateTime, fmtDuration } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { Incident, Instance } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

/** datetime-local wants local time without a zone. */
function localInput(d: Date) {
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}`;
}

function OpenIncident({ instances }: { instances: Instance[] }) {
  const api = useApi();
  const router = useRouter();
  const [open, setOpen] = useState(false);
  const [error, setError] = useState<string>();
  const now = new Date();
  const create = useAction((b: Record<string, string>) => api<{ id: string }>('/incidents', post(b)), {
    invalidate: [['incidents']], success: 'Incident opened',
    onSuccess: (r) => { setOpen(false); router.push(`/incidents/${r.id}`); },
  });
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const f = Object.fromEntries(new FormData(e.currentTarget)) as Record<string, string>;
    const start = new Date(f.start), end = new Date(f.end);
    if (!(end > start)) { setError('The window must end after it starts.'); return; }
    if (end.getTime() - start.getTime() > 24 * 3_600_000) { setError('A window can be at most 24 hours long. Open one incident per day.'); return; }
    setError(undefined);
    create.mutate({ instanceId: f.instanceId, title: f.title, windowStart: start.toISOString(), windowEnd: end.toISOString() });
  };
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild><Button disabled={!instances.length}><Plus aria-hidden /> Open incident</Button></DialogTrigger>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>Open an incident</DialogTitle>
          <DialogDescription>An incident is a time window of up to 24 hours on one instance. Analysis uses the evidence stored inside it.</DialogDescription>
        </DialogHeader>
        <form id="open-incident" onSubmit={submit} className="grid gap-4 sm:grid-cols-2">
          <div className="space-y-1.5 sm:col-span-2">
            <Label htmlFor="oi-title">Title</Label>
            <Input id="oi-title" name="title" required maxLength={200} placeholder="Checkout latency spike" />
          </div>
          <div className="space-y-1.5 sm:col-span-2">
            <Label htmlFor="oi-inst">Instance</Label>
            <Select name="instanceId" defaultValue={instances[0]?.id} required>
              <SelectTrigger id="oi-inst" className="w-full"><SelectValue /></SelectTrigger>
              <SelectContent>{instances.map((i) => <SelectItem key={i.id} value={i.id}>{i.name}</SelectItem>)}</SelectContent>
            </Select>
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="oi-start">From</Label>
            <Input id="oi-start" name="start" type="datetime-local" required defaultValue={localInput(new Date(now.getTime() - 30 * 60_000))} />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="oi-end">To</Label>
            <Input id="oi-end" name="end" type="datetime-local" required defaultValue={localInput(now)} />
          </div>
          {error && <p role="alert" className="text-sm text-destructive sm:col-span-2">{error}</p>}
        </form>
        <DialogFooter><Button type="submit" form="open-incident" disabled={create.isPending}>Open</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export default function IncidentsPage() {
  const api = useApi();
  const { canWrite } = useOrg();
  const incidents = useQuery({ queryKey: ['incidents'], queryFn: () => api<Incident[]>('/incidents') });
  const instances = useQuery({ queryKey: ['instances'], queryFn: () => api<Instance[]>('/instances') });
  const nameOf = (id: string) => instances.data?.find((i) => i.id === id)?.name ?? '…';

  return (
    <>
      <PageHeader title="Incidents" description="Time windows under investigation. Each one has a timeline, lock analysis, query changes, reports and replays."
        actions={canWrite && <OpenIncident instances={instances.data ?? []} />} />
      <ErrorNote error={incidents.error} />
      {incidents.isPending ? <LoadingBlock rows={4} /> : !incidents.data?.length ? (
        <EmptyState title="No incidents yet">{canWrite ? 'Open one for the time window you want to analyse.' : 'Investigators open incidents.'}</EmptyState>
      ) : (
        <div className="overflow-x-auto rounded-lg border bg-card">
          <Table>
            <TableCaption className="sr-only">Incidents, newest first</TableCaption>
            <TableHeader>
              <TableRow>
                <TableHead scope="col">Title</TableHead>
                <TableHead scope="col">Instance</TableHead>
                <TableHead scope="col">Window start</TableHead>
                <TableHead scope="col">Length</TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {incidents.data.map((n) => (
                <TableRow key={n.id}>
                  <TableCell><Link href={`/incidents/${n.id}`} className="font-medium text-primary hover:underline">{n.title}</Link></TableCell>
                  <TableCell>{nameOf(n.instanceId)}</TableCell>
                  <TableCell className="tabular">{fmtDateTime(n.windowStart)}</TableCell>
                  <TableCell className="tabular">{fmtDuration((new Date(n.windowEnd).getTime() - new Date(n.windowStart).getTime()) / 1000)}</TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      )}
    </>
  );
}
