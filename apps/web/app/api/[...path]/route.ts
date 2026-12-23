// Same-origin proxy to the API: no CORS, and the bearer token never leaves the browser/web origin.
// API_URL is read at request time, so one image works in Docker Compose and in Kubernetes.
import type { NextRequest } from 'next/server';
import { API_URL, clientAddress } from '@/lib/upstream';

export const dynamic = 'force-dynamic';

// Only what the API needs is forwarded; cookies and other browser headers stay here.
const FORWARD = ['authorization', 'content-type', 'accept'];

async function proxy(req: NextRequest, ctx: { params: Promise<{ path: string[] }> }) {
  const { path } = await ctx.params;
  if (path.some((p) => p === '..' || p === '.')) return new Response(null, { status: 400 });
  const target = `${API_URL}/api/${path.map(encodeURIComponent).join('/')}${req.nextUrl.search}`;
  const headers = new Headers();
  for (const h of FORWARD) {
    const v = req.headers.get(h);
    if (v) headers.set(h, v);
  }
  const ip = clientAddress(req);
  if (ip) headers.set('x-forwarded-for', ip);
  const hasBody = req.method !== 'GET' && req.method !== 'HEAD';
  let res: Response;
  try {
    res = await fetch(target, {
      method: req.method,
      headers,
      body: hasBody ? await req.arrayBuffer() : undefined,
      redirect: 'manual',
      cache: 'no-store',
      signal: AbortSignal.timeout(60_000),
    });
  } catch {
    return Response.json({ title: 'Bad Gateway', status: 502, detail: 'the API is unreachable' }, { status: 502 });
  }
  const out = new Headers();
  for (const h of ['content-type', 'retry-after']) {
    const v = res.headers.get(h);
    if (v) out.set(h, v);
  }
  return new Response(res.status === 204 ? null : res.body, { status: res.status, headers: out });
}

export { proxy as GET, proxy as POST, proxy as PUT, proxy as DELETE, proxy as PATCH };
