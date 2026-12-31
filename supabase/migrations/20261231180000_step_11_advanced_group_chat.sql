-- Step 11: group chat replies, reactions, message lifecycle and vault attachments.
alter table public.chat_messages
 add column if not exists reply_to_id uuid references public.chat_messages(id) on delete set null,
 add column if not exists edited_at timestamptz,
 add column if not exists deleted_at timestamptz,
 add column if not exists attachment_group_media_id uuid references public.group_media(id) on delete set null;
create table if not exists public.group_message_reactions(
 message_id uuid not null references public.chat_messages(id) on delete cascade,
 user_id uuid not null references auth.users(id) on delete cascade,
 emoji text not null check(emoji in ('👍','❤️','😂','😮','😢','🔥')),
 created_at timestamptz not null default now(),
 primary key(message_id,user_id,emoji)
);
create index if not exists group_message_reactions_message_idx on public.group_message_reactions(message_id);
alter table public.group_message_reactions enable row level security;
revoke all on public.group_message_reactions from anon;
grant select,insert,delete on public.group_message_reactions to authenticated;
drop policy if exists "Group members read message reactions" on public.group_message_reactions;
create policy "Group members read message reactions" on public.group_message_reactions for select to authenticated
using(exists(select 1 from public.chat_messages m where m.id=message_id and private.is_conversation_member(m.conversation_id)));
drop policy if exists "Members add own message reactions" on public.group_message_reactions;
create policy "Members add own message reactions" on public.group_message_reactions for insert to authenticated
with check(user_id=(select auth.uid()) and exists(select 1 from public.chat_messages m where m.id=message_id and private.is_conversation_member(m.conversation_id)));
drop policy if exists "Members remove own message reactions" on public.group_message_reactions;
create policy "Members remove own message reactions" on public.group_message_reactions for delete to authenticated
using(user_id=(select auth.uid()) and exists(select 1 from public.chat_messages m where m.id=message_id and private.is_conversation_member(m.conversation_id)));
drop policy if exists "Members edit own group messages" on public.chat_messages;
create policy "Members edit own group messages" on public.chat_messages for update to authenticated
using(sender_id=(select auth.uid()) and private.is_conversation_member(conversation_id))
with check(sender_id=(select auth.uid()) and private.is_conversation_member(conversation_id));
revoke update on public.chat_messages from authenticated;
grant update(body,deleted_at) on public.chat_messages to authenticated;
revoke update(edited_at) on public.chat_messages from authenticated;
create or replace function private.guard_group_chat_message() returns trigger language plpgsql set search_path='' as $$
begin
 if tg_op='INSERT' then
  if new.reply_to_id is not null and not exists(select 1 from public.chat_messages r where r.id=new.reply_to_id and r.conversation_id=new.conversation_id) then raise exception 'Reply target must belong to this group'; end if;
  if new.attachment_group_media_id is not null and not exists(select 1 from public.group_media gm where gm.id=new.attachment_group_media_id and gm.conversation_id=new.conversation_id) then raise exception 'Attachment must be shared with this group'; end if;
  return new;
 end if;
 if new.sender_id is distinct from old.sender_id or new.conversation_id is distinct from old.conversation_id or new.created_at is distinct from old.created_at or new.reply_to_id is distinct from old.reply_to_id or new.attachment_group_media_id is distinct from old.attachment_group_media_id then raise exception 'Message ownership and conversation cannot be changed'; end if;
 if old.deleted_at is not null then raise exception 'Deleted messages cannot be edited'; end if;
 if new.deleted_at is not null then new.body:='This message was deleted'; new.edited_at:=now(); elsif new.body is distinct from old.body then new.edited_at:=now(); end if;
 return new;
end; $$;
drop trigger if exists guard_group_chat_message on public.chat_messages;
create trigger guard_group_chat_message before insert or update on public.chat_messages for each row execute function private.guard_group_chat_message();
create or replace function private.notify_chat_message() returns trigger language plpgsql security definer set search_path='' as $$
declare v_sender text; v_group text; v_kind text; v_preview text;
begin
 if new.attachment_group_media_id is not null then return new; end if;
 select coalesce(p.display_name,p.username,'Someone') into v_sender from public.profiles p where p.id=new.sender_id;
 select c.title,c.kind into v_group,v_kind from public.conversations c where c.id=new.conversation_id;
 v_preview:=case when new.reply_to_id is not null then 'Replied: '||left(new.body,150) else left(new.body,180) end;
 insert into public.notifications(user_id,actor_id,kind,title,body,conversation_id,entity_id)
 select cm.user_id,new.sender_id,'message',case when v_kind='group' then coalesce(v_sender,'Someone')||' · '||coalesce(v_group,'Group') else coalesce(v_sender,'Someone')||' sent you a message' end,v_preview,new.conversation_id,new.id
 from public.conversation_members cm where cm.conversation_id=new.conversation_id and cm.user_id<>new.sender_id;
 return new;
end; $$;
do $$ begin
 if not exists(select 1 from pg_publication_tables where pubname='supabase_realtime' and schemaname='public' and tablename='group_message_reactions') then alter publication supabase_realtime add table public.group_message_reactions; end if;
 if not exists(select 1 from pg_publication_tables where pubname='supabase_realtime' and schemaname='public' and tablename='notifications') then alter publication supabase_realtime add table public.notifications; end if;
end $$;
-- Keep reaction events scoped to the group whose private channel is subscribed.
alter table public.group_message_reactions
  add column if not exists conversation_id uuid references public.conversations(id) on delete cascade;
update public.group_message_reactions r
set conversation_id=m.conversation_id
from public.chat_messages m
where m.id=r.message_id and r.conversation_id is null;
alter table public.group_message_reactions alter column conversation_id set not null;
create index if not exists group_message_reactions_conversation_idx
  on public.group_message_reactions(conversation_id);

drop policy if exists "Group members read message reactions" on public.group_message_reactions;
create policy "Group members read message reactions" on public.group_message_reactions
for select to authenticated
using (
  private.is_conversation_member(conversation_id)
  and exists (select 1 from public.chat_messages m
    where m.id=message_id and m.conversation_id=group_message_reactions.conversation_id)
);
drop policy if exists "Members add own message reactions" on public.group_message_reactions;
create policy "Members add own message reactions" on public.group_message_reactions
for insert to authenticated
with check (
  user_id=(select auth.uid()) and private.is_conversation_member(conversation_id)
  and exists (select 1 from public.chat_messages m
    where m.id=message_id and m.conversation_id=group_message_reactions.conversation_id)
);
drop policy if exists "Members remove own message reactions" on public.group_message_reactions;
create policy "Members remove own message reactions" on public.group_message_reactions
for delete to authenticated
using (user_id=(select auth.uid()) and private.is_conversation_member(conversation_id));

drop policy if exists "Members edit own group messages" on public.chat_messages;
create policy "Members edit own group messages" on public.chat_messages
for update to authenticated
using (
  sender_id=(select auth.uid()) and private.is_conversation_member(conversation_id)
  and exists (select 1 from public.conversations c where c.id=conversation_id and c.kind='group')
)
with check (
  sender_id=(select auth.uid()) and private.is_conversation_member(conversation_id)
  and exists (select 1 from public.conversations c where c.id=conversation_id and c.kind='group')
);
