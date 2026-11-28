-- 001: Material Master sync (2026-09-27)
-- The app's Material Master rows carry many more fields than the typed
-- columns above (rmShortCode, supplier, supplierCode, status, approval
-- history, per-product quantities, model mix, ...). row_data keeps the
-- COMPLETE row exactly as the app stores it, so pulling it back on another
-- computer loses nothing; the typed columns stay filled for reporting.
-- JSON, not JSONB, on purpose: JSONB re-orders the fields inside each row,
-- so a row would come back "different" from what the app saved.
-- sort_order keeps the list in the same order the app shows it.
ALTER TABLE materials ADD COLUMN IF NOT EXISTS row_data JSON;
ALTER TABLE materials ADD COLUMN IF NOT EXISTS sort_order INTEGER;
