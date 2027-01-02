-- Prevent group-channel RLS policies from casting the "room" segment
-- of random-video:room:<uuid> topics to UUID. Preserve UUID-based
-- conversation membership checks for group/direct conversation topics.

drop policy if exists "PingBox group members receive realtime" on realtime.messages;
drop policy if exists "PingBox group members publish realtime" on realtime.messages;

create policy "PingBox group members receive realtime"
on realtime.messages
for select
to authenticated
using (
  extension in ('broadcast', 'presence')
  and case
    when split_part((select realtime.topic()), ':', 2)
      ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    then (select private.is_conversation_member(
      split_part((select realtime.topic()), ':', 2)::uuid
    ))
    else false
  end
);

create policy "PingBox group members publish realtime"
on realtime.messages
for insert
to authenticated
with check (
  extension in ('broadcast', 'presence')
  and case
    when split_part((select realtime.topic()), ':', 2)
      ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    then (select private.is_conversation_member(
      split_part((select realtime.topic()), ':', 2)::uuid
    ))
    else false
  end
);
