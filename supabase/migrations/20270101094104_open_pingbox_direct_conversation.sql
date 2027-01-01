-- Create direct conversations atomically using the authenticated JWT subject.
-- The client no longer supplies created_by or inserts membership rows itself.
create or replace function public.open_pingbox_direct_conversation(p_peer_id uuid)
returns uuid
language plpgsql
security invoker
set search_path = ''
as $function$
declare
  v_actor uuid := (select auth.uid());
  v_conversation_id uuid;
  v_lock_key bigint;
begin
  if v_actor is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;

  if p_peer_id is null or p_peer_id = v_actor then
    raise exception 'Choose another PingBox user';
  end if;

  if not exists (
    select 1
    from public.profiles p
    where p.id = p_peer_id
  ) then
    raise exception 'PingBox user not found';
  end if;

  -- Prevent two simultaneous first messages from creating duplicate direct chats.
  v_lock_key := hashtextextended(
    least(v_actor::text, p_peer_id::text) || ':' ||
    greatest(v_actor::text, p_peer_id::text),
    0
  );
  perform pg_advisory_xact_lock(v_lock_key);

  select c.id
    into v_conversation_id
  from public.conversations c
  where c.kind = 'direct'
    and exists (
      select 1
      from public.conversation_members mine
      where mine.conversation_id = c.id
        and mine.user_id = v_actor
    )
    and exists (
      select 1
      from public.conversation_members peer
      where peer.conversation_id = c.id
        and peer.user_id = p_peer_id
    )
    and (
      select count(*)
      from public.conversation_members all_members
      where all_members.conversation_id = c.id
    ) = 2
  order by c.created_at asc
  limit 1;

  if v_conversation_id is null then
    insert into public.conversations (kind, created_by)
    values ('direct', v_actor)
    returning id into v_conversation_id;

    insert into public.conversation_members (conversation_id, user_id, role)
    values
      (v_conversation_id, v_actor, 'member'),
      (v_conversation_id, p_peer_id, 'member');
  end if;

  return v_conversation_id;
end;
$function$;

revoke all on function public.open_pingbox_direct_conversation(uuid) from public, anon;
grant execute on function public.open_pingbox_direct_conversation(uuid) to authenticated;
