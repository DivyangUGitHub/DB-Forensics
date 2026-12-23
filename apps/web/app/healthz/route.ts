// Liveness for the web container. It does not call the API, so an API outage does not restart the web pods.
export const dynamic = 'force-dynamic';
export function GET() {
  return new Response('ok', { headers: { 'content-type': 'text/plain' } });
}
