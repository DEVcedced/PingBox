-- Harden PingBox share authorization, Storage RLS, Data API grants, and share endpoint throttling.
begin;

create unique index if not exists media_items_id_owner_uidx
  on public.media_items(id, owner_id);

alter table public.storage_shares
  drop constraint if exists storage_share_private_media_required;
alter table public.storage_shares
  add constraint storage_share_private_media_required
  check (public_link or (recipient_id is not null and media_id is not null));

alter table public.storage_shares
  drop constraint if exists storage_shares_media_owner_fkey;
alter table public.storage_shares
  drop constraint if exists storage_shares_media_id_fkey;
alter table public.storage_shares
  add constraint storage_shares_media_owner_fkey
  foreign key (media_id, owner_id)
  references public.media_items(id, owner_id)
  on delete cascade;

create index if not exists storage_shares_media_owner_idx
  on public.storage_shares(media_id, owner_id);

drop policy if exists "Authorized users read media metadata" on public.media_items;
create policy "Authorized users read media metadata"
on public.media_items
for select to authenticated
using (
  owner_id = (select auth.uid())
  or exists (
    select 1
    from public.storage_shares s
    where s.owner_id = media_items.owner_id
      and s.media_id = media_items.id
      and s.public_link = false
      and s.recipient_id = (select auth.uid())
      and s.revoked_at is null
      and s.expires_at > now()
  )
  or exists (
    select 1
    from public.group_media gm
    where gm.media_id = media_items.id
      and private.is_conversation_member(gm.conversation_id)
  )
);

drop policy if exists "Owners and shared viewers read PingBox media" on storage.objects;
drop policy if exists "Authorized users read shared PingBox media" on storage.objects;
drop policy if exists "Group members read shared PingBox media objects" on storage.objects;
create policy "Authorized users read PingBox media objects"
on storage.objects
for select to authenticated
using (
  bucket_id = 'pingbox-media'
  and (
    (storage.foldername(name))[1] = (select auth.uid())::text
    or exists (
      select 1
      from public.media_items m
      where m.object_path = storage.objects.name
    )
  )
);

drop policy if exists "Owners and recipients read permitted shares" on public.storage_shares;
create policy "Owners and recipients read permitted shares"
on public.storage_shares
for select to authenticated
using (
  owner_id = (select auth.uid())
  or (
    recipient_id = (select auth.uid())
    and revoked_at is null
    and expires_at > now()
  )
);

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

revoke all privileges on table public.media_items from public, anon, authenticated;
grant select, insert, delete on table public.media_items to authenticated;

revoke all privileges on table public.storage_shares from public, anon, authenticated;
grant select, insert, update, delete on table public.storage_shares to authenticated;

revoke all privileges on table storage.objects from public, anon, authenticated;
grant select, insert, delete on table storage.objects to authenticated;

notify pgrst, 'reload schema';

commit;
