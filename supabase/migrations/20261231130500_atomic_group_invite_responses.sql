-- Step 15: atomically accept or decline a group invitation.
create or replace function public.respond_group_invite(p_invite_id uuid, p_action text)
returns void
language plpgsql
security invoker
set search_path = ''
as $$
declare
  v_conversation_id uuid;
  v_invitee_id uuid;
  v_status text;
begin
  if auth.uid() is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if p_action not in ('accept','decline') then
    raise exception 'Unsupported invitation action';
  end if;

  select gi.conversation_id, gi.invitee_id, gi.status
    into v_conversation_id, v_invitee_id, v_status
  from public.group_invites gi
  where gi.id = p_invite_id
  for update;

  if not found or v_invitee_id <> auth.uid() then
    raise exception 'Invitation not found' using errcode = '42501';
  end if;
  if v_status <> 'pending' then
    raise exception 'Invitation is no longer pending';
  end if;

  if p_action = 'accept' then
    insert into public.conversation_members(conversation_id,user_id,role)
    values (v_conversation_id, auth.uid(), 'member')
    on conflict (conversation_id,user_id) do nothing;
    update public.group_invites
      set status = 'accepted', responded_at = now()
      where id = p_invite_id;
  else
    update public.group_invites
      set status = 'declined', responded_at = now()
      where id = p_invite_id;
  end if;
end;
$$;

revoke all on function public.respond_group_invite(uuid,text) from public, anon;
grant execute on function public.respond_group_invite(uuid,text) to authenticated;
