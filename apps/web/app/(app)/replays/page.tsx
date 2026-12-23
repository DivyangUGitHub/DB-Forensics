'use client';
import { Suspense, useState } from 'react';
import type { FormEvent } from 'react';
import { useSearchParams } from 'next/navigation';
import { useQuery } from '@tanstack/react-query';
import { Play } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { EmptyState, ErrorNote, LoadingBlock, PageHeader, Section, StateBadge } from '@/components/common';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { fmtDateTime } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { Incident, Replay } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

const SCENARIOS = {
  LOCK_CHAIN: 'Lock chain: sessions blocking in a line',
  DEADLOCK: 'Deadlock: two sessions locking in opposite order',
  SLOW_QUERY: 'Slow query: a query that loses its index',
} as const;
const tone = (s: string) => (s === 'done' ? 'ok' : s === 'failed' ? 'bad' : s === 'running' ? 'info' : 'neutral') as 'ok' | 'bad' | 'info' | 'neutral';

function RunReplay({ incidents }: { incidents: Incident[] }) {
  const api = useApi();
  const preset = useSearchParams().get('incident') ?? '';
  const run = useAction((b: Record<string, unknown>) => api('/replays', post(b)), { invalidate: [['replays']], success: 'Replay queued' });
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const f = Object.fromEntries(new FormData(e.currentTarget)) as Record<string, string>;
    run.mutate({
      scenario: f.scenario, seed: f.seed ? Number(f.seed) : null, depth: f.depth ? Number(f.depth) : null,
      repeat: Number(f.repeat), incidentId: f.incidentId && f.incidentId !== 'none' ? f.incidentId : null,
    });
  };
  return (
    <form onSubmit={submit} className="grid gap-4 rounded-lg border bg-card p-4 sm:grid-cols-2 lg:grid-cols-6">
      <div className="space-y-1.5 sm:col-span-2 lg:col-span-3">
        <Label htmlFor="rp-scenario">Scenario</Label>
        <Select name="scenario" defaultValue="LOCK_CHAIN">
          <SelectTrigger id="rp-scenario" className="w-full"><SelectValue /></SelectTrigger>
          <SelectContent>{Object.entries(SCENARIOS).map(([v, l]) => <SelectItem key={v} value={v}>{l}</SelectItem>)}</SelectContent>
        </Select>
      </div>
      <div className="space-y-1.5 sm:col-span-2 lg:col-span-3">
        <Label htmlFor="rp-incident">Shape it on an incident</Label>
        <Select name="incidentId" defaultValue={incidents.some((i) => i.id === preset) ? preset : 'none'}>
          <SelectTrigger id="rp-incident" className="w-full"><SelectValue /></SelectTrigger>
          <SelectContent>
            <SelectItem value="none">No incident</SelectItem>
            {incidents.map((i) => <SelectItem key={i.id} value={i.id}>{i.title}</SelectItem>)}
          </SelectContent>
        </Select>
      </div>
      <div className="space-y-1.5 lg:col-span-2">
        <Label htmlFor="rp-seed">Seed</Label>
        <Input id="rp-seed" name="seed" type="number" placeholder="random" />
      </div>
      <div className="space-y-1.5 lg:col-span-2">
        <Label htmlFor="rp-depth">Chain depth</Label>
        <Input id="rp-depth" name="depth" type="number" min={2} max={5} placeholder="auto" aria-describedby="rp-hint" />
      </div>
      <div className="space-y-1.5 lg:col-span-2">
        <Label htmlFor="rp-repeat">Runs</Label>
        <Input id="rp-repeat" name="repeat" type="number" min={1} max={3} defaultValue={2} required />
      </div>
      <p id="rp-hint" className="text-xs text-muted-foreground sm:col-span-2 lg:col-span-4">
        Depth applies to lock chains; with an incident and no depth, its longest observed chain is used. Several runs check the scenario reproduces.
      </p>
      <div className="flex items-end justify-end sm:col-span-2 lg:col-span-2">
        <Button type="submit" disabled={run.isPending}><Play aria-hidden /> Start replay</Button>
      </div>
    </form>
  );
}

export default function ReplaysPage() {
  const api = useApi();
  const { canWrite } = useOrg();
  const [shown, setShown] = useState<string>();
  const replays = useQuery({
    queryKey: ['replays'], queryFn: () => api<Replay[]>('/replays'),
    refetchInterval: (q) => (q.state.data?.some((r) => r.status === 'queued' || r.status === 'running') ? 3000 : false),
  });
  const incidents = useQuery({ queryKey: ['incidents'], queryFn: () => api<Incident[]>('/incidents') });
  const detail = useQuery({ queryKey: ['replay', shown], queryFn: () => api<unknown>(`/replays/${shown}`), enabled: !!shown });

  return (
    <>
      <PageHeader title="Replays"
        description="A replay rebuilds the shape of an incident on synthetic data in a throwaway database on a separate, isolated instance. It is approximate, never exact, and never touches a monitored database." />
      {canWrite && <Section title="Run a replay"><Suspense><RunReplay incidents={incidents.data ?? []} /></Suspense></Section>}
      <Section title="History">
        <ErrorNote error={replays.error} />
        {replays.isPending ? <LoadingBlock /> : !replays.data?.length ? <EmptyState title="No replays yet" /> : (
          <div className="overflow-x-auto rounded-lg border bg-card">
            <Table>
              <TableCaption className="sr-only">Replays, newest first</TableCaption>
              <TableHeader>
                <TableRow>
                  <TableHead scope="col">Scenario</TableHead><TableHead scope="col">Seed</TableHead>
                  <TableHead scope="col">Status</TableHead><TableHead scope="col">Started</TableHead>
                  <TableHead scope="col"><span className="sr-only">Actions</span></TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {replays.data.map((r) => (
                  <TableRow key={r.id}>
                    <TableCell className="font-medium">{r.scenario}</TableCell>
                    <TableCell className="tabular">{r.seed}</TableCell>
                    <TableCell><StateBadge tone={tone(r.status)}>{r.status}{r.status === 'done' ? (r.exact ? ', exact' : ', approximate') : ''}</StateBadge>
                      {r.error && <span className="ml-2 text-sm text-destructive">{r.error}</span>}</TableCell>
                    <TableCell className="tabular">{fmtDateTime(r.createdAt)}</TableCell>
                    <TableCell><Button size="sm" variant="outline" onClick={() => setShown(r.id)} aria-label={`View result of replay ${r.scenario} seed ${r.seed}`}>View</Button></TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </div>
        )}
        {shown && (
          <div className="space-y-2">
            <h3 className="text-sm font-medium">Result</h3>
            {detail.isPending ? <LoadingBlock rows={2} /> : <pre className="max-h-96 overflow-auto rounded-lg border bg-card p-4 font-mono text-xs">{JSON.stringify(detail.data, null, 2)}</pre>}
          </div>
        )}
      </Section>
    </>
  );
}
