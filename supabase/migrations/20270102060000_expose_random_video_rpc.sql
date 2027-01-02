grant select on private.random_video_queue to authenticated;
drop policy if exists "random video users can read own queue row" on private.random_video_queue;
create policy "random video users can read own queue row"
on private.random_video_queue for select to authenticated
using (user_id = (select auth.uid()));

create or replace function public.find_random_video_match()
returns table(match_status text, matched_room_id uuid, partner_user_id uuid)
language sql
security invoker
set search_path = ''
as $$ select * from private.find_random_video_match(); $$;

create or replace function public.leave_random_video_queue()
returns void
language sql
security invoker
set search_path = ''
as $$ select private.leave_random_video_queue(); $$;

create or replace function public.block_random_video_user(p_blocked_user_id uuid)
returns void
language sql
security invoker
set search_path = ''
as $$ select private.block_random_video_user(p_blocked_user_id); $$;

create or replace function public.report_random_video_user(p_reported_user_id uuid, p_reason text)
returns uuid
language sql
security invoker
set search_path = ''
as $$ select private.report_random_video_user(p_reported_user_id, p_reason); $$;

revoke all on function public.find_random_video_match() from public, anon;
revoke all on function public.leave_random_video_queue() from public, anon;
revoke all on function public.block_random_video_user(uuid) from public, anon;
revoke all on function public.report_random_video_user(uuid, text) from public, anon;
grant execute on function public.find_random_video_match() to authenticated;
grant execute on function public.leave_random_video_queue() to authenticated;
grant execute on function public.block_random_video_user(uuid) to authenticated;
grant execute on function public.report_random_video_user(uuid, text) to authenticated;