-- Defence in depth for tenant isolation and tamper resistance.
--
-- 1. A restricted role, dbf_app. The application switches every connection to it (ScopedDataSource). It is not the table
--    owner, so it cannot alter or drop tables, disable triggers or turn row-level security off. On the append-only tables
--    (evidence, reports, security_events, ai_audit) it may only read and insert.
-- 2. Row-level security on every table that carries org_id: a row is visible and writable only when the connection's
--    dbf.org setting is that organisation, or '*' for system jobs that pick the organisation themselves.
--
-- If the migrating user may not create roles, the role steps are skipped with a notice. The application then refuses to
-- start while DBF_REQUIRE_RLS is on (the default). New tables need explicit grants in their own migration: there are no
-- default privileges, so a new table is closed to the application until a migration opens it.

do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'dbf_app') then
    begin
      create role dbf_app nologin nosuperuser nocreatedb nocreaterole noreplication nobypassrls;
    exception when insufficient_privilege then
      raise notice 'cannot create role dbf_app (needs CREATEROLE); row-level security falls back to the owner role';
    end;
  end if;
  if exists (select 1 from pg_roles where rolname = 'dbf_app') then
    begin
      execute format('grant dbf_app to %I', current_user);
    exception when insufficient_privilege or invalid_grant_operation then
      raise notice 'cannot grant dbf_app to %', current_user;
    end;
    execute 'grant usage on schema public to dbf_app';
    execute 'grant select, insert, update, delete on organisations, users, db_instances, incidents, replays, '
         || 'ai_investigations, ai_sql_decisions, service_account_keys to dbf_app';
    execute 'grant select, insert on evidence, reports, security_events, ai_audit to dbf_app';
    execute 'grant usage, select on all sequences in schema public to dbf_app';
  end if;
end $$;

-- True when the current connection may see rows of organisation o. CASE fixes the evaluation order, so a scope that is
-- not an organisation id never reaches the comparison.
create function dbf_visible(o uuid) returns boolean language sql stable as $$
  select case coalesce(current_setting('dbf.org', true), '')
           when '*' then true
           when '' then false
           else o is not null and o::text = current_setting('dbf.org', true)
         end
$$;

do $$
declare t text;
begin
  foreach t in array array['db_instances', 'evidence', 'incidents', 'replays', 'reports', 'ai_investigations', 'ai_audit',
                           'ai_sql_decisions', 'service_account_keys', 'security_events'] loop
    execute format('alter table %I enable row level security', t);
    -- FORCE also applies the policy to the owner, for databases where dbf_app could not be created.
    execute format('alter table %I force row level security', t);
    execute format('create policy tenant_isolation on %I using (dbf_visible(org_id)) with check (dbf_visible(org_id))', t);
  end loop;
end $$;
