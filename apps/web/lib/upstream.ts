// Server-only helpers shared by the API proxy and the session routes.
import type { NextRequest } from 'next/server';

export const API_URL = (process.env.API_URL ?? 'http://localhost:8080').replace(/\/+$/, '');

// The API's per-IP rate limits need the visitor's address, not this container's. Next fills X-Forwarded-For from the socket
// only when the request has none; each proxy in front of the web app (an ingress) appends the address it saw. So the entry
// PROXY_HOPS from the right is the one written by the outermost proxy we trust. Everything left of it is client-supplied and
// dropped. With the web app exposed directly, a client that sends its own header picks its own entry: put a proxy in front.
const PROXY_HOPS = Math.max(1, Number.parseInt(process.env.TRUSTED_PROXY_HOPS ?? '1', 10) || 1);
const IP = /^[0-9a-fA-F.:]{2,45}$/;

export function clientAddress(req: NextRequest): string | null {
  const hops = (req.headers.get('x-forwarded-for') ?? '').split(',').map((s) => s.trim()).filter(Boolean);
  const ip = hops[hops.length - PROXY_HOPS];
  return ip && IP.test(ip) ? ip : null;
}

/** Headers for a call to the API on behalf of this request: JSON, plus the client address. */
export function upstreamHeaders(req: NextRequest, extra: Record<string, string> = {}): Headers {
  const h = new Headers({ 'content-type': 'application/json', accept: 'application/json', ...extra });
  const ip = clientAddress(req);
  if (ip) h.set('x-forwarded-for', ip);
  return h;
}
