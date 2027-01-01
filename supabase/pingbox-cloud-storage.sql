-- PingBox cloud storage and share permissions
-- Run once in Supabase Dashboard > SQL Editor. This migration does not expose service-role credentials.

create extension if not exists pgcrypto;

create table if not exists public.profiles (
  id uuid primary key references auth.users(id) on delete cascade,
  username text unique not null,
  display_name text not null default '',
  created_at timestamptz not null default now()
);

create or replace function public.pingbox_handle_new_user()
returns trigger
language plpgsql
security definer
set search_path = ''
as $$
begin
  insert into public.profiles (id, username, display_name)
  values (
    new.id,
    lower(regexp_replace(coalesce(new.raw_user_meta_data->>'username', split_part(new.email, '@', 1)), '[^a-zA-Z0-9_.]', '', 'g')),
    coalesce(new.raw_user_meta_data->>'display_name', '')
  )
  on conflict (id) do nothing;
  return new;
end;
$$;

drop trigger if exists pingbox_auth_user_created on auth.users;
create trigger pingbox_auth_user_created
after insert on auth.users
for each row execute procedure public.pingbox_handle_new_user();

create table if not exists public.media_items (
  id uuid primary key default gen_random_uuid(),
  owner_id uuid not null references auth.users(id) on delete cascade,
  object_path text not null unique,
  file_name text not null,
  content_type text not null,
  byte_size bigint not null default 0,
  created_at timestamptz not null default now(),
  constraint media_items_id_owner_unique unique (id, owner_id)
);

create table if not exists public.storage_shares (
  id uuid primary key default gen_random_uuid(),
  owner_id uuid not null references auth.users(id) on delete cascade,
  recipient_id uuid references auth.users(id) on delete cascade,
  media_id uuid,
  public_link boolean not null default false,
  share_token uuid not null default gen_random_uuid() unique,
  can_download boolean not null default true,
  expires_at timestamptz not null default (now() + interval '30 days'),
  revoked_at timestamptz,
  created_at timestamptz not null default now(),
  constraint storage_share_target check (public_link or (recipient_id is not null and media_id is not null)),
  constraint storage_shares_media_owner_fkey foreign key (media_id, owner_id)
    references public.media_items(id, owner_id) on delete cascade
);

create index if not exists storage_shares_owner_idx on public.storage_shares(owner_id);
create index if not exists storage_shares_recipient_idx on public.storage_shares(recipient_id);
create index if not exists storage_shares_media_owner_idx on public.storage_shares(media_id, owner_id);
create index if not exists media_items_owner_idx on public.media_items(owner_id);

alter table public.profiles enable row level security;
alter table public.media_items enable row level security;
alter table public.storage_shares enable row level security;

drop policy if exists "Profiles visible to signed-in users" on public.profiles;
create policy "Profiles visible to signed-in users"
on public.profiles for select to authenticated using (true);

drop policy if exists "Users update own profile" on public.profiles;
create policy "Users update own profile"
on public.profiles for update to authenticated using (auth.uid() = id) with check (auth.uid() = id);

drop policy if exists "Owners and authorized viewers read media metadata" on public.media_items;
create policy "Owners and authorized viewers read media metadata"
on public.media_items for select to authenticated
using (
  owner_id = (select auth.uid())
  or exists (
    select 1 from public.storage_shares s
    where s.owner_id = media_items.owner_id
      and s.media_id = media_items.id
      and s.public_link = false
      and s.recipient_id = (select auth.uid())
      and s.revoked_at is null
      and s.expires_at > now()
  )
);

drop policy if exists "Owners insert media metadata" on public.media_items;
create policy "Owners insert media metadata"
on public.media_items for insert to authenticated
with check (owner_id = auth.uid());

drop policy if exists "Owners delete media metadata" on public.media_items;
create policy "Owners delete media metadata"
on public.media_items for delete to authenticated
using (owner_id = auth.uid());

drop policy if exists "Owners manage shares" on public.storage_shares;
create policy "Owners manage shares"
on public.storage_shares for all to authenticated
using (owner_id = auth.uid())
with check (owner_id = auth.uid());

