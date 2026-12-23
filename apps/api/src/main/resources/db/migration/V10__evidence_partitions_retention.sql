-- Evidence partitioned by month of collected_at, with retention that keeps every hash chain verifiable.
--
-- Why collected_at: it is not part of the record hash, and from this migration on it is strictly increasing along seq within
-- an instance (EvidenceService writes greatest(clock_timestamp(), previous + 1 microsecond) under the per-instance lock). So
-- every month partition holds, for each instance, a contiguous run of seq, and dropping the oldest month removes a prefix of
-- each chain, never a slice from the middle.
--
-- Before a partition is dropped, the last record of each instance in it is copied into evidence_checkpoints. Verification
-- then starts from that checkpoint instead of the genesis hash. The application role cannot create or drop partitions or
-- change the retention period: it may only call the two functions below, which run as the owner. The period itself is
-- written by the afterMigrate callback, which Flyway runs as the owner from DBF_EVIDENCE_RETENTION_DAYS.

-- evidence has FORCE ROW LEVEL SECURITY (V8), which binds the owner too: without the system scope the copy below would read
-- no rows. Transaction-local, so it ends with this migration.
select set_config('dbf.org', '*', true);

-- 1. The new table. Unique keys of a partitioned table must include the partition key, so (instance_id, seq) uniqueness is
--    kept by the per-instance advisory lock in EvidenceService and checked by verification (a repeated seq is a gap).
alter table evidence rename to evidence_unpartitioned;
alter index if exists evidence_pkey rename to evidence_unpartitioned_pkey;

create table evidence (
  id             uuid not null default gen_random_uuid(),
  org_id         uuid not null references organisations(id),
  instance_id    uuid not null references db_instances(id),
  seq            bigint not null,
  event_type     text not null,
  observed_at    timestamptz not null,
  collected_at   timestamptz not null default clock_timestamp(),
  source         text not null,
  schema_version int not null,
  payload_json   text not null,
  payload_sha256 text not null,
  prev_hash      text not null,
  hash           text not null,
  primary key (id, collected_at)
) partition by range (collected_at);
create index evidence_instance_seq on evidence (instance_id, seq);
create index evidence_instance_observed on evidence (instance_id, observed_at);

-- 2. Retention settings (one row) and checkpoints.
create table evidence_policy (
  id             boolean primary key default true check (id),
  retention_days int not null default 0 check (retention_days >= 0),   -- 0 keeps everything
  updated_at     timestamptz not null default now()
);
insert into evidence_policy default values;

create table evidence_checkpoints (
  id            bigserial primary key,
  org_id        uuid not null references organisations(id),
  instance_id   uuid not null references db_instances(id),
  seq           bigint not null,          -- last removed record
  hash          text not null,            -- its hash: the prev_hash of record seq + 1
  removed       bigint not null,          -- records of this instance removed with the partition
  partition     text not null,
  created_at    timestamptz not null default now()
);
create index on evidence_checkpoints (instance_id, seq desc);

create function evidence_checkpoints_append_only() returns trigger language plpgsql as $$
begin
  raise exception 'evidence checkpoints are append-only';
end $$;
create trigger evidence_checkpoints_append_only before update or delete on evidence_checkpoints
  for each row execute function evidence_checkpoints_append_only();
create trigger evidence_checkpoints_no_truncate before truncate on evidence_checkpoints
  for each statement execute function evidence_checkpoints_append_only();

-- 3. Creates the month partitions from `from_month` up to `months_ahead` months after the current one. Idempotent.
create function evidence_ensure_partitions(from_month timestamptz default now(), months_ahead int default 2)
returns int language plpgsql security definer set search_path = public, pg_temp as $$
declare
  m timestamptz := date_trunc('month', from_month, 'UTC');
  last_month timestamptz := date_trunc('month', now(), 'UTC') + make_interval(months => least(greatest(months_ahead, 0), 24));
  name text;
  made int := 0;
begin
  perform pg_advisory_xact_lock(hashtext('dbf.evidence.partitions'));
  while m <= last_month loop
    name := 'evidence_y' || to_char(m at time zone 'UTC', 'YYYY') || 'm' || to_char(m at time zone 'UTC', 'MM');
    if to_regclass(name) is null then
      execute format('create table %I partition of evidence for values from (%L) to (%L)',
                     name, m, m + interval '1 month');
      made := made + 1;
    end if;
    m := m + interval '1 month';
  end loop;
  return made;
