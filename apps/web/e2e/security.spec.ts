import { expect, test } from '@playwright/test';

// Browser-facing protections, checked over HTTP the way a browser or an attacker's page would see them.

test('pages carry a strict, per-request nonce CSP and the hardening headers', async ({ request }) => {
  const a = await request.get('/login');
  const b = await request.get('/login');
  expect(a.status()).toBe(200);
  const csp = a.headers()['content-security-policy'];
  expect(csp).toMatch(/script-src 'self' 'nonce-[A-Za-z0-9+/=]+' 'strict-dynamic'/);
  expect(csp).toContain("frame-ancestors 'none'");
  expect(csp).toContain("object-src 'none'");
  expect(csp).not.toMatch(/script-src[^;]*'unsafe-inline'/);
  const nonce = (h: string) => h.match(/'nonce-([^']+)'/)![1];
  expect(nonce(csp)).not.toBe(nonce(b.headers()['content-security-policy']));
  // Every script tag in the page uses that nonce.
  const html = await a.text();
  for (const tag of html.match(/<script\b[^>]*>/g) ?? []) expect(tag).toContain(`nonce="${nonce(csp)}"`);

  const h = a.headers();
  expect(h['x-frame-options']).toBe('DENY');
  expect(h['x-content-type-options']).toBe('nosniff');
  expect(h['referrer-policy']).toBe('no-referrer');
  expect(h['cross-origin-opener-policy']).toBe('same-origin');
  expect(h['permissions-policy']).toContain('camera=()');
  expect(h['x-powered-by']).toBeUndefined();
});

test('session endpoints refuse cross-site and scripted-form requests', async ({ request, baseURL }) => {
  // No CSRF header (what a plain HTML form from another site would send).
  const noHeader = await request.post('/session/refresh', { headers: { origin: baseURL! } });
  expect(noHeader.status()).toBe(403);
  // The header, but from another origin.
  const otherOrigin = await request.post('/session/refresh', { headers: { 'x-dbf-session': '1', origin: 'https://evil.example' } });
  expect(otherOrigin.status()).toBe(403);
  // Same origin, header present, but no refresh cookie: a clean 401, nothing leaked.
  const noCookie = await request.post('/session/refresh', { headers: { 'x-dbf-session': '1', origin: baseURL! } });
  expect(noCookie.status()).toBe(401);
  expect(await noCookie.text()).not.toMatch(/eyJ|token/i);
  // Only the three actions exist.
  expect((await request.post('/session/anything', { headers: { 'x-dbf-session': '1', origin: baseURL! } })).status()).toBe(404);
});

test('the API proxy does not pass through a forged client address or reach other hosts', async ({ request }) => {
  const r = await request.get('/api/v1/organisations', { headers: { 'x-forwarded-for': '203.0.113.9' } });
  expect(r.status()).toBe(401);
  // Path traversal out of /api/v1 stays inside it.
  const t = await request.get('/api/..%2f..%2factuator/health');
  expect([400, 401, 404]).toContain(t.status());
});