drop policy if exists "Recipients view their shares" on public.storage_shares;
create policy "Recipients view their shares"
on public.storage_shares for select to authenticated
using (
  recipient_id = (select auth.uid())
  and revoked_at is null
  and expires_at > now()
);

insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values (
  'pingbox-media',
  'pingbox-media',
  false,
  524288000,
  array['image/jpeg','image/png','image/webp','image/gif','video/mp4','video/webm','video/quicktime','audio/mpeg','audio/mp4','audio/wav']
)
on conflict (id) do update set
  public = false,
  file_size_limit = excluded.file_size_limit,
  allowed_mime_types = excluded.allowed_mime_types;

alter table storage.objects enable row level security;

drop policy if exists "Owners upload PingBox media" on storage.objects;
create policy "Owners upload PingBox media"
on storage.objects for insert to authenticated
with check (bucket_id = 'pingbox-media' and (storage.foldername(name))[1] = auth.uid()::text);

drop policy if exists "Owners and shared viewers read PingBox media" on storage.objects;
create policy "Owners and shared viewers read PingBox media"
on storage.objects for select to authenticated
using (
  bucket_id = 'pingbox-media'
  and (
    (storage.foldername(name))[1] = (select auth.uid())::text
    or exists (
      select 1 from public.media_items m
      where m.object_path = storage.objects.name
    )
  )
);

drop policy if exists "Owners delete PingBox media" on storage.objects;
create policy "Owners delete PingBox media"
on storage.objects for delete to authenticated
using (bucket_id = 'pingbox-media' and (storage.foldername(name))[1] = auth.uid()::text);

-- Public-link access is intentionally not granted by this first migration.
-- Public sharing should use expiring signed URLs issued by an authenticated owner.


-- Keep the rate-limit ledger inaccessible to client roles.
create schema if not exists private;
create table if not exists private.pingbox_share_rate_limits (
  bucket_key text primary key check (bucket_key ~ '^[0-9a-f]{64}$'),
  window_started_at timestamptz not null,
  hit_count integer not null check (hit_count > 0)
);
alter table private.pingbox_share_rate_limits enable row level security;
revoke all on table private.pingbox_share_rate_limits from public, anon, authenticated, service_role;

create or replace function public.pingbox_consume_share_rate_limit(
  p_bucket_key text,
  p_max_hits integer,
  p_window_seconds integer
)
returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
  v_now timestamptz := clock_timestamp();
  v_hits integer;
begin
  if p_bucket_key !~ '^[0-9a-f]{64}$'
     or p_max_hits < 1 or p_max_hits > 10000
     or p_window_seconds < 1 or p_window_seconds > 86400 then
    return false;
  end if;

  insert into private.pingbox_share_rate_limits as existing
    (bucket_key, window_started_at, hit_count)
  values (p_bucket_key, v_now, 1)
  on conflict (bucket_key) do update
  set window_started_at = case
        when existing.window_started_at <= v_now - make_interval(secs => p_window_seconds)
        then v_now else existing.window_started_at end,
      hit_count = case
        when existing.window_started_at <= v_now - make_interval(secs => p_window_seconds)
        then 1 else existing.hit_count + 1 end
  returning hit_count into v_hits;

  if mod(extract(epoch from v_now)::bigint, 100) = 0 then
    delete from private.pingbox_share_rate_limits
    where window_started_at < v_now - interval '7 days';
  end if;

  return v_hits <= p_max_hits;
end;
$$;
revoke all on function public.pingbox_consume_share_rate_limit(text, integer, integer) from public, anon, authenticated;
grant execute on function public.pingbox_consume_share_rate_limit(text, integer, integer) to service_role;

-- Limit client permissions to operations the PingBox client actually uses.
revoke all privileges on table public.media_items from public, anon, authenticated;
grant select, insert, delete on table public.media_items to authenticated;

revoke all privileges on table public.storage_shares from public, anon, authenticated;
grant select, insert, update, delete on table public.storage_shares to authenticated;

revoke all privileges on table storage.objects from public, anon, authenticated;
grant select, insert, delete on table storage.objects to authenticated;
