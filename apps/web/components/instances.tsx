'use client';
import { useState } from 'react';
import type { FormEvent } from 'react';
import { Plus } from 'lucide-react';
import { StateBadge } from '@/components/common';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle, DialogTrigger } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { useApi } from '@/lib/session';
import type { Instance } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

/** One summary of an instance's state, worst first. */
export function InstanceHealth({ i }: { i: Instance }) {
  if (i.lastCollectError) return <StateBadge tone="bad">Collection failing</StateBadge>;
  if (i.lastTestOk === false) return <StateBadge tone="bad">Connection failed</StateBadge>;
  if (i.collecting) return <StateBadge tone="ok">Collecting</StateBadge>;
  if (i.lastTestOk) return <StateBadge tone="neutral">Idle</StateBadge>;
  return <StateBadge tone="warn">Not tested</StateBadge>;
}

function Field({ id, label, hint, children }: { id: string; label: string; hint?: string; children: React.ReactNode }) {
  return (
    <div className="space-y-1.5">
      <Label htmlFor={id}>{label}</Label>
      {children}
      {hint && <p id={`${id}-hint`} className="text-xs text-muted-foreground">{hint}</p>}
    </div>
  );
}

export function RegisterInstanceDialog() {
  const api = useApi();
  const [open, setOpen] = useState(false);
  const register = useAction((body: Record<string, unknown>) => api('/instances', post(body)), {
    invalidate: [['instances']], success: 'Instance registered', onSuccess: () => setOpen(false),
  });
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const f = Object.fromEntries(new FormData(e.currentTarget)) as Record<string, string>;
    register.mutate({ ...f, port: Number(f.port) });
  };
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild><Button><Plus aria-hidden /> Register instance</Button></DialogTrigger>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>Register a PostgreSQL instance</DialogTitle>
          <DialogDescription>
            Use a least-privilege monitoring role such as one with <code className="font-mono">pg_monitor</code>. Superuser roles are
            refused. The password is encrypted at rest and never shown again.
          </DialogDescription>
        </DialogHeader>
        <form id="register-instance" onSubmit={submit} className="grid gap-4 sm:grid-cols-6">
          <div className="sm:col-span-6"><Field id="ri-name" label="Name"><Input id="ri-name" name="name" required maxLength={100} /></Field></div>
          <div className="sm:col-span-4"><Field id="ri-host" label="Host"><Input id="ri-host" name="host" required maxLength={255} /></Field></div>
          <div className="sm:col-span-2">
            <Field id="ri-port" label="Port"><Input id="ri-port" name="port" type="number" defaultValue={5432} min={1} max={65535} required /></Field>
          </div>
          <div className="sm:col-span-3"><Field id="ri-db" label="Database"><Input id="ri-db" name="database" required maxLength={63} /></Field></div>
          <div className="sm:col-span-3"><Field id="ri-user" label="Username"><Input id="ri-user" name="username" required maxLength={63} autoComplete="off" /></Field></div>
          <div className="sm:col-span-3">
            <Field id="ri-pass" label="Password"><Input id="ri-pass" name="password" type="password" required maxLength={256} autoComplete="new-password" /></Field>
          </div>
          <div className="sm:col-span-3">
            <Field id="ri-ssl" label="TLS mode" hint="verify-full checks the server certificate and host name.">
              <Select name="sslmode" defaultValue="verify-full">
                <SelectTrigger id="ri-ssl" className="w-full" aria-describedby="ri-ssl-hint"><SelectValue /></SelectTrigger>
                <SelectContent>
                  {['verify-full', 'verify-ca', 'require', 'disable'].map((m) => <SelectItem key={m} value={m}>{m}</SelectItem>)}
                </SelectContent>
              </Select>
            </Field>
          </div>
        </form>
        <DialogFooter>
          <Button type="submit" form="register-instance" disabled={register.isPending}>
            {register.isPending ? 'Registering…' : 'Register'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
