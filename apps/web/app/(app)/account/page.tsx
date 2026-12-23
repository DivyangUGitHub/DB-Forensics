'use client';
import { useState } from 'react';
import type { FormEvent } from 'react';
import { useQuery } from '@tanstack/react-query';
import { ShieldCheck, ShieldOff } from 'lucide-react';
import { useOrg } from '@/components/app-shell';
import { ErrorNote, LoadingBlock, PageHeader, Section, StateBadge } from '@/components/common';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { roleLabel } from '@/lib/format';
import { useApi, useSession } from '@/lib/session';
import type { MfaStatus } from '@/lib/types';
import { post, useAction } from '@/lib/use-action';

const group = (s: string) => s.replace(/(.{4})/g, '$1 ').trim();

function CodeInput({ id, label = 'Code from your authenticator app' }: { id: string; label?: string }) {
  return (
    <div className="space-y-1.5">
      <Label htmlFor={id}>{label}</Label>
      <Input id={id} name="otp" inputMode="numeric" autoComplete="one-time-code" required pattern="[0-9]{6}" maxLength={6}
        className="w-40 font-mono tracking-[0.3em]" />
    </div>
  );
}

export default function AccountPage() {
  const api = useApi();
  // Turning it on or off ends every sign-in of this account on the server, this one included, so end it here too.
  const { logout } = useSession();
  const { org, role } = useOrg();
  const status = useQuery({ queryKey: ['mfa'], queryFn: () => api<MfaStatus>('/auth/mfa') });
  const [secret, setSecret] = useState<{ secret: string; otpauthUri: string }>();
  const inv = [['mfa']];
  const setup = useAction(() => api<{ secret: string; otpauthUri: string }>('/auth/mfa/setup', post()), { invalidate: inv, onSuccess: (r) => setSecret(r) });
  const enable = useAction((otp: string) => api('/auth/mfa/enable', post({ otp })), {
    invalidate: inv, success: 'Two-step sign-in is on. Sign in again with a code; every other session was signed out too.',
    onSuccess: () => { setSecret(undefined); void logout(); },
  });
  const disable = useAction((b: { password: string; otp: string }) => api('/auth/mfa/disable', post(b)), {
    invalidate: inv, success: 'Two-step sign-in is off. Every session was signed out; sign in again.', onSuccess: () => { void logout(); },
  });

  const submitEnable = (e: FormEvent<HTMLFormElement>) => { e.preventDefault(); enable.mutate(String(new FormData(e.currentTarget).get('otp'))); };
  const submitDisable = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const f = new FormData(e.currentTarget);
    disable.mutate({ password: String(f.get('password')), otp: String(f.get('otp')) });
  };

  return (
    <>
      <PageHeader title="Account" description={`${roleLabel[role]} in ${org.name}.`} />
      <Section title="Two-step sign-in" description="A 6-digit code from an authenticator app is needed after the password. Each code works once.">
        <ErrorNote error={status.error} />
        {status.isPending ? <LoadingBlock rows={2} /> : status.data && (
          <div className="max-w-2xl space-y-4 rounded-lg border bg-card p-4 sm:p-6">
            <p className="flex items-center gap-2 text-sm">Status: {status.data.enabled ? <StateBadge tone="ok">On</StateBadge> : <StateBadge tone="warn">Off</StateBadge>}</p>

            {!status.data.enabled && !secret && (
              <Button onClick={() => setup.mutate()} disabled={setup.isPending}><ShieldCheck aria-hidden /> Set up two-step sign-in</Button>
            )}

            {!status.data.enabled && secret && (
              <form onSubmit={submitEnable} className="space-y-4">
                <ol className="list-decimal space-y-3 pl-5 text-sm">
                  <li>
                    In your authenticator app, add an account with this key (time-based, 6 digits, 30 seconds):
                    <code className="mt-1 block w-fit rounded bg-muted px-2 py-1 font-mono text-sm tracking-wider select-all">{group(secret.secret)}</code>
                    <span className="mt-1 block text-xs text-muted-foreground">Or paste this setup link into an app that accepts one:</span>
                    <code className="mt-1 block rounded bg-muted px-2 py-1 font-mono text-xs break-all select-all">{secret.otpauthUri}</code>
                  </li>
                  <li>Enter the code the app shows now to confirm.</li>
                </ol>
                <CodeInput id="mfa-enable" />
                <Button type="submit" disabled={enable.isPending}>Turn on</Button>
              </form>
            )}

            {status.data.enabled && (
              <form onSubmit={submitDisable} className="space-y-4">
                <p className="text-sm text-muted-foreground">Turning it off needs your password and a current code.</p>
                <div className="space-y-1.5">
                  <Label htmlFor="mfa-pass">Password</Label>
                  <Input id="mfa-pass" name="password" type="password" required maxLength={128} autoComplete="current-password" className="max-w-sm" />
                </div>
                <CodeInput id="mfa-disable" />
                <Button type="submit" variant="destructive" disabled={disable.isPending}><ShieldOff aria-hidden /> Turn off</Button>
              </form>
            )}
          </div>
        )}
      </Section>
    </>
  );
}
