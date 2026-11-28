-- 004: numbers handed out by the server (Stage M, 2026-10-17)
-- The last Price Revision / Cost Revision / RM short code / RFQ number issued, per company,
-- so a number given to one browser is never given to another (see NumberService).
CREATE TABLE IF NOT EXISTS workflow_counters (
  company_id  UUID NOT NULL REFERENCES companies(company_id),
  name        TEXT NOT NULL,
  value       BIGINT NOT NULL,
  updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (company_id, name)
);
