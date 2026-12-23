-- Phase 9: organisation roles, service accounts (workload credentials) and a tamper-evident security event log.

-- Users are people ('human') or service accounts ('service'). A service account has no email or password: it
-- authenticates by exchanging one of its keys for a short-lived token.
alter table users add column kind text not null default 'human' check (kind in ('human', 'service'));
alter table users add column display_name text;
alter table users add column disabled_at timestamptz;
alter table users alter column email drop not null;
alter table users alter column password_hash drop not null;
alter table users add constraint users_human_credentials
  check (kind = 'service' or (email is not null and password_hash is not null));

update users set role = 'ORGANISATION_ADMIN' where org_id is not null and role is null;
update users set role = null where org_id is null;
alter table users add constraint users_role_valid
  check (role in ('ORGANISATION_ADMIN', 'INVESTIGATOR', 'VIEWER', 'AUDITOR'));
alter table users add constraint users_role_with_org check ((org_id is null) = (role is null));
alter table users add constraint users_service_not_admin
  check (kind = 'human' or (org_id is not null and role <> 'ORGANISATION_ADMIN'));

-- Only a SHA-256 of each key is stored; the key itself is shown once, when it is created.
create table service_account_keys (
  id           uuid primary key default gen_random_uuid(),
  account_id   uuid not null references users(id),
  org_id       uuid not null references organisations(id),
  key_hash     text not null unique,
  prefix       text not null,
  created_by   uuid not null references users(id),
  created_at   timestamptz not null default now(),
  expires_at   timestamptz not null,
  revoked_at   timestamptz,
  last_used_at timestamptz
);
create index on service_account_keys (account_id);

-- One hash chain per organisation ('deployment' for events with no organisation, such as a failed login for an
-- unknown email). Same construction as the evidence chain: editing, removing or reordering a row breaks it.
create table security_events (
  id          bigserial primary key,
  chain       text not null,
  seq         bigint not null,
  org_id      uuid references organisations(id),
  at          timestamptz not null,
  kind        text not null,
  actor       text,
  subject     text,
  ip          text,
  detail_json text not null,
  prev_hash   text not null,
  hash        text not null,
  unique (chain, seq)
);
create index on security_events (org_id, id desc);
create index on security_events (kind, subject, at);
create index on security_events (kind, actor, at);

create function security_events_append_only() returns trigger language plpgsql as $$
begin
  raise exception 'security events are append-only';
end $$;
create trigger security_events_append_only before update or delete on security_events
  for each row execute function security_events_append_only();
