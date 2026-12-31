-- PingBox Step 13: recipient-bound media shares for direct conversations.
alter table public.storage_shares
  add column if not exists media_id uuid references public.media_items(id) on delete cascade;

create index if not exists storage_shares_recipient_media_idx
  on public.storage_shares(recipient_id, media_id)
  where recipient_id is not null and revoked_at is null;

create index if not exists storage_shares_owner_media_idx
  on public.storage_shares(owner_id, media_id)
  where revoked_at is null;
