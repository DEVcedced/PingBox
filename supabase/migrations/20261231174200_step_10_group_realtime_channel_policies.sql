-- Step 10: authorize private Realtime channels only for conversation members.
drop policy if exists "PingBox group members receive realtime" on realtime.messages;
drop policy if exists "PingBox group members publish realtime" on realtime.messages;

create policy "PingBox group members receive realtime"
on realtime.messages
for select
to authenticated
using (
  extension in ('broadcast', 'presence')
  and (select private.is_conversation_member(
    split_part((select realtime.topic()), ':', 2)::uuid
  ))
);

create policy "PingBox group members publish realtime"
on realtime.messages
for insert
to authenticated
with check (
  extension in ('broadcast', 'presence')
  and (select private.is_conversation_member(
    split_part((select realtime.topic()), ':', 2)::uuid
  ))
);
