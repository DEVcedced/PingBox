-- Step 16: create a group and its owner membership atomically.
create or replace function public.create_pingbox_group(p_title text)
returns uuid
language plpgsql
security invoker
set search_path = ''
as $$
declare
  v_actor uuid := auth.uid();
  v_group_id uuid;
  v_title text := btrim(coalesce(p_title, ''));
begin
  if v_actor is null then
    raise exception 'Authentication required' using errcode = '42501';
  end if;
  if v_title = '' or char_length(v_title) > 80 then
    raise exception 'Group name must contain 1 to 80 characters';
  end if;

  insert into public.conversations(kind,title,created_by)
  values ('group',v_title,v_actor)
  returning id into v_group_id;

  insert into public.conversation_members(conversation_id,user_id,role)
  values (v_group_id,v_actor,'owner');

  return v_group_id;
end;
$$;

revoke all on function public.create_pingbox_group(text) from public, anon;
grant execute on function public.create_pingbox_group(text) to authenticated;
