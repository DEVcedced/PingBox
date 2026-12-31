-- Step 14: secure invitation responses and prevent invitation identity tampering.
create or replace function private.guard_group_invite_update()
returns trigger
language plpgsql
security invoker
set search_path = ''
as $$
declare
  v_actor uuid := auth.uid();
begin
  if v_actor is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;

  if new.id is distinct from old.id
     or new.conversation_id is distinct from old.conversation_id
     or new.inviter_id is distinct from old.inviter_id
     or new.invitee_id is distinct from old.invitee_id
     or new.group_name is distinct from old.group_name
     or new.created_at is distinct from old.created_at then
    raise exception 'Invitation identity and details cannot be changed' using errcode = '42501';
  end if;

  if old.status <> 'pending' then
    raise exception 'Only pending invitations can be updated' using errcode = '42501';
  end if;

  if v_actor = old.invitee_id and new.status in ('accepted', 'declined') then
    new.responded_at := coalesce(new.responded_at, now());
    return new;
  end if;

  if new.status = 'revoked'
     and (v_actor = old.inviter_id
          or private.has_group_role(old.conversation_id, array['owner','admin']::text[])) then
    new.responded_at := coalesce(new.responded_at, now());
    return new;
  end if;

  raise exception 'You are not allowed to change this invitation' using errcode = '42501';
end;
$$;

revoke all on function private.guard_group_invite_update() from public, anon, authenticated;

drop policy if exists "Invitees respond or group admins revoke invitations" on public.group_invites;
create policy "Invitees respond or group admins revoke invitations"
on public.group_invites
for update
to authenticated
using (
  status = 'pending'
  and (
    invitee_id = (select auth.uid())
    or inviter_id = (select auth.uid())
    or private.has_group_role(conversation_id, array['owner','admin']::text[])
  )
)
with check (
  (invitee_id = (select auth.uid()) and status in ('accepted','declined'))
  or (
    status = 'revoked'
    and (
      inviter_id = (select auth.uid())
      or private.has_group_role(conversation_id, array['owner','admin']::text[])
    )
  )
);

drop trigger if exists guard_group_invite_update on public.group_invites;
create trigger guard_group_invite_update
before update on public.group_invites
for each row execute function private.guard_group_invite_update();
