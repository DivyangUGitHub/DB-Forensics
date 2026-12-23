'use client';
import { useState } from 'react';
import type { ReactNode } from 'react';
import { AlertTriangle, Check, Copy } from 'lucide-react';
import { Alert, AlertDescription, AlertTitle } from '@/components/ui/alert';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { Table, TableBody, TableCaption, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { ApiError } from '@/lib/session';
import type { Row } from '@/lib/types';
import { cn } from '@/lib/utils';

export function PageHeader({ title, description, actions }: { title: string; description?: ReactNode; actions?: ReactNode }) {
  return (
    <header className="flex flex-col gap-3 border-b pb-5 sm:flex-row sm:items-end sm:justify-between">
      <div className="min-w-0">
        <h1 className="text-xl font-semibold tracking-tight text-balance sm:text-2xl">{title}</h1>
        {description && <p className="mt-1 max-w-prose text-sm text-muted-foreground">{description}</p>}
      </div>
      {actions && <div className="flex flex-wrap gap-2">{actions}</div>}
    </header>
  );
}

export function Section({ title, description, actions, children, className }: {
  title: string; description?: ReactNode; actions?: ReactNode; children: ReactNode; className?: string;
}) {
  const id = `s-${title.toLowerCase().replace(/[^a-z0-9]+/g, '-')}`;
  return (
    <section aria-labelledby={id} className={cn('space-y-3', className)}>
      <div className="flex flex-wrap items-end justify-between gap-2">
        <div>
          <h2 id={id} className="text-base font-semibold">{title}</h2>
          {description && <p className="text-sm text-muted-foreground">{description}</p>}
        </div>
        {actions}
      </div>
      {children}
    </section>
  );
}

export function EmptyState({ title, children }: { title: string; children?: ReactNode }) {
  return (
    <div className="rounded-lg border border-dashed px-4 py-8 text-center">
      <p className="font-medium">{title}</p>
      {children && <div className="mx-auto mt-1 max-w-prose text-sm text-muted-foreground">{children}</div>}
    </div>
  );
}

export function ErrorNote({ error, title = 'Something went wrong' }: { error: unknown; title?: string }) {
  if (!error) return null;
  const e = error as Error;
  const retry = error instanceof ApiError && error.retryAfter ? ` Try again in ${error.retryAfter} s.` : '';
  return (
    <Alert variant="destructive" role="alert">
      <AlertTriangle aria-hidden />
      <AlertTitle>{title}</AlertTitle>
      <AlertDescription>{e.message}{retry}</AlertDescription>
    </Alert>
  );
}

export function LoadingBlock({ rows = 3, label = 'Loading' }: { rows?: number; label?: string }) {
  return (
    <div role="status" aria-label={label} className="space-y-2">
      {Array.from({ length: rows }, (_, i) => <Skeleton key={i} className="h-9 w-full" />)}
    </div>
  );
}

/** A hash or id: monospace, shortened for the eye, complete for copy and for screen readers. */
export function Hash({ value, chars = 12, copy = false }: { value: string; chars?: number; copy?: boolean }) {
  const [copied, setCopied] = useState(false);
  const short = value.length > chars ? `${value.slice(0, chars)}…` : value;
  return (
    <span className="inline-flex items-center gap-1 align-middle">
      <code className="rounded bg-muted px-1.5 py-0.5 font-mono text-xs" title={value}>
        <span aria-hidden>{short}</span>
        <span className="sr-only">{value}</span>
      </code>
      {copy && (
        <Button type="button" variant="ghost" size="icon-xs" aria-label={copied ? 'Copied' : 'Copy full value'}
          onClick={async () => { await navigator.clipboard.writeText(value); setCopied(true); setTimeout(() => setCopied(false), 1500); }}>
          {copied ? <Check aria-hidden /> : <Copy aria-hidden />}
        </Button>
      )}
    </span>
  );
}

type Tone = 'ok' | 'warn' | 'bad' | 'neutral' | 'info';
const toneClass: Record<Tone, string> = {
  ok: 'bg-success-muted text-success border-success/30',
  warn: 'bg-warning-muted text-warning border-warning/30',
  bad: 'bg-danger-muted text-destructive border-destructive/30',
  neutral: 'bg-muted text-muted-foreground border-border',
  info: 'bg-accent text-accent-foreground border-primary/25',
};

/** A status in words, with colour as a second cue only. */
export function StateBadge({ tone, children }: { tone: Tone; children: ReactNode }) {
  return (
    <span className={cn('inline-flex items-center gap-1.5 rounded-md border px-2 py-0.5 text-xs font-medium whitespace-nowrap', toneClass[tone])}>
      <span aria-hidden className="size-1.5 rounded-full bg-current" />
      {children}
    </span>
  );
}

export const confidenceTone = (c: string): Tone => (c === 'high' ? 'bad' : c === 'medium' ? 'warn' : 'neutral');

const label = (k: string) => k.replace(/([a-z])([A-Z])/g, '$1 $2').replace(/_/g, ' ').replace(/^./, (c) => c.toUpperCase());

/** Rows of evidence as a table, columns from the first row. Wide tables scroll inside their own box. */
export function RowsTable({ caption, rows, empty = 'None.' }: { caption: string; rows?: Row[] | string; empty?: string }) {
  if (typeof rows === 'string' || !rows) return null;
  return (
    <div className="space-y-2">
      <h3 className="text-sm font-medium">{caption}</h3>
      {rows.length === 0 ? <p className="text-sm text-muted-foreground">{empty}</p> : (
        <div className="rounded-md border">
          <Table scrollLabel={caption}>
            <TableCaption className="sr-only">{caption}</TableCaption>
            <TableHeader>
              <TableRow>{Object.keys(rows[0]).map((k) => <TableHead key={k} scope="col">{label(k)}</TableHead>)}</TableRow>
            </TableHeader>
            <TableBody>
              {rows.map((r, i) => (
                <TableRow key={i}>
                  {Object.values(r).map((v, j) => (
                    <TableCell key={j} className={cn('tabular', typeof v === 'number' && 'text-right')}>{v == null ? '' : String(v)}</TableCell>
                  ))}
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      )}
    </div>
  );
}

export function Notes({ notes }: { notes: string[] }) {
  if (!notes.length) return null;
  return (
    <ul className="list-disc space-y-1 pl-5 text-sm text-muted-foreground">
      {notes.map((n, i) => <li key={i}>{n}</li>)}
    </ul>
  );
}

export function Stat({ label: l, value, hint }: { label: string; value: ReactNode; hint?: ReactNode }) {
  return (
    <div className="rounded-lg border bg-card p-4">
      <dt className="text-sm text-muted-foreground">{l}</dt>
      <dd className="mt-1 text-2xl font-semibold tabular">{value}</dd>
      {hint && <dd className="mt-1 text-xs text-muted-foreground">{hint}</dd>}
    </div>
  );
}
