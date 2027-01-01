ALTER TABLE public.support_reports
  ADD COLUMN IF NOT EXISTS email_sent_at timestamptz;
