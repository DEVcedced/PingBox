-- Remove abandoned matchmaking leases before a user tries to match again.
-- Active clients refresh last_seen_at through find_random_video_match every 2.5 seconds while matching. Use a 60-second lease to cover camera/TURN/signaling startup pauses.
create or replace function private.find_random_video_match()
returns table(match_status text, matched_room_id uuid, partner_user_id uuid)
language plpgsql
security definer
set search_path = ''
as $$
declare
  v_user uuid := auth.uid();
  v_partner uuid;
  v_room uuid;
  v_existing_partner uuid;
begin
  if v_user is null then
    raise exception 'Authentication required';
  end if;

  -- A client that was killed or lost its network cannot leave its queue row.
  -- Expired leases must not reserve a room or block a fresh match.
  delete from private.random_video_queue q
  where q.last_seen_at < now() - interval '60 seconds';

  insert into private.random_video_queue(user_id, last_seen_at)
  values (v_user, now())
  on conflict (user_id) do update set last_seen_at = excluded.last_seen_at;

  select q.room_id, q.matched_user_id
    into v_room, v_existing_partner
  from private.random_video_queue q
  where q.user_id = v_user
  for update;

  if v_room is not null then
    if exists (
      select 1 from private.random_video_queue p
      where p.user_id = v_existing_partner
        and p.matched_user_id = v_user
        and p.room_id = v_room
        and p.last_seen_at > now() - interval '60 seconds'
    ) then
      return query select 'matched'::text, v_room, v_existing_partner;
      return;
    end if;

    update private.random_video_queue
      set room_id = null, matched_user_id = null, created_at = now()
      where user_id = v_user;
  end if;

  select q.user_id into v_partner
  from private.random_video_queue q
  where q.user_id <> v_user
    and q.room_id is null
    and q.last_seen_at > now() - interval '60 seconds'
    and not exists (
      select 1 from private.random_video_blocks b
      where (b.blocker_id = v_user and b.blocked_id = q.user_id)
         or (b.blocker_id = q.user_id and b.blocked_id = v_user)
    )
  order by q.created_at, q.user_id
  for update skip locked
  limit 1;

  if v_partner is null then
    return query select 'waiting'::text, null::uuid, null::uuid;
    return;
  end if;

  v_room := gen_random_uuid();
  update private.random_video_queue
    set room_id = v_room, matched_user_id = v_partner, last_seen_at = now()
    where user_id = v_user;
  update private.random_video_queue
    set room_id = v_room, matched_user_id = v_user, last_seen_at = now()
    where user_id = v_partner;

  return query select 'matched'::text, v_room, v_partner;
end;
$$;

revoke all on function private.find_random_video_match() from public, anon;
grant execute on function private.find_random_video_match() to authenticated;
