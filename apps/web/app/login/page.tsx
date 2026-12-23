'use client';
import { Suspense, useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { useRouter, useSearchParams } from 'next/navigation';
import { Activity, KeyRound } from 'lucide-react';
import { ErrorNote } from '@/components/common';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { ApiError, useSession } from '@/lib/session';

/** Only paths on this site: "/x" yes, "//evil.example" and "https://..." no. */
function safeNext(n: string | null) {
  return n && n.startsWith('/') && !n.startsWith('//') && !n.startsWith('/\\') ? n : '/';
}

function LoginForm() {
  const { status, login } = useSession();
  const router = useRouter();
  const next = safeNext(useSearchParams().get('next'));
  const [mode, setMode] = useState<'login' | 'register'>('login');
  const [step, setStep] = useState<'password' | 'code'>('password');
  const [creds, setCreds] = useState<{ email: string; password: string }>();
  const [error, setError] = useState<unknown>();
  const [busy, setBusy] = useState(false);
  const codeRef = useRef<HTMLInputElement>(null);

  useEffect(() => { if (status === 'signed-in') router.replace(next); }, [status, router, next]);
  useEffect(() => { if (step === 'code') codeRef.current?.focus(); }, [step]);

  async function run(fn: () => Promise<void>) {
    setBusy(true); setError(undefined);
    try { await fn(); } catch (e) { setError(e); } finally { setBusy(false); }
  }

  const submitPassword = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const f = new FormData(e.currentTarget);
    const c = { email: String(f.get('email')), password: String(f.get('password')) };
    run(async () => {
      if (mode === 'register') {
        const r = await fetch('/api/v1/auth/register', {
          method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(c),
        });
        if (!r.ok) {
          const p = await r.json().catch(() => null) as { detail?: string } | null;
          throw new ApiError(r.status, p?.detail ?? 'registration failed');
        }
      }
      const result = await login(c.email, c.password);
      if (result === 'mfa') { setCreds(c); setStep('code'); }
    });
  };

  const submitCode = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const otp = String(new FormData(e.currentTarget).get('otp')).replace(/\s/g, '');
    run(async () => { if (creds) await login(creds.email, creds.password, otp); });
  };

  return (
    <main id="main" className="grid min-h-dvh lg:grid-cols-[1fr_minmax(0,32rem)]">
      <section aria-hidden className="relative hidden overflow-hidden border-r bg-sidebar lg:block">
        <div className="absolute inset-0 bg-[linear-gradient(to_right,var(--border)_1px,transparent_1px),linear-gradient(to_bottom,var(--border)_1px,transparent_1px)] bg-[size:48px_48px] opacity-60" />
        <div className="relative flex h-full flex-col justify-end gap-4 p-12">
          <p className="max-w-md text-3xl font-semibold tracking-tight text-balance">
            Every finding points at evidence you can verify.
          </p>
          <p className="max-w-md text-muted-foreground">
            Snapshots are hash-chained as they are collected, so a report can show exactly what it was built from and that
            nothing was changed since.
          </p>
        </div>
      </section>

      <div className="flex flex-col justify-center gap-8 p-6 sm:p-12">
        <div className="flex items-center gap-2 font-semibold tracking-tight">
          <span className="grid size-8 place-items-center rounded-md bg-primary text-primary-foreground"><Activity className="size-4" /></span>
          DBForensics
        </div>

        {step === 'password' ? (
          <form onSubmit={submitPassword} className="space-y-5" noValidate={false}>
            <div>
              <h1 className="text-2xl font-semibold tracking-tight">{mode === 'login' ? 'Sign in' : 'Create an account'}</h1>
              <p className="mt-1 text-sm text-muted-foreground">
                {mode === 'login' ? 'Use the email and password of your DBForensics account.'
                  : 'A new account can do nothing until it creates or joins an organisation.'}
              </p>
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="email">Email</Label>
              <Input id="email" name="email" type="email" autoComplete="username" required maxLength={254} />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="password">Password</Label>
              <Input id="password" name="password" type="password" required minLength={12} maxLength={128}
                autoComplete={mode === 'login' ? 'current-password' : 'new-password'} aria-describedby="password-hint" />
              <p id="password-hint" className="text-xs text-muted-foreground">At least 12 characters.</p>
            </div>
            <ErrorNote error={error} title={mode === 'login' ? 'Could not sign in' : 'Could not create the account'} />
            <div className="flex flex-col gap-2">
              <Button type="submit" size="lg" disabled={busy}>
                {busy ? 'Please wait…' : mode === 'login' ? 'Sign in' : 'Create account and sign in'}
              </Button>
              <Button type="button" variant="link" onClick={() => { setMode(mode === 'login' ? 'register' : 'login'); setError(undefined); }}>
                {mode === 'login' ? 'No account yet? Create one' : 'Already registered? Sign in'}
              </Button>
            </div>
          </form>
        ) : (
          <form onSubmit={submitCode} className="space-y-5">
            <div>
              <h1 className="flex items-center gap-2 text-2xl font-semibold tracking-tight"><KeyRound aria-hidden className="size-5" /> Two-step sign-in</h1>
              <p className="mt-1 text-sm text-muted-foreground">Enter the 6-digit code from your authenticator app for {creds?.email}.</p>
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="otp">Authentication code</Label>
              <Input ref={codeRef} id="otp" name="otp" inputMode="numeric" autoComplete="one-time-code" required
                pattern="[0-9]{6}" maxLength={6} className="font-mono text-lg tracking-[0.4em]" />
            </div>
            <ErrorNote error={error} title="Code not accepted" />
            <div className="flex flex-col gap-2">
              <Button type="submit" size="lg" disabled={busy}>{busy ? 'Checking…' : 'Verify and sign in'}</Button>
              <Button type="button" variant="link" onClick={() => { setStep('password'); setCreds(undefined); setError(undefined); }}>
                Use a different account
              </Button>
            </div>
          </form>
        )}
      </div>
    </main>
  );
}

export default function LoginPage() {
  return <Suspense><LoginForm /></Suspense>;
}
