'use client';
// The browser side of a sign-in. The access token lives in memory only; the refresh token is in an httpOnly cookie the
// page cannot read (app/session/[action]/route.ts). A reload or a new tab gets a fresh access token from that cookie.
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';

export class ApiError extends Error {
  constructor(public status: number, message: string, public retryAfter?: number) { super(message); }
}

type Status = 'loading' | 'signed-out' | 'signed-in';
type Grant = { accessToken: string; expiresIn: number };
type Api = <T>(path: string, init?: RequestInit) => Promise<T>;
type Session = {
  status: Status;
  api: Api;
  /** Returns 'mfa' when the password was right and a code is needed. */
  login: (email: string, password: string, otp?: string) => Promise<'ok' | 'mfa'>;
  logout: () => Promise<void>;
};

const Ctx = createContext<Session | null>(null);

async function problem(r: Response): Promise<ApiError> {
  const p = await r.json().catch(() => null) as { detail?: string } | null;
  const retry = Number(r.headers.get('retry-after'));
  return new ApiError(r.status, p?.detail ?? `${r.status} ${r.statusText}`, Number.isFinite(retry) && retry > 0 ? retry : undefined);
}

function session(action: string, body?: unknown) {
  return fetch(`/session/${action}`, {
    method: 'POST', credentials: 'same-origin', cache: 'no-store',
    headers: { 'content-type': 'application/json', 'x-dbf-session': '1' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
}

/**
 * Refresh tokens rotate on every use and a reused one ends the sign-in, so two tabs must never refresh at once with the
 * same cookie. The Web Locks API serialises them across tabs; the second tab then sends the cookie the first one received.
 */
async function exclusive<T>(fn: () => Promise<T>): Promise<T> {
  const locks = typeof navigator !== 'undefined' ? navigator.locks : undefined;
  return locks ? locks.request('dbf-session-refresh', fn) : fn();
}

export function SessionProvider({ children }: { children: ReactNode }) {
  const [status, setStatus] = useState<Status>('loading');
  const token = useRef<string | null>(null);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const inflight = useRef<Promise<boolean> | null>(null);

  const accept = useCallback((g: Grant) => {
    token.current = g.accessToken;
    setStatus('signed-in');
    if (timer.current) clearTimeout(timer.current);
    // Renew a minute before the 15-minute access token expires.
    timer.current = setTimeout(() => { void refresh(); }, Math.max(30, g.expiresIn - 60) * 1000);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const end = useCallback(() => {
    token.current = null;
    if (timer.current) clearTimeout(timer.current);
    setStatus('signed-out');
  }, []);

  const refresh = useCallback((): Promise<boolean> => {
    inflight.current ??= exclusive(async () => {
      const r = await session('refresh');
      if (!r.ok) { end(); return false; }
      accept(await r.json() as Grant);
      return true;
    }).catch(() => { end(); return false; }).finally(() => { inflight.current = null; });
    return inflight.current;
  }, [accept, end]);

  useEffect(() => {
    void refresh();
    return () => { if (timer.current) clearTimeout(timer.current); };
  }, [refresh]);

  const api = useCallback(async function call<T>(path: string, init: RequestInit = {}, retried = false): Promise<T> {
    const headers = new Headers(init.headers);
    if (init.body !== undefined && !headers.has('content-type')) headers.set('content-type', 'application/json');
    if (token.current) headers.set('authorization', `Bearer ${token.current}`);
    const r = await fetch(`/api/v1${path}`, { ...init, headers, cache: 'no-store' });
    if (r.status === 401 && !retried && await refresh()) return call<T>(path, init, true);
    if (!r.ok) throw await problem(r);
    const text = await r.text();
    return (text ? JSON.parse(text) : undefined) as T;
  }, [refresh]) as Api;

  const login = useCallback(async (email: string, password: string, otp?: string) => {
    const r = await session('login', { email, password, ...(otp ? { otp } : {}) });
    if (r.ok) { accept(await r.json() as Grant); return 'ok' as const; }
    const e = await problem(r);
    if (r.status === 401 && e.message === 'mfa_required') return 'mfa' as const;
    throw e;
  }, [accept]);

  const logout = useCallback(async () => {
    await session('logout').catch(() => undefined);
    end();
  }, [end]);

  const value = useMemo(() => ({ status, api, login, logout }), [status, api, login, logout]);
  return <Ctx.Provider value={value}>{children}</Ctx.Provider>;
}

export function useSession(): Session {
  const s = useContext(Ctx);
  if (!s) throw new Error('useSession outside SessionProvider');
  return s;
}

export const useApi = () => useSession().api;
