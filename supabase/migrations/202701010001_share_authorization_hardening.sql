-- PingBox share authorization hardening
-- Apply after pingbox-cloud-storage.sql. Safe for the current data: live shares are public links.
begin;

alter table public.storage_shares
  add column if not exists media_id uuid references public.media_items(id) on delete cascade;

-- Private shares must always identify exactly one media item.
alter table public.storage_shares
  drop constraint if exists storage_share_private_requires_media;
alter table public.storage_shares
  add constraint storage_share_private_requires_media
  check (public_link or media_id is not null) not valid;
alter table public.storage_shares
  validate constraint storage_share_private_requires_media;

-- Remove historical broad share policies (including names from earlier migrations).
drop policy if exists "Owners and authorized viewers read media metadata" on public.media_items;
drop policy if exists "Authorized users read media metadata" on public.media_items;
create policy "Owners and explicitly authorized recipients read media metadata"
on public.media_items for select to authenticated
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
    select 1 from public.group_media gm
    where gm.media_id = media_items.id
      and private.is_conversation_member(gm.conversation_id)
  )
);

-- Public links are served only by the token-verifying Edge Function using the
-- service role. They never grant blanket direct REST or Storage object access.
drop policy if exists "Owners and shared viewers read PingBox media" on storage.objects;
drop policy if exists "Authorized users read shared PingBox media" on storage.objects;
drop policy if exists "Authorized users read PingBox media objects" on storage.objects;
create policy "Owners private recipients and group members read PingBox media"
on storage.objects for select to authenticated
using (
  bucket_id = 'pingbox-media'
  and (
    (storage.foldername(name))[1] = (select auth.uid())::text
    or exists (
      select 1
      from public.media_items m
      join public.storage_shares s on s.media_id = m.id
      where m.object_path = storage.objects.name
        and s.owner_id = m.owner_id
        and s.public_link = false
        and s.recipient_id = (select auth.uid())
        and s.revoked_at is null
        and s.expires_at > now()
    )
    or exists (
      select 1
      from public.media_items m
      join public.group_media gm on gm.media_id = m.id
      where m.object_path = storage.objects.name
        and private.is_conversation_member(gm.conversation_id)
    )
  )
);

-- Remove accidental anonymous table privileges. Authenticated app access remains
-- limited by the RLS policies above.
revoke all privileges on table public.media_items from anon;
revoke all privileges on table public.storage_shares from anon;
grant select, insert, delete on table public.media_items to authenticated;
grant select, insert, update, delete on table public.storage_shares to authenticated;

create index if not exists storage_shares_active_private_media_idx
  on public.storage_shares (media_id, recipient_id, expires_at)
  where public_link = false and revoked_at is null;

commit;
