// k6 load test for the DBForensics API, through the web app's proxy (what a browser does).
//   docker run --rm -i -e BASE_URL=http://host:port -e HOST_HEADER=dbforensics.example.com grafana/k6 run - < deploy/loadtest/api.js
// It creates its own throwaway account and organisation; run it against a test deployment, not production.
// Read-heavy traffic at a fixed arrival rate, plus a trickle of logins (Argon2 hashing is deliberately expensive).
import http from 'k6/http';
import { check } from 'k6';

const BASE = (__ENV.BASE_URL || 'http://localhost:3000').replace(/\/+$/, '');
const RATE = Number(__ENV.RATE || 50);          // read requests per second
const DURATION = __ENV.DURATION || '1m';
const HOST = __ENV.HOST_HEADER;                  // for ingress routing by host name

export const options = {
  scenarios: {
    reads: {
      executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 20, maxVUs: 200, exec: 'reads',
    },
    logins: {
      executor: 'constant-arrival-rate', rate: 1, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 2, maxVUs: 20, exec: 'login',
    },
  },
  thresholds: {
    'http_req_failed{scenario:reads}': ['rate<0.01'],
    'http_req_duration{scenario:reads}': ['p(95)<500'],
    'http_req_duration{scenario:logins}': ['p(95)<2000'],
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

function headers(token) {
  const h = { 'Content-Type': 'application/json' };
  if (HOST) h.Host = HOST;
  if (token) h.Authorization = `Bearer ${token}`;
  return { headers: h };
}

// The init code runs once per VU, so the account is made in setup() and handed to every VU through its return value.
export function setup() {
  const email = `load-${Date.now()}@example.com`;
  const password = `load-test-${Math.random().toString(36).slice(2)}-pw`;
  const creds = JSON.stringify({ email, password });
  check(http.post(`${BASE}/api/v1/auth/register`, creds, headers()), { registered: (r) => r.status === 201 });
  const token = http.post(`${BASE}/api/v1/auth/login`, creds, headers()).json('accessToken');
  check(http.post(`${BASE}/api/v1/organisations`, JSON.stringify({ name: 'load test' }), headers(token)),
    { 'organisation created': (r) => r.status === 201 });
  return { token, creds };
}

const READS = ['/api/v1/organisations', '/api/v1/instances', '/api/v1/incidents', '/api/v1/replays', '/api/v1/ai/status'];

export function reads(data) {
  const path = READS[Math.floor(Math.random() * READS.length)];
  const r = http.get(`${BASE}${path}`, Object.assign(headers(data.token), { tags: { name: path } }));
  check(r, { 'status 200': (x) => x.status === 200 });
}

export function login(data) {
  // A token lasts 15 minutes; logging in again is what a returning user does. Only this one account logs in,
  // and always with the right password, so the lockout is never triggered.
  const r = http.post(`${BASE}/api/v1/auth/login`, data.creds, headers());
  check(r, { 'login 200': (x) => x.status === 200 });
}
