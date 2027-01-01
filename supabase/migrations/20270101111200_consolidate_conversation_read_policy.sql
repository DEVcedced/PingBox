drop policy if exists "Creators can initialize empty conversations" on public.conversations;
drop policy if exists "members can view their conversations" on public.conversations;

create policy "Conversation members and initial creators can read"
  on public.conversations
  for select
  to authenticated
  using (
    private.is_conversation_member(id)
    or private.can_initialize_conversation(id, created_by, kind)
  );
