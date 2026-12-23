-- Multi-factor authentication (TOTP) and rotating refresh tokens.

alter table users
  add column mfa_secret_enc  text,          -- AES-GCM encrypted base32 secret, set once MFA is confirmed
  add column mfa_pending_enc text,          -- a secret being set up, not yet confirmed with a code
  add column mfa_enabled_at  timestamptz,
  add column mfa_last_step   bigint;        -- last accepted 30-second step, so a code cannot be used twice

-- Only a SHA-256 of each refresh token is stored. A family is one sign-in; every refresh replaces the token within it,
-- and presenting a token that was already used revokes the whole family (it was copied).
create table refresh_tokens (
  id                uuid primary key default gen_random_uuid(),
  user_id           uuid not null references users(id),
  family            uuid not null,
  family_started_at timestamptz not null,
  token_hash        text not null unique,
  created_at        timestamptz not null default now(),
  expires_at        timestamptz not null,
  used_at           timestamptz,
  revoked_at        timestamptz
);
create index on refresh_tokens (family);
create index on refresh_tokens (user_id);

do $$
begin
  if exists (select 1 from pg_roles where rolname = 'dbf_app') then
    execute 'grant select, insert, update on refresh_tokens to dbf_app';
  end if;
end $$;
