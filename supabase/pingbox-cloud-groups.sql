-- PingBox cloud groups, invitations, group messages, and shared media.
-- Applied to Supabase project eikxuedspthefwjadagd.

create table if not exists public.group_invites (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null references public.conversations(id) on delete cascade,
  inviter_id uuid not null references auth.users(id) on delete cascade,
  invitee_id uuid not null references auth.users(id) on delete cascade,
  status text not null default 'pending' check (status in ('pending','accepted','declined','revoked')),
  created_at timestamptz not null default now(),
  responded_at timestamptz,
  group_name text not null default 'PingBox group',
  unique (conversation_id, invitee_id)
);
create index if not exists group_invites_invitee_status_idx on public.group_invites(invitee_id,status,created_at desc);

create table if not exists public.group_media (
  id uuid primary key default gen_random_uuid(),
  conversation_id uuid not null references public.conversations(id) on delete cascade,
  media_id uuid not null references public.media_items(id) on delete cascade,
  shared_by uuid not null references auth.users(id) on delete cascade,
  created_at timestamptz not null default now(),
  unique (conversation_id,media_id)
);
create index if not exists group_media_conversation_created_idx on public.group_media(conversation_id,created_at desc);

alter table public.group_invites enable row level security;
alter table public.group_media enable row level security;

drop policy if exists "Users view their group invites" on public.group_invites;
create policy "Users view their group invites" on public.group_invites
for select to authenticated
using (invitee_id=(select auth.uid()) or inviter_id=(select auth.uid()));

drop policy if exists "Members invite users to groups" on public.group_invites;
create policy "Members invite users to groups" on public.group_invites
for insert to authenticated
with check (
  inviter_id=(select auth.uid())
  and invitee_id<>(select auth.uid())
  and exists (
    select 1 from public.conversations c
    join public.conversation_members cm on cm.conversation_id=c.id
    where c.id=group_invites.conversation_id
      and c.kind='group'
      and cm.user_id=(select auth.uid())
  )
);

drop policy if exists "Invitees respond to group invites" on public.group_invites;
create policy "Invitees respond to group invites" on public.group_invites
for update to authenticated
using (invitee_id=(select auth.uid()) and status='pending')
with check (invitee_id=(select auth.uid()) and status in ('accepted','declined'));

drop policy if exists "Group members view shared media" on public.group_media;
create policy "Group members view shared media" on public.group_media
for select to authenticated
using (private.is_conversation_member(conversation_id));

drop policy if exists "Members share media to groups" on public.group_media;
create policy "Members share media to groups" on public.group_media
for insert to authenticated
with check (
  shared_by=(select auth.uid())
  and private.is_conversation_member(conversation_id)
  and exists (
    select 1 from public.media_items m
    where m.id=group_media.media_id and m.owner_id=(select auth.uid())
  )
);

drop policy if exists "Sharers remove their group media" on public.group_media;
create policy "Sharers remove their group media" on public.group_media
for delete to authenticated
using (shared_by=(select auth.uid()));

drop policy if exists "Group members read shared PingBox media objects" on storage.objects;
create policy "Group members read shared PingBox media objects"
on storage.objects for select to authenticated
using (
  bucket_id='pingbox-media'
  and exists (
    select 1 from public.media_items m
    join public.group_media gm on gm.media_id=m.id
    where m.object_path=storage.objects.name
      and private.is_conversation_member(gm.conversation_id)
  )
);

drop policy if exists "users can join as themselves or creator can add" on public.conversation_members;
create policy "Users join groups by invitation or creators add members"
on public.conversation_members for insert to authenticated
with check (
  exists (
    select 1 from public.conversations c
    where c.id=conversation_members.conversation_id
      and (
        c.created_by=(select auth.uid())
        or (
          conversation_members.user_id=(select auth.uid())
          and c.kind='group'
          and exists (
            select 1 from public.group_invites gi
            where gi.conversation_id=c.id
              and gi.invitee_id=(select auth.uid())
              and gi.status='pending'
          )
        )
      )
  )
);

drop policy if exists "Group members read shared media metadata" on public.media_items;
create policy "Group members read shared media metadata"
on public.media_items for select to authenticated
using (
  exists (
    select 1 from public.group_media gm
    where gm.media_id=media_items.id
      and private.is_conversation_member(gm.conversation_id)
  )
);
