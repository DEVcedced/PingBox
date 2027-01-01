alter table public.support_reports
  add column if not exists email_sending_at timestamptz;

drop policy if exists "Users can read their own support reports" on public.support_reports;
create policy "Users can read their own support reports"
  on public.support_reports
  for select
  to authenticated
  using ((select auth.uid()) = user_id);

drop policy if exists "Users can submit their own support reports" on public.support_reports;
create policy "Users can submit their own support reports"
  on public.support_reports
  for insert
  to authenticated
  with check ((select auth.uid()) = user_id);
