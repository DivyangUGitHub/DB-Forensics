alter table db_instances
  add column collecting boolean not null default false,
  add column last_collect_at timestamptz,
  add column last_collect_error text;

-- Append-only, hash-chained evidence. One chain per monitored instance (seq starts at 1).
create table evidence (
  id             uuid primary key default gen_random_uuid(),
  org_id         uuid not null references organisations(id),
  instance_id    uuid not null references db_instances(id),
  seq            bigint not null,
  event_type     text not null,
  observed_at    timestamptz not null,
  collected_at   timestamptz not null default now(),
  source         text not null,
  schema_version int not null,
  payload_json   text not null,      -- canonical JSON, exactly the bytes that were hashed
  payload_sha256 text not null,
  prev_hash      text not null,
  hash           text not null,
  unique (instance_id, seq)
);
create index on evidence (instance_id, observed_at);

create function evidence_append_only() returns trigger language plpgsql as $$
begin
  raise exception 'evidence is append-only';
end $$;
create trigger evidence_append_only before update or delete on evidence
  for each row execute function evidence_append_only();
create trigger evidence_no_truncate before truncate on evidence
  for each statement execute function evidence_append_only();

create table incidents (
  id           uuid primary key default gen_random_uuid(),
  org_id       uuid not null references organisations(id),
  instance_id  uuid not null references db_instances(id),
  title        text not null,
  window_start timestamptz not null,
  window_end   timestamptz not null,
  created_by   uuid not null references users(id),
  created_at   timestamptz not null default now(),
  check (window_end > window_start)
);
create index on incidents (org_id, created_at desc);
