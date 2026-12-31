-- PingBox Step 12: professional group management
alter table public.conversations add column if not exists description text not null default '', add column if not exists avatar_url text;
create or replace function public.transfer_group_ownership(p_conversation_id uuid,p_new_owner uuid) returns void language plpgsql security definer set search_path = '' as $$
declare v_actor uuid := auth.uid();
begin
 if v_actor is null then raise exception 'Authentication required' using errcode='42501'; end if;
 if p_new_owner is null or p_new_owner=v_actor then raise exception 'Choose another group member'; end if;
 perform 1 from public.conversations where id=p_conversation_id and kind='group' for update;
 if not found then raise exception 'Group not found'; end if;
 perform 1 from public.conversation_members where conversation_id=p_conversation_id and user_id=v_actor and role='owner' for update;
 if not found then raise exception 'Only the group owner can transfer ownership' using errcode='42501'; end if;
 if not exists(select 1 from public.conversation_members where conversation_id=p_conversation_id and user_id=p_new_owner) then raise exception 'New owner must already be a member'; end if;
 update public.conversation_members set role='admin' where conversation_id=p_conversation_id and user_id=v_actor;
 update public.conversation_members set role='owner' where conversation_id=p_conversation_id and user_id=p_new_owner;
end; $$;
revoke all on function public.transfer_group_ownership(uuid,uuid) from public,anon;
grant execute on function public.transfer_group_ownership(uuid,uuid) to authenticated;
