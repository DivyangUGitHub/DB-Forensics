-- AI investigations. The model's validated output is stored; the model never had credentials or a write path.
create table ai_investigations (
  id            uuid primary key default gen_random_uuid(),
  org_id        uuid not null references organisations(id),
  incident_id   uuid not null references incidents(id),
  provider      text not null,
  model         text not null,
  status        text not null check (status in ('queued', 'running', 'done', 'failed')),
  created_by    uuid not null references users(id),
  created_at    timestamptz not null default now(),
  finished_at   timestamptz,
  input_tokens  bigint not null default 0,
  output_tokens bigint not null default 0,
  tool_calls    int not null default 0,
  refused_calls int not null default 0,
  output_json   text,
  error         text
);
create index on ai_investigations (org_id, incident_id, created_at desc);

-- Every model turn, tool call, refusal and validation decision, in order. Append-only.
create table ai_audit (
  id               bigserial primary key,
  investigation_id uuid not null references ai_investigations(id),
  org_id           uuid not null references organisations(id),
  at               timestamptz not null default now(),
  kind             text not null,
  detail_json      text not null
);
create index on ai_audit (investigation_id, id);

-- A person's decision on one suggested SQL statement. Recording "approved" runs nothing: the reviewer runs it themselves.
create table ai_sql_decisions (
  id               uuid primary key default gen_random_uuid(),
  investigation_id uuid not null references ai_investigations(id),
  org_id           uuid not null references organisations(id),
  sql_index        int not null,
  decision         text not null check (decision in ('approved', 'rejected')),
  note             text,
  decided_by       uuid not null references users(id),
  decided_at       timestamptz not null default now(),
  unique (investigation_id, sql_index)
);

create function ai_append_only() returns trigger language plpgsql as $$
begin
  raise exception 'AI audit records are append-only';
end $$;
create trigger ai_audit_append_only before update or delete on ai_audit
  for each row execute function ai_append_only();
create trigger ai_sql_decisions_append_only before update or delete on ai_sql_decisions
  for each row execute function ai_append_only();
