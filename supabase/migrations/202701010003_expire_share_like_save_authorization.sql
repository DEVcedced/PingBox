-- Ensure expired/revoked private shares cannot authorize likes or saves,
-- and require an exact media_id match for every private-share authorization.
begin;

drop policy if exists "Users like accessible media" on public.media_likes;
create policy "Users like accessible media"
on public.media_likes for insert to authenticated
with check (
  user_id = (select auth.uid())
  and (
    exists (
      select 1 from public.media_items m
      where m.id = media_likes.media_id
        and m.owner_id = (select auth.uid())
    )
    or exists (
      select 1 from public.storage_shares s
      where s.media_id = media_likes.media_id
        and s.recipient_id = (select auth.uid())
        and s.revoked_at is null
        and s.public_link = false
        and s.expires_at > now()
    )
    or exists (
      select 1 from public.group_media gm
      where gm.media_id = media_likes.media_id
        and private.is_conversation_member(gm.conversation_id)
    )
  )
);

drop policy if exists "Users read media likes" on public.media_likes;
create policy "Users read media likes"
on public.media_likes for select to authenticated
using (
  user_id = (select auth.uid())
  or exists (
    select 1 from public.media_items m
    where m.id = media_likes.media_id
      and m.owner_id = (select auth.uid())
  )
  or exists (
    select 1 from public.storage_shares s
    where s.media_id = media_likes.media_id
      and s.recipient_id = (select auth.uid())
      and s.revoked_at is null
      and s.public_link = false
      and s.expires_at > now()
  )
  or exists (
    select 1 from public.group_media gm
    where gm.media_id = media_likes.media_id
      and private.is_conversation_member(gm.conversation_id)
  )
);

drop policy if exists "Users save accessible media" on public.media_saves;
create policy "Users save accessible media"
on public.media_saves for insert to authenticated
with check (
  user_id = (select auth.uid())
  and (
    exists (
      select 1 from public.media_items m
      where m.id = media_saves.media_id
        and m.owner_id = (select auth.uid())
    )
    or exists (
      select 1 from public.storage_shares s
      where s.media_id = media_saves.media_id
        and s.recipient_id = (select auth.uid())
        and s.revoked_at is null
        and s.public_link = false
        and s.expires_at > now()
    )
    or exists (
      select 1 from public.group_media gm
      where gm.media_id = media_saves.media_id
        and private.is_conversation_member(gm.conversation_id)
    )
  )
);

commit;
