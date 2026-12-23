'use client';
import { useCallback, useEffect, useState } from 'react';
import type { FormEvent } from 'react';

type Member = { id: string; email: string; role: string; createdAt: string };
type SaKey = { id: string; prefix: string; createdAt: string; expiresAt: string; revokedAt: string | null; lastUsedAt: string | null };
type ServiceAccount = { id: string; name: string; role: string; createdAt: string; disabledAt: string | null; keys: SaKey[] };
type Status = {
  policyEngine: string; encryptionKeyId: string; credentialsOnOlderKeys: number; previousJwtSecretAccepted: boolean;
  metadataDbTlsRequired: boolean; loginLockout: { failures: number; windowMinutes: number };
};
type SecEvent = { seq: number; at: string; kind: string; actor: string | null; subject: string | null; ip: string | null; detailJson: string };
type ChainCheck = { ok: boolean; checked: number; brokenAtSeq: number | null; problem: string | null };
type Issued = { keyId: string; key: string; expiresAt: string; notice: string };

export type Api = <T>(path: string, init?: RequestInit) => Promise<T>;

const ROLES = ['ORGANISATION_ADMIN', 'INVESTIGATOR', 'VIEWER', 'AUDITOR'] as const;
const SERVICE_ROLES = ['INVESTIGATOR', 'VIEWER', 'AUDITOR'] as const;
const when = (s: string | null) => (s ? new Date(s).toLocaleString() : '');

