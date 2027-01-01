-- Backward-compatible invitation response RPC without SECURITY DEFINER.
-- The caller must be the invited user; row-level policies authorize the
-- membership insert and invitation status update.

create or replace function public.respond_group_invite(p_invite_id uuid, p_accept boolean)
returns uuid
language plpgsql
security invoker
set search_path = ''
as $function$
declare
  v_actor uuid := auth.uid();
  v_conversation_id uuid;
  v_status text;
begin
  if v_actor is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if p_accept is null then
    raise exception 'An invitation action is required';
  end if;

  select gi.conversation_id, gi.status
    into v_conversation_id, v_status
    from public.group_invites gi
   where gi.id = p_invite_id
     and gi.invitee_id = v_actor
   for update;

  if not found then
    raise exception 'Invitation not found' using errcode = '42501';
  end if;
  if v_status <> 'pending' then
    raise exception 'This invitation has already been answered';
  end if;

  if p_accept then
    insert into public.conversation_members (conversation_id, user_id, role)
    values (v_conversation_id, v_actor, 'member')
    on conflict (conversation_id, user_id) do nothing;

    update public.group_invites
       set status = 'accepted', responded_at = now()
     where id = p_invite_id;
  else
    update public.group_invites
       set status = 'declined', responded_at = now()
     where id = p_invite_id;
  end if;

  return v_conversation_id;
end;
$function$;

revoke all on function public.respond_group_invite(uuid, boolean) from public, anon;
grant execute on function public.respond_group_invite(uuid, boolean) to authenticated;

comment on function public.respond_group_invite(uuid, boolean) is
  'Backward-compatible invitation response RPC; SECURITY INVOKER so row-level policies enforce invite and membership access.';
