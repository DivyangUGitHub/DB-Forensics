'use client';
import { useState } from 'react';
import Link from 'next/link';
import { useParams } from 'next/navigation';
import { useQuery } from '@tanstack/react-query';
import { FlaskConical } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { ErrorNote, LoadingBlock, PageHeader } from '@/components/common';
import { AiPanel } from '@/components/incident/ai';
import { Locks } from '@/components/incident/locks';
import { Queries } from '@/components/incident/queries';
import { Reports } from '@/components/incident/report';
import { Timeline } from '@/components/incident/timeline';
import { Button } from '@/components/ui/button';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { fmtDateTime, fmtDuration } from '@/lib/format';
import { useApi } from '@/lib/session';
import type { DepGraph, Incident, Instance, Point, QueryReport } from '@/lib/types';

const TABS = [
  ['timeline', 'Timeline'], ['locks', 'Locks'], ['queries', 'Queries'], ['report', 'Report'], ['ai', 'AI'],
] as const;
type Tab = (typeof TABS)[number][0];

export default function IncidentPage() {
  const { id } = useParams<{ id: string }>();
  const api = useApi();
  const { canWrite } = useOrg();
  const [tab, setTab] = useState<Tab>('timeline');
  const incidents = useQuery({ queryKey: ['incidents'], queryFn: () => api<Incident[]>('/incidents') });
  const incident = incidents.data?.find((i) => i.id === id);
  const instance = useQuery({
    queryKey: ['instance', incident?.instanceId], queryFn: () => api<Instance>(`/instances/${incident!.instanceId}`), enabled: !!incident,
  });
  const timeline = useQuery({ queryKey: ['timeline', id], queryFn: () => api<Point[]>(`/incidents/${id}/timeline`), enabled: tab === 'timeline' });
  const locks = useQuery({ queryKey: ['locks', id], queryFn: () => api<DepGraph>(`/incidents/${id}/dependency-graph`), enabled: tab === 'locks' });
  const queries = useQuery({ queryKey: ['queries', id], queryFn: () => api<QueryReport>(`/incidents/${id}/queries`), enabled: tab === 'queries' });

  if (incidents.isPending) return <LoadingBlock rows={4} />;
  if (incidents.error) return <ErrorNote error={incidents.error} />;
  if (!incident) return <ErrorNote error={new Error('This incident does not exist in your organisation.')} title="Incident not found" />;

  const length = (new Date(incident.windowEnd).getTime() - new Date(incident.windowStart).getTime()) / 1000;
  return (
    <>
      <PageHeader title={incident.title}
        description={<>
          {instance.data ? <Link href={`/instances/${incident.instanceId}`} className="text-primary underline underline-offset-2 hover:decoration-2">{instance.data.name}</Link> : 'Instance'}
          {' · '}{fmtDateTime(incident.windowStart)} to {fmtDateTime(incident.windowEnd)} ({fmtDuration(length)})
        </>}
        actions={canWrite && <Button asChild variant="outline"><Link href={`/replays?incident=${id}`}><FlaskConical aria-hidden /> Replay this incident</Link></Button>} />

      <Tabs value={tab} onValueChange={(v) => setTab(v as Tab)}>
        <div className="-m-1 overflow-x-auto overflow-y-hidden p-1">
          <TabsList>
            {TABS.map(([v, l]) => <TabsTrigger key={v} value={v}>{l}</TabsTrigger>)}
          </TabsList>
        </div>
        <TabsContent value="timeline" className="pt-4">
          <ErrorNote error={timeline.error} />
          {timeline.isPending ? <LoadingBlock rows={3} /> : timeline.data && <Timeline points={timeline.data} />}
        </TabsContent>
        <TabsContent value="locks" className="pt-4">
          <ErrorNote error={locks.error} />
          {locks.isPending ? <LoadingBlock rows={3} /> : locks.data && <Locks data={locks.data} />}
        </TabsContent>
        <TabsContent value="queries" className="pt-4">
          <ErrorNote error={queries.error} />
          {queries.isPending ? <LoadingBlock rows={3} /> : queries.data && <Queries data={queries.data} instanceId={incident.instanceId} />}
        </TabsContent>
        <TabsContent value="report" className="pt-4"><Reports incidentId={id} /></TabsContent>
        <TabsContent value="ai" className="pt-4"><AiPanel incidentId={id} /></TabsContent>
      </Tabs>
    </>
  );
}
