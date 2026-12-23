'use client';
import { useState } from 'react';
import { CartesianGrid, Line, LineChart, XAxis, YAxis } from 'recharts';
import { EmptyState, Hash } from '@/components/common';
import { Button } from '@/components/ui/button';
import { ChartContainer, ChartTooltip, ChartTooltipContent } from '@/components/ui/chart';
import type { ChartConfig } from '@/components/ui/chart';
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { fmtDateTime, fmtDuration, fmtNum, fmtTime } from '@/lib/format';
import type { Point } from '@/lib/types';

type Metric = { key: 'blockedSessions' | 'longestXactSeconds' | 'deadlocks'; title: string; unit: string; step?: boolean; fmt: (v: number) => string };

// Three measures on three scales: small multiples sharing the time axis, never one chart with two y-axes.
const METRICS: Metric[] = [
  { key: 'blockedSessions', title: 'Blocked sessions', unit: 'sessions', fmt: (v) => fmtNum(v) },
  { key: 'longestXactSeconds', title: 'Longest open transaction', unit: 'seconds', fmt: (v) => fmtDuration(v) },
  { key: 'deadlocks', title: 'Deadlocks (server counter)', unit: 'total since stats reset', step: true, fmt: (v) => fmtNum(v) },
];

function MetricChart({ m, data }: { m: Metric; data: (Point & { t: number })[] }) {
  const config = { [m.key]: { label: m.title, color: 'var(--chart-1)' } } satisfies ChartConfig;
  const values = data.map((d) => d[m.key]).filter((v): v is number => v != null);
  const peak = values.length ? Math.max(...values) : null;
  return (
    <figure className="rounded-lg border bg-card p-3">
      <figcaption className="flex flex-wrap items-baseline justify-between gap-2 px-1 pb-2">
        <span className="text-sm font-medium">{m.title}</span>
        <span className="text-xs text-muted-foreground">{peak == null ? 'no values' : `peak ${m.fmt(peak)} · ${m.unit}`}</span>
      </figcaption>
      <ChartContainer config={config} className="aspect-auto h-36 w-full" aria-hidden>
        <LineChart data={data} syncId="incident-timeline" margin={{ top: 4, right: 8, bottom: 0, left: 0 }} accessibilityLayer={false}>
          <CartesianGrid vertical={false} strokeDasharray="3 3" />
          <XAxis dataKey="t" type="number" scale="time" domain={['dataMin', 'dataMax']} tickFormatter={(t: number) => fmtTime(new Date(t).toISOString())}
            tickLine={false} axisLine={false} minTickGap={48} fontSize={11} />
          <YAxis width={44} tickLine={false} axisLine={false} allowDecimals={m.key !== 'blockedSessions' && m.key !== 'deadlocks'}
            tickFormatter={(v: number) => fmtNum(v, m.key === 'longestXactSeconds' && v < 10 ? 1 : 0)} fontSize={11}
            domain={m.step ? ['dataMin', 'dataMax'] : [0, 'auto']} />
          <ChartTooltip cursor={{ strokeWidth: 1 }} content={<ChartTooltipContent
            labelFormatter={(_l, p) => fmtDateTime(new Date((p?.[0]?.payload as { t: number })?.t).toISOString())}
            formatter={(v) => <span className="tabular">{m.fmt(Number(v))}</span>} />} />
          <Line dataKey={m.key} type={m.step ? 'stepAfter' : 'linear'} stroke={`var(--color-${m.key})`} strokeWidth={2}
            dot={false} activeDot={{ r: 4 }} connectNulls={false} isAnimationActive={false} />
        </LineChart>
      </ChartContainer>
    </figure>
  );
}

export function Timeline({ points }: { points: Point[] }) {
  const [table, setTable] = useState(false);
  if (!points.length) {
    return <EmptyState title="No stored evidence in this window">Start the instance's collector, or collect now, and the snapshots appear here.</EmptyState>;
  }
  const data = points.map((p) => ({ ...p, t: new Date(p.observedAt).getTime() }));
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-sm text-muted-foreground">
          {points.length} snapshots from {fmtTime(points[0].observedAt)} to {fmtTime(points[points.length - 1].observedAt)}. Hover a chart for exact values.
        </p>
        <Button variant="outline" size="sm" aria-expanded={table} aria-controls="timeline-table" onClick={() => setTable(!table)}>
          {table ? 'Hide data table' : 'Show data table'}
        </Button>
      </div>
      <p className="sr-only">The charts below are also available as a data table with the button above.</p>
      <div className="grid gap-3 xl:grid-cols-3">
        {METRICS.map((m) => <MetricChart key={m.key} m={m} data={data} />)}
      </div>
      {table && (
        <div id="timeline-table" className="max-h-[28rem] overflow-auto rounded-lg border bg-card">
          <Table>
            <TableCaption className="sr-only">Every stored snapshot in the incident window</TableCaption>
            <TableHeader className="sticky top-0 bg-card">
              <TableRow>
                <TableHead scope="col">#</TableHead>
                <TableHead scope="col">Observed</TableHead>
                <TableHead scope="col" className="text-right">Blocked sessions</TableHead>
                <TableHead scope="col" className="text-right">Longest open transaction</TableHead>
                <TableHead scope="col" className="text-right">Deadlock counter</TableHead>
                <TableHead scope="col">Record hash</TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {points.map((p) => (
                <TableRow key={p.id}>
                  <TableCell className="tabular">{p.seq}</TableCell>
                  <TableCell className="tabular">{fmtTime(p.observedAt)}</TableCell>
                  <TableCell className="text-right tabular">{p.blockedSessions ?? ''}</TableCell>
                  <TableCell className="text-right tabular">{fmtDuration(p.longestXactSeconds)}</TableCell>
                  <TableCell className="text-right tabular">{p.deadlocks ?? ''}</TableCell>
                  <TableCell><Hash value={p.hash} /></TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      )}
    </div>
  );
}
