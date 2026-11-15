create table organisations (
  id         uuid primary key default gen_random_uuid(),
  name       text not null,
  created_at timestamptz not null default now()
);

create table users (
  id            uuid primary key default gen_random_uuid(),
  email         text not null unique,          -- stored lower-case
  password_hash text not null,                 -- Argon2id
  org_id        uuid references organisations(id),
  role          text,
  created_at    timestamptz not null default now()
);

create table db_instances (
  id                uuid primary key default gen_random_uuid(),
  org_id            uuid not null references organisations(id),
  name              text not null,
  host              text not null,
  port              int  not null check (port between 1 and 65535),
  database          text not null,
  username          text not null,
  password_enc      text not null,             -- AES-256-GCM, never returned by the API
  sslmode           text not null check (sslmode in ('disable','require','verify-ca','verify-full')),
  created_at        timestamptz not null default now(),
  last_test_at      timestamptz,
  last_test_ok      boolean,
  last_test_message text,
  unique (org_id, name)
);
create index on db_instances (org_id);
