// Same-origin proxy to the API: no CORS, and the bearer token never leaves the browser/web origin.
// API_URL is read at request time, so one image works in Docker Compose and in Kubernetes.
import type { NextRequest } from 'next/server';

export const dynamic = 'force-dynamic';

const API_URL = (process.env.API_URL ?? 'http://localhost:8080').replace(/\/+$/, '');
// Only what the API needs is forwarded; cookies and other browser headers stay here.
const FORWARD = ['authorization', 'content-type', 'accept'];
// The API's per-IP rate limits need the visitor's address, not this container's. Next fills X-Forwarded-For from the socket
// only when the request has none; each proxy in front of the web app (an ingress) appends the address it saw. So the entry
// PROXY_HOPS from the right is the one written by the outermost proxy we trust. Everything left of it is client-supplied and
// dropped. With the web app exposed directly, a client that sends its own header picks its own entry: put a proxy in front.
const PROXY_HOPS = Math.max(1, Number.parseInt(process.env.TRUSTED_PROXY_HOPS ?? '1', 10) || 1);
const IP = /^[0-9a-fA-F.:]{2,45}$/;

function clientAddress(req: NextRequest): string | null {
  const hops = (req.headers.get('x-forwarded-for') ?? '').split(',').map((s) => s.trim()).filter(Boolean);
  const ip = hops[hops.length - PROXY_HOPS];
  return ip && IP.test(ip) ? ip : null;
}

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
