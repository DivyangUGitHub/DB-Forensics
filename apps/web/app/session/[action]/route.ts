// Sign-in sessions for the browser. The API's refresh token is kept in an httpOnly, SameSite=Strict cookie scoped to /session,
// so page scripts never see it (an XSS cannot steal it) and other sites cannot use it. The short-lived access token is
// returned to the page and held in memory only. Every call must come from this origin and carry X-DBF-Session: a cross-site
// form cannot set that header, and a cross-site fetch that does is stopped by the browser's CORS preflight.
import { NextRequest, NextResponse } from 'next/server';
import { API_URL, upstreamHeaders } from '@/lib/upstream';

export const dynamic = 'force-dynamic';

const COOKIE = 'dbf_refresh';
const TOKEN = /^dbfr_[A-Za-z0-9_-]{20,200}$/;

type Tokens = { accessToken: string; expiresIn: number; refreshToken: string; refreshExpiresIn: number };

function trusted(req: NextRequest): boolean {
  if (req.headers.get('x-dbf-session') !== '1') return false;
  const origin = req.headers.get('origin');
  const host = req.headers.get('x-forwarded-host') ?? req.headers.get('host');
  if (!origin || !host) return false;
  try { return new URL(origin).host === host; } catch { return false; }
}

const secure = (req: NextRequest) =>
  req.nextUrl.protocol === 'https:' || req.headers.get('x-forwarded-proto') === 'https';

function problem(status: number, detail: string, headers?: HeadersInit) {
  return NextResponse.json({ status, detail }, { status, headers });
}

/** Sends the access token to the page and the refresh token to the cookie jar. */
function signedIn(req: NextRequest, t: Tokens) {
  const res = NextResponse.json({ accessToken: t.accessToken, expiresIn: t.expiresIn });
  res.cookies.set(COOKIE, t.refreshToken, {
    httpOnly: true, secure: secure(req), sameSite: 'strict', path: '/session', maxAge: t.refreshExpiresIn,
  });
  res.headers.set('cache-control', 'no-store');
  return res;
}

function signedOut(req: NextRequest, res: NextResponse) {
  res.cookies.set(COOKIE, '', { httpOnly: true, secure: secure(req), sameSite: 'strict', path: '/session', maxAge: 0 });
  res.headers.set('cache-control', 'no-store');
  return res;
}

async function upstream(req: NextRequest, path: string, body: unknown) {
  return fetch(`${API_URL}/api/v1/auth/${path}`, {
    method: 'POST', headers: upstreamHeaders(req), body: JSON.stringify(body), cache: 'no-store',
    signal: AbortSignal.timeout(20_000),
  });
}

/** Passes the API's error through: status, detail and Retry-After, nothing else. */
async function passError(res: Response) {
  const p = await res.json().catch(() => null) as { detail?: string } | null;
  const retry = res.headers.get('retry-after');
  return problem(res.status, p?.detail ?? res.statusText, retry ? { 'retry-after': retry } : undefined);
}

export async function POST(req: NextRequest, ctx: { params: Promise<{ action: string }> }) {
  if (!trusted(req)) return problem(403, 'request not from this site');
  const { action } = await ctx.params;
  try {
    if (action === 'login') {
      const b = await req.json().catch(() => null) as { email?: unknown; password?: unknown; otp?: unknown } | null;
      if (!b || typeof b.email !== 'string' || typeof b.password !== 'string') return problem(400, 'email and password are required');
      const body: Record<string, string> = { email: b.email, password: b.password };
      if (typeof b.otp === 'string' && b.otp) body.otp = b.otp;
      const res = await upstream(req, 'login', body);
      return res.ok ? signedIn(req, await res.json() as Tokens) : passError(res);
    }
    if (action === 'refresh') {
      const token = req.cookies.get(COOKIE)?.value;
      if (!token || !TOKEN.test(token)) return signedOut(req, problem(401, 'not signed in'));
      const res = await upstream(req, 'refresh', { refreshToken: token });
      if (res.ok) return signedIn(req, await res.json() as Tokens);
      return signedOut(req, res.status === 429 ? await passError(res) : problem(401, 'the sign-in has ended'));
    }
    if (action === 'logout') {
      const token = req.cookies.get(COOKIE)?.value;
      if (token && TOKEN.test(token)) await upstream(req, 'logout', { refreshToken: token }).catch(() => undefined);
      return signedOut(req, new NextResponse(null, { status: 204 }));
    }
  } catch {
    return problem(502, 'the API is unreachable');
  }
  return problem(404, 'unknown session action');
}
