-- Bind every media metadata row to an object path in the owner's Storage folder.
-- Storage upload RLS already requires the first path segment to be auth.uid().
begin;

alter table public.media_items
  drop constraint if exists media_items_object_path_owner_prefix;
alter table public.media_items
  add constraint media_items_object_path_owner_prefix
  check (
    object_path <> ''
    and split_part(object_path, '/', 1) = owner_id::text
    and position('/' in object_path) > 0
  ) not valid;
alter table public.media_items
  validate constraint media_items_object_path_owner_prefix;

commit;
