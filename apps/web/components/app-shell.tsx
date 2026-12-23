'use client';
import { createContext, useContext, useEffect, useState } from 'react';
import type { FormEvent, ReactNode } from 'react';
import Link from 'next/link';
import { usePathname, useRouter } from 'next/navigation';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Activity, Database, FlaskConical, LayoutDashboard, LogOut, Menu, ShieldCheck, Siren, UserCog } from 'lucide-react';
import { ErrorNote, LoadingBlock } from '@/components/common';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle, SheetTrigger } from '@/components/ui/sheet';
import { roleLabel } from '@/lib/format';
import { useSession } from '@/lib/session';
import type { Org, Role } from '@/lib/types';
import { cn } from '@/lib/utils';

type OrgCtx = { org: Org; role: Role; canWrite: boolean; isAdmin: boolean; canAudit: boolean };
const Ctx = createContext<OrgCtx | null>(null);

/** The caller's organisation and what their role allows. The API enforces the same rules; this only hides dead controls. */
export function useOrg(): OrgCtx {
  const c = useContext(Ctx);
  if (!c) throw new Error('useOrg outside AppShell');
  return c;
}

const NAV: { href: string; label: string; icon: typeof Activity; show?: (c: OrgCtx) => boolean }[] = [
  { href: '/', label: 'Overview', icon: LayoutDashboard },
  { href: '/instances', label: 'Instances', icon: Database },
  { href: '/incidents', label: 'Incidents', icon: Siren },
  { href: '/replays', label: 'Replays', icon: FlaskConical },
  { href: '/security', label: 'Security', icon: ShieldCheck, show: (c) => c.isAdmin || c.canAudit },
  { href: '/account', label: 'Account', icon: UserCog },
];

function Brand() {
  return (
    <Link href="/" className="flex items-center gap-2 rounded-md px-2 py-1 font-semibold tracking-tight">
      <span aria-hidden className="grid size-7 place-items-center rounded-md bg-primary text-primary-foreground">
        <Activity className="size-4" />
      </span>
      DBForensics
    </Link>
  );
}

function Nav({ ctx, onNavigate }: { ctx: OrgCtx; onNavigate?: () => void }) {
  const path = usePathname();
  return (
    <nav aria-label="Main">
      <ul className="space-y-0.5">
        {NAV.filter((n) => !n.show || n.show(ctx)).map((n) => {
          const active = n.href === '/' ? path === '/' : path.startsWith(n.href);
          return (
            <li key={n.href}>
              <Link href={n.href} onClick={onNavigate} aria-current={active ? 'page' : undefined}
                className={cn('flex items-center gap-2.5 rounded-md px-2.5 py-2 text-sm transition-colors',
                  active ? 'bg-sidebar-accent font-medium text-sidebar-accent-foreground'
                    : 'text-sidebar-foreground hover:bg-sidebar-accent/60')}>
                <n.icon aria-hidden className="size-4 shrink-0" />
                {n.label}
              </Link>
            </li>
          );
        })}
      </ul>
    </nav>
  );
}

function OrgFooter({ ctx }: { ctx: OrgCtx }) {
  const { logout } = useSession();
  const router = useRouter();
  const qc = useQueryClient();
  return (
    <div className="space-y-2 border-t pt-3">
      <div className="px-2 text-sm">
        <p className="truncate font-medium">{ctx.org.name}</p>
        <p className="text-muted-foreground">{roleLabel[ctx.role]}</p>
      </div>
      <Button variant="ghost" className="w-full justify-start" onClick={async () => {
        await logout(); qc.clear(); router.replace('/login');
      }}>
        <LogOut aria-hidden /> Sign out
      </Button>
    </div>
  );
}

