-- Fix the conversation bootstrap RLS path used by group creation and direct messaging.
-- A creator may read only their own empty direct/group conversation while its
-- initial membership rows are being inserted. Once any member exists, the
-- existing member-only SELECT policy is the only path that grants access.

create or replace function private.can_initialize_conversation(
  p_conversation_id uuid,
  p_creator_id uuid,
  p_kind text
)
returns boolean
language sql
stable
security definer
set search_path = ''
as $function$
  select
    p_creator_id is not null
    and p_creator_id = (select auth.uid())
    and p_kind in ('direct', 'group')
    and not exists (
      select 1
      from public.conversation_members cm
      where cm.conversation_id = p_conversation_id
    );
$function$;

revoke all on function private.can_initialize_conversation(uuid, uuid, text) from public, anon;
grant execute on function private.can_initialize_conversation(uuid, uuid, text) to authenticated;

drop policy if exists "Creators can initialize empty conversations" on public.conversations;
create policy "Creators can initialize empty conversations"
on public.conversations
for select
to authenticated
using (
  private.can_initialize_conversation(id, created_by, kind)
);