end $$;

-- 4. Drops whole months older than the retention period, checkpointing each instance first. A month that overlaps an
--    incident window (with a day of margin, since collected_at trails observed_at) is held, so an incident keeps its evidence.
create function evidence_apply_retention()
returns table (org_id uuid, instance_id uuid, seq bigint, hash text, removed bigint, partition text)
language plpgsql security definer set search_path = public, pg_temp set dbf.org = '*' as $$
declare
  days int;
  cutoff timestamptz;
  p record;
begin
  perform pg_advisory_xact_lock(hashtext('dbf.evidence.partitions'));
  select retention_days into days from evidence_policy;
  if coalesce(days, 0) = 0 then return; end if;
  cutoff := now() - make_interval(days => days);
  for p in
    select c.relname as name,
           (substr(c.relname, 11, 4) || '-' || substr(c.relname, 16, 2) || '-01 00:00:00+00')::timestamptz as lo
    from pg_inherits i join pg_class c on c.oid = i.inhrelid
    where i.inhparent = 'evidence'::regclass and c.relname ~ '^evidence_y[0-9]{4}m[0-9]{2}$'
    order by c.relname
  loop
    exit when p.lo + interval '1 month' > cutoff;           -- partitions are in time order; the rest are newer
    if exists (select 1 from incidents i
               where i.window_start < p.lo + interval '1 month' + interval '1 day'
                 and i.window_end > p.lo - interval '1 day') then
      exit;                                                  -- held; newer months must wait too, or chains would gap
    end if;
    return query execute format(
      'insert into evidence_checkpoints (org_id, instance_id, seq, hash, removed, partition)
       select distinct on (e.instance_id) e.org_id, e.instance_id, e.seq, e.hash,
              count(*) over (partition by e.instance_id), %L
       from %I e order by e.instance_id, e.seq desc
       returning org_id, instance_id, seq, hash, removed, partition', p.name, p.name);
    execute format('drop table %I', p.name);
  end loop;
end $$;

-- 5. Move existing rows. collected_at is rewritten to be strictly increasing along seq (it is not hashed); a gap-free order
--    is what lets retention cut chains cleanly.
select evidence_ensure_partitions(coalesce((select min(collected_at) from evidence_unpartitioned), now()), 2);
insert into evidence (id, org_id, instance_id, seq, event_type, observed_at, collected_at, source, schema_version,
                      payload_json, payload_sha256, prev_hash, hash)
select id, org_id, instance_id, seq, event_type, observed_at,
       max(collected_at) over w + (row_number() over w - 1) * interval '1 microsecond',
       source, schema_version, payload_json, payload_sha256, prev_hash, hash
from evidence_unpartitioned
window w as (partition by instance_id order by seq);
-- The running maximum plus a microsecond per row can push a late row past the partitions made above.
select evidence_ensure_partitions(coalesce((select min(collected_at) from evidence), now()), 2);
drop table evidence_unpartitioned;

-- 6. Same protections as before: append-only, tenant isolation, and only select/insert for the application.
create trigger evidence_append_only before update or delete on evidence
  for each row execute function evidence_append_only();
create trigger evidence_no_truncate before truncate on evidence
  for each statement execute function evidence_append_only();

alter table evidence enable row level security;
alter table evidence force row level security;
create policy tenant_isolation on evidence using (dbf_visible(org_id)) with check (dbf_visible(org_id));
alter table evidence_checkpoints enable row level security;
alter table evidence_checkpoints force row level security;
create policy tenant_isolation on evidence_checkpoints using (dbf_visible(org_id)) with check (dbf_visible(org_id));

revoke all on function evidence_ensure_partitions(timestamptz, int) from public;
revoke all on function evidence_apply_retention() from public;
do $$
begin
  if exists (select 1 from pg_roles where rolname = 'dbf_app') then
    execute 'grant select, insert on evidence to dbf_app';
    execute 'grant select on evidence_checkpoints, evidence_policy to dbf_app';
    execute 'grant execute on function evidence_ensure_partitions(timestamptz, int) to dbf_app';
    execute 'grant execute on function evidence_apply_retention() to dbf_app';
  end if;
end $$;