function CreateOrganisation() {
  const { api } = useSession();
  const qc = useQueryClient();
  const create = useMutation({
    mutationFn: (name: string) => api('/organisations', { method: 'POST', body: JSON.stringify({ name }) }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['orgs'] }),
  });
  const submit = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    create.mutate(String(new FormData(e.currentTarget).get('name')));
  };
  return (
    <main id="main" className="mx-auto grid min-h-dvh max-w-md content-center gap-6 p-6">
      <Brand />
      <div>
        <h1 className="text-2xl font-semibold tracking-tight">Create your organisation</h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Your account is not part of an organisation yet. Create one and you become its administrator, or ask an administrator
          to add this account.
        </p>
      </div>
      <form onSubmit={submit} className="space-y-3">
        <div className="space-y-1.5">
          <Label htmlFor="org-name">Organisation name</Label>
          <Input id="org-name" name="name" required maxLength={100} autoComplete="organization" />
        </div>
        <ErrorNote error={create.error} title="Could not create the organisation" />
        <Button type="submit" disabled={create.isPending}>{create.isPending ? 'Creating…' : 'Create organisation'}</Button>
      </form>
    </main>
  );
}

export function AppShell({ children }: { children: ReactNode }) {
  const { status, api } = useSession();
  const router = useRouter();
  const path = usePathname();
  const [menu, setMenu] = useState(false);
  const orgs = useQuery({ queryKey: ['orgs'], queryFn: () => api<Org[]>('/organisations'), enabled: status === 'signed-in' });

  useEffect(() => {
    if (status === 'signed-out') router.replace(`/login?next=${encodeURIComponent(path)}`);
  }, [status, router, path]);

  if (status !== 'signed-in' || orgs.isPending) {
    return <div className="mx-auto max-w-md p-10"><LoadingBlock label="Signing in" /></div>;
  }
  if (orgs.error) return <div className="mx-auto max-w-md p-10"><ErrorNote error={orgs.error} /></div>;
  if (!orgs.data.length) return <CreateOrganisation />;

  const org = orgs.data[0];
  const ctx: OrgCtx = {
    org, role: org.role,
    isAdmin: org.role === 'ORGANISATION_ADMIN',
    canWrite: org.role === 'ORGANISATION_ADMIN' || org.role === 'INVESTIGATOR',
    canAudit: org.role === 'AUDITOR',
  };

  return (
    <Ctx.Provider value={ctx}>
      <a href="#main" className="sr-only z-50 rounded-md bg-primary px-3 py-2 text-primary-foreground focus:not-sr-only focus:fixed focus:top-2 focus:left-2">
        Skip to content
      </a>
      <div className="flex min-h-dvh">
        <aside className="sticky top-0 hidden h-dvh w-60 shrink-0 flex-col gap-5 border-r bg-sidebar p-3 md:flex">
          <Brand />
          <div className="flex-1"><Nav ctx={ctx} /></div>
          <OrgFooter ctx={ctx} />
        </aside>
        <div className="flex min-w-0 flex-1 flex-col">
          <div className="sticky top-0 z-30 flex items-center justify-between border-b bg-background/95 px-3 py-2 backdrop-blur md:hidden">
            <Brand />
            <Sheet open={menu} onOpenChange={setMenu}>
              <SheetTrigger asChild>
                <Button variant="ghost" size="icon" aria-label="Open navigation"><Menu aria-hidden /></Button>
              </SheetTrigger>
              <SheetContent side="left" className="flex w-72 flex-col gap-5 bg-sidebar p-3">
                <SheetHeader className="p-0">
                  <SheetTitle>Navigation</SheetTitle>
                  <SheetDescription className="sr-only">Pages of DBForensics</SheetDescription>
                </SheetHeader>
                <div className="flex-1"><Nav ctx={ctx} onNavigate={() => setMenu(false)} /></div>
                <OrgFooter ctx={ctx} />
              </SheetContent>
            </Sheet>
          </div>
          <main id="main" tabIndex={-1} className="mx-auto w-full max-w-6xl flex-1 space-y-8 px-4 py-6 sm:px-6 lg:px-8">
            {children}
          </main>
        </div>
      </div>
    </Ctx.Provider>
  );
}
