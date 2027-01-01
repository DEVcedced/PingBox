-- Restrict SECURITY DEFINER group-policy helpers to a deterministic namespace.
-- The helpers bypass RLS only to prevent recursive membership-policy evaluation.
-- Keep the definer body minimal, use a fixed empty search_path, and schema-qualify
-- every relation/function reference.

create or replace function private.is_conversation_member(p_conversation_id uuid)
returns boolean
language sql
stable
security definer
set search_path = ''
as $function$
  select exists (
    select 1
    from public.conversation_members cm
    where cm.conversation_id = p_conversation_id
      and cm.user_id = (select auth.uid())
  );
$function$;

create or replace function private.has_group_role(p_conversation_id uuid, p_roles text[])
returns boolean
language sql
stable
security definer
set search_path = ''
as $function$
  select exists (
    select 1
    from public.conversation_members cm
    where cm.conversation_id = p_conversation_id
      and cm.user_id = (select auth.uid())
      and cm.role = any(p_roles)
  );
$function$;

revoke all on function private.is_conversation_member(uuid) from public, anon;
revoke all on function private.has_group_role(uuid, text[]) from public, anon;
grant execute on function private.is_conversation_member(uuid) to authenticated;
grant execute on function private.has_group_role(uuid, text[]) to authenticated;

comment on function private.is_conversation_member(uuid) is
  'Security-definer helper for RLS recursion avoidance; fixed empty search_path and fully qualified relations.';
comment on function private.has_group_role(uuid, text[]) is
  'Security-definer helper for group authorization in RLS; fixed empty search_path and fully qualified relations.';
