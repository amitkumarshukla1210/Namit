-- 002: generic record store for app lists synced from the browser (2026-09-27)
-- One row per app record (a Cost Revision, a Price Revision, a Price Approval,
-- ...), grouped by `collection` (the app's own list name, e.g.
-- 'rmt_price_approvals') and keyed by the record's own id from the app.
-- row_data is the COMPLETE record exactly as the app saved it (JSON, not
-- JSONB, so field order and number text are kept byte-for-byte).
-- Deleting in the app only marks deleted_at here -- the record is kept.
CREATE TABLE IF NOT EXISTS app_records (
  company_id  UUID NOT NULL REFERENCES companies(company_id),
  collection  TEXT NOT NULL,
  record_key  TEXT NOT NULL,
  row_data    JSON NOT NULL,
  sort_order  INTEGER,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  deleted_at  TIMESTAMPTZ,
  PRIMARY KEY (company_id, collection, record_key)
);
DROP TRIGGER IF EXISTS trg_app_records_updated_at ON app_records;
CREATE TRIGGER trg_app_records_updated_at BEFORE UPDATE ON app_records
  FOR EACH ROW EXECUTE FUNCTION set_updated_at();
