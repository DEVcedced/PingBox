-- Repair PingBox media upload identity without weakening Storage RLS.
-- Supabase Storage writes owner_id from the authenticated JWT sub claim before
-- the storage.objects trigger executes. The existing authenticated INSERT
-- policy continues to enforce that the request may write only to its own folder.

create or replace function private.pingbox_enforce_user_storage_quota()
returns trigger
language plpgsql
security definer
set search_path = pg_catalog, storage
as $function$
declare
  v_user_id uuid;
  v_new_size bigint;
  v_used bigint;
  v_limit constant bigint := 4294967296;
begin
  if new.bucket_id <> 'pingbox-media' then
    return new;
  end if;

  begin
    v_user_id := nullif(new.owner_id, '')::uuid;
  exception when invalid_text_representation then
    raise exception 'PingBox storage is restricted to your own account'
      using errcode = '42501';
  end;

  if v_user_id is null
     or (storage.foldername(new.name))[1] is distinct from v_user_id::text then
    raise exception 'PingBox storage is restricted to your own account'
      using errcode = '42501';
  end if;

  perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(v_user_id::text, 0));

  begin
    v_new_size := greatest(coalesce((new.metadata->>'size')::bigint, 0), 0);
  exception when invalid_text_representation then
    raise exception 'Invalid upload size metadata' using errcode = '22023';
  end;

  select coalesce(sum(greatest(coalesce((o.metadata->>'size')::bigint, 0), 0)), 0)
    into v_used
    from storage.objects o
   where o.bucket_id = 'pingbox-media'
     and (storage.foldername(o.name))[1] = v_user_id::text;

  if v_used + v_new_size > v_limit then
    raise exception 'Your PingBox storage is full. Each account has a 4 GB limit.'
      using errcode = '54000';
  end if;

  return new;
end;
$function$;

revoke all on function private.pingbox_enforce_user_storage_quota() from public, anon, authenticated;

update storage.buckets
   set allowed_mime_types = array[
     'image/jpeg','image/png','image/webp','image/gif','image/heic','image/heif','image/avif','image/bmp',
     'video/mp4','video/webm','video/quicktime','video/3gpp','video/3gpp2','video/x-m4v','video/x-matroska','video/mpeg','video/x-msvideo',
     'audio/mpeg','audio/mp4','audio/wav'
   ]
 where id = 'pingbox-media';
