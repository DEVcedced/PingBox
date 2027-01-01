-- Private in-app support reports. Users can create and read only their own reports.
create table if not exists public.support_reports (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references auth.users(id) on delete cascade,
  category text not null check (category in ('bug','crash','feedback','other')),
  title text not null check (char_length(btrim(title)) between 4 and 120),
  description text not null check (char_length(btrim(description)) between 10 and 8000),
  steps_to_reproduce text check (steps_to_reproduce is null or char_length(steps_to_reproduce) <= 4000),
  app_version text not null default 'unknown' check (char_length(app_version) <= 40),
  platform text not null default 'web' check (char_length(platform) <= 80),
  device_info text not null default '' check (char_length(device_info) <= 500),
  app_screen text not null default '' check (char_length(app_screen) <= 80),
  diagnostics jsonb not null default '[]'::jsonb check (jsonb_typeof(diagnostics) = 'array'),
  status text not null default 'new' check (status in ('new','triaged','in_progress','resolved','closed')),
  created_at timestamptz not null default now()
);
create index if not exists support_reports_user_created_idx on public.support_reports (user_id, created_at desc);
alter table public.support_reports enable row level security;
alter table public.support_reports force row level security;
drop policy if exists "Users can submit their own support reports" on public.support_reports;
create policy "Users can submit their own support reports" on public.support_reports for insert to authenticated with check (auth.uid() = user_id);
drop policy if exists "Users can read their own support reports" on public.support_reports;
create policy "Users can read their own support reports" on public.support_reports for select to authenticated using (auth.uid() = user_id);
revoke all on public.support_reports from public, anon;
grant select, insert on public.support_reports to authenticated;
grant usage on schema public to authenticated;
