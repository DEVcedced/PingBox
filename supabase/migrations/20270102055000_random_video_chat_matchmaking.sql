create table if not exists private.random_video_queue (
  user_id uuid primary key references auth.users(id) on delete cascade,
  matched_user_id uuid references auth.users(id) on delete set null,
  room_id uuid,
  created_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now(),
  constraint random_video_queue_not_self check (matched_user_id is null or matched_user_id <> user_id)
);

create index if not exists random_video_queue_waiting_idx
  on private.random_video_queue (last_seen_at, created_at)
  where room_id is null;

create table if not exists private.random_video_blocks (
  blocker_id uuid not null references auth.users(id) on delete cascade,
  blocked_id uuid not null references auth.users(id) on delete cascade,
  created_at timestamptz not null default now(),
  primary key (blocker_id, blocked_id),
  constraint random_video_blocks_not_self check (blocker_id <> blocked_id)
);

create table if not exists private.random_video_reports (
  id uuid primary key default gen_random_uuid(),
  reporter_id uuid not null references auth.users(id) on delete cascade,
  reported_id uuid not null references auth.users(id) on delete cascade,
  reason text not null check (reason in ('nudity_or_sexual_content','harassment','hate_or_violence','underage_user','spam_or_scam','other')),
  created_at timestamptz not null default now(),
  constraint random_video_reports_not_self check (reporter_id <> reported_id)
);

alter table private.random_video_queue enable row level security;
alter table private.random_video_blocks enable row level security;
alter table private.random_video_reports enable row level security;
revoke all on private.random_video_queue, private.random_video_blocks, private.random_video_reports from public, anon, authenticated;
revoke all on schema private from public, anon;
grant usage on schema private to authenticated;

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
        and p.last_seen_at > now() - interval '25 seconds'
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
    and q.last_seen_at > now() - interval '25 seconds'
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

create or replace function private.leave_random_video_queue()
returns void
language plpgsql
security definer
set search_path = ''
as $$
begin
  if auth.uid() is null then raise exception 'Authentication required'; end if;
  delete from private.random_video_queue where user_id = auth.uid();
end;
$$;

create or replace function private.block_random_video_user(p_blocked_user_id uuid)
returns void
language plpgsql
security definer
set search_path = ''
as $$
begin
  if auth.uid() is null then raise exception 'Authentication required'; end if;
  if p_blocked_user_id is null or p_blocked_user_id = auth.uid() then
    raise exception 'Invalid user to block';
  end if;
  insert into private.random_video_blocks(blocker_id, blocked_id)
  values (auth.uid(), p_blocked_user_id)
  on conflict do nothing;
  delete from private.random_video_queue where user_id = auth.uid();
end;
$$;

create or replace function private.report_random_video_user(p_reported_user_id uuid, p_reason text)
returns uuid
language plpgsql
security definer
set search_path = ''
as $$
declare v_report_id uuid;
begin
  if auth.uid() is null then raise exception 'Authentication required'; end if;
  if p_reported_user_id is null or p_reported_user_id = auth.uid() then
    raise exception 'Invalid user to report';
  end if;
  if p_reason not in ('nudity_or_sexual_content','harassment','hate_or_violence','underage_user','spam_or_scam','other') then
    raise exception 'Invalid report reason';
  end if;
  insert into private.random_video_reports(reporter_id, reported_id, reason)
  values (auth.uid(), p_reported_user_id, p_reason)
  returning id into v_report_id;
  return v_report_id;
end;
$$;

revoke all on function private.find_random_video_match() from public, anon;
revoke all on function private.leave_random_video_queue() from public, anon;
revoke all on function private.block_random_video_user(uuid) from public, anon;
revoke all on function private.report_random_video_user(uuid, text) from public, anon;
grant execute on function private.find_random_video_match() to authenticated;
grant execute on function private.leave_random_video_queue() to authenticated;
grant execute on function private.block_random_video_user(uuid) to authenticated;
grant execute on function private.report_random_video_user(uuid, text) to authenticated;

drop policy if exists "random video room members can receive broadcasts" on realtime.messages;
create policy "random video room members can receive broadcasts"
on realtime.messages for select to authenticated
using (
  extension = 'broadcast'
  and exists (
    select 1 from private.random_video_queue q
    where q.user_id = (select auth.uid())
      and q.room_id::text = split_part((select realtime.topic()), ':', 3)
      and q.last_seen_at > now() - interval '60 seconds'
  )
);

drop policy if exists "random video room members can send broadcasts" on realtime.messages;
create policy "random video room members can send broadcasts"
on realtime.messages for insert to authenticated
with check (
  extension = 'broadcast'
  and exists (
    select 1 from private.random_video_queue q
    where q.user_id = (select auth.uid())
      and q.room_id::text = split_part((select realtime.topic()), ':', 3)
      and q.last_seen_at > now() - interval '60 seconds'
  )
);