/** Members, service accounts and the security log. Administrators manage; auditors read. The API enforces both. */
export default function SecurityPanel({ api, guard, canManage }: {
  api: Api; guard: (fn: () => Promise<void>) => Promise<void>; canManage: boolean;
}) {
  const [status, setStatus] = useState<Status>();
  const [members, setMembers] = useState<Member[]>([]);
  const [accounts, setAccounts] = useState<ServiceAccount[]>([]);
  const [events, setEvents] = useState<SecEvent[]>();
  const [check, setCheck] = useState<ChainCheck>();
  const [issued, setIssued] = useState<{ account: string } & Issued>();

  const refresh = useCallback(() => guard(async () => {
    setStatus(await api<Status>('/security/status'));
    setMembers(await api<Member[]>('/organisations/members'));
    setAccounts(await api<ServiceAccount[]>('/service-accounts'));
  }), [api, guard]);

  useEffect(() => { refresh(); }, [refresh]);

  const send = (path: string, method: string, body?: unknown) =>
    api(path, { method, ...(body === undefined ? {} : { body: JSON.stringify(body) }) });

  const addMember = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = e.currentTarget;
    const f = Object.fromEntries(new FormData(form)) as Record<string, string>;
    guard(async () => { await send('/organisations/members', 'POST', f); form.reset(); await refresh(); });
  };
  const changeRole = (m: Member, role: string) => guard(async () => {
    await send(`/organisations/members/${m.id}/role`, 'PUT', { role });
    await refresh();
  });
  const removeMember = (m: Member) => guard(async () => {
    await send(`/organisations/members/${m.id}`, 'DELETE');
    await refresh();
  });

  const createAccount = (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const form = e.currentTarget;
    const f = Object.fromEntries(new FormData(form)) as Record<string, string>;
    guard(async () => {
      const r = await send('/service-accounts', 'POST', { name: f.name, role: f.role, ttlDays: Number(f.ttlDays) }) as Issued;
      setIssued({ account: f.name, ...r });
      form.reset();
      await refresh();
    });
  };
  const newKey = (a: ServiceAccount) => guard(async () => {
    setIssued({ account: a.name, ...(await send(`/service-accounts/${a.id}/keys`, 'POST', {}) as Issued) });
    await refresh();
  });
  const revokeKey = (a: ServiceAccount, k: SaKey) => guard(async () => {
    await send(`/service-accounts/${a.id}/keys/${k.id}`, 'DELETE');
    await refresh();
  });
  const disable = (a: ServiceAccount) => guard(async () => {
    await send(`/service-accounts/${a.id}`, 'DELETE');
    await refresh();
  });

  const loadEvents = () => guard(async () => setEvents(await api<SecEvent[]>('/security/events?limit=200')));
  const verify = () => guard(async () => setCheck(await api<ChainCheck>('/security/events/verify')));

  return (
    <section aria-labelledby="security-heading">
      <h2 id="security-heading">Security</h2>
      {!canManage && <p><small>Auditor view: read-only.</small></p>}
      {status && (
        <p>
          Policy engine: <strong>{status.policyEngine}</strong>. Credential encryption key: <code>{status.encryptionKeyId}</code>
          {status.credentialsOnOlderKeys > 0
            ? <>, <strong>{status.credentialsOnOlderKeys} stored credential(s) still on an older key</strong> (restart the API to re-encrypt).</>
            : ', every stored credential is on it.'}{' '}
          Login lockout after {status.loginLockout.failures} failures for {status.loginLockout.windowMinutes} minutes.
          {status.previousJwtSecretAccepted && ' A previous token-signing secret is still accepted (rotation in progress).'}
        </p>
      )}

      <h3>Members</h3>
      <table cellPadding={6}>
        <thead><tr><th align="left">Email</th><th align="left">Role</th><th align="left">Since</th>{canManage && <th />}</tr></thead>
        <tbody>
          {members.map((m) => (
            <tr key={m.id}>
              <td>{m.email}</td>
              <td>
                {canManage ? (
                  <select aria-label={`Role for ${m.email}`} value={m.role} onChange={(e) => changeRole(m, e.target.value)}>
                    {ROLES.map((r) => <option key={r}>{r}</option>)}
                  </select>
                ) : m.role}
              </td>
              <td>{when(m.createdAt)}</td>
              {canManage && <td><button onClick={() => removeMember(m)}>Remove {m.email}</button></td>}
            </tr>
          ))}
        </tbody>
      </table>
      {canManage && (
        <form onSubmit={addMember}>
          <p>
            <label>Email of a registered person <input name="email" type="email" required maxLength={254} /></label>{' '}
            <label>Role{' '}
              <select name="role" defaultValue="VIEWER">{ROLES.map((r) => <option key={r}>{r}</option>)}</select>
            </label>{' '}
            <button type="submit">Add member</button>
          </p>
          <p><small>
            VIEWER reads everything except security; INVESTIGATOR also collects evidence, opens incidents, runs replays and AI
            investigations; AUDITOR reads, including members and this log; ORGANISATION_ADMIN does everything.
          </small></p>
        </form>
      )}

      <h3>Service accounts</h3>
      <p><small>
        For pipelines and other workloads. A key is exchanged at <code>POST /api/v1/auth/token</code> for a 15-minute access token.
        Service accounts are never administrators and cannot approve AI-suggested SQL.
      </small></p>
      {issued && (
        <div role="status" style={{ border: '2px solid #8a5a00', padding: 8 }}>
          <p><strong>New key for {issued.account}. {issued.notice}</strong></p>
          <p><code style={{ userSelect: 'all', wordBreak: 'break-all' }}>{issued.key}</code></p>
          <p>Expires {when(issued.expiresAt)}. <button onClick={() => setIssued(undefined)}>I have stored it</button></p>
        </div>
      )}
      {accounts.length === 0 ? <p>No service accounts.</p> : (
        <table cellPadding={6}>
          <thead><tr><th align="left">Name</th><th align="left">Role</th><th align="left">Keys</th>{canManage && <th />}</tr></thead>
          <tbody>
            {accounts.map((a) => (
              <tr key={a.id}>
                <td>{a.name}{a.disabledAt ? ` (disabled ${when(a.disabledAt)})` : ''}</td>
                <td>{a.role}</td>
                <td>
                  {a.keys.length === 0 ? 'none' : a.keys.map((k) => (
                    <div key={k.id}>
                      <code>{k.prefix}…</code>{' '}
                      {k.revokedAt ? `revoked ${when(k.revokedAt)}` : `expires ${when(k.expiresAt)}`}
                      {k.lastUsedAt ? `, last used ${when(k.lastUsedAt)}` : ', never used'}
                      {canManage && !k.revokedAt && !a.disabledAt && <> <button onClick={() => revokeKey(a, k)}>Revoke {k.prefix}…</button></>}
                    </div>
                  ))}
                </td>
                {canManage && (
                  <td>
                    {!a.disabledAt && <><button onClick={() => newKey(a)}>New key for {a.name}</button>{' '}
                      <button onClick={() => disable(a)}>Disable {a.name}</button></>}
                  </td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {canManage && (
        <form onSubmit={createAccount}>
          <p>
            <label>Name <input name="name" required maxLength={100} pattern="[A-Za-z0-9 ._\-]+" /></label>{' '}
            <label>Role{' '}
              <select name="role" defaultValue="VIEWER">{SERVICE_ROLES.map((r) => <option key={r}>{r}</option>)}</select>
            </label>{' '}
            <label>Key lifetime (days) <input name="ttlDays" type="number" min={1} max={365} defaultValue={90} style={{ width: 70 }} /></label>{' '}
            <button type="submit">Create service account</button>
          </p>
        </form>
      )}

      <h3>Security log</h3>
      <p>
        <button onClick={loadEvents}>Show recent events</button>{' '}
        <button onClick={verify}>Verify log integrity</button>
      </p>
      {check && (
        <p role="status">
          {check.ok
            ? `Intact: ${check.checked} events, every hash recomputes.`
            : `BROKEN at event ${check.brokenAtSeq}: ${check.problem}. The log was changed outside the application.`}
        </p>
      )}
      {events && (events.length === 0 ? <p>No events yet.</p> : (
        <table cellPadding={4}>
          <thead><tr><th align="left">#</th><th align="left">Time</th><th align="left">Event</th><th align="left">Actor</th><th align="left">Subject</th><th align="left">IP</th><th align="left">Detail</th></tr></thead>
          <tbody>
            {events.map((e) => (
              <tr key={e.seq}>
                <td>{e.seq}</td><td>{when(e.at)}</td><td>{e.kind}</td><td>{e.actor ?? ''}</td><td>{e.subject ?? ''}</td>
                <td>{e.ip ?? ''}</td><td><code>{e.detailJson}</code></td>
              </tr>
            ))}
          </tbody>
        </table>
      ))}
    </section>
  );
}
