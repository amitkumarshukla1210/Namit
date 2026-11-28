-- 003: the database is the master copy (Stage K, 2026-10-17)
-- Every record gets a version (raised whenever its content or deletion
-- changes), the user who last changed it, and a change number taken from one
-- sequence, so a browser can ask "what changed since number N" and a save
-- based on an older version of a record can be refused instead of silently
-- overwriting someone else's change. Existing rows start at version 1.
CREATE SEQUENCE IF NOT EXISTS app_records_change_seq;
ALTER TABLE app_records ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 1;
ALTER TABLE app_records ADD COLUMN IF NOT EXISTS updated_by TEXT;
ALTER TABLE app_records ADD COLUMN IF NOT EXISTS change_seq BIGINT;
UPDATE app_records SET change_seq = nextval('app_records_change_seq') WHERE change_seq IS NULL;
ALTER TABLE app_records ALTER COLUMN change_seq SET DEFAULT nextval('app_records_change_seq');
ALTER TABLE app_records ALTER COLUMN change_seq SET NOT NULL;
CREATE INDEX IF NOT EXISTS app_records_change_seq_idx ON app_records (company_id, change_seq);

CREATE OR REPLACE FUNCTION app_records_versioning() RETURNS TRIGGER AS $$
BEGIN
  NEW.change_seq = nextval('app_records_change_seq');
  IF TG_OP = 'UPDATE' THEN
    IF NEW.row_data::text IS DISTINCT FROM OLD.row_data::text OR NEW.deleted_at IS DISTINCT FROM OLD.deleted_at THEN
      NEW.version = OLD.version + 1;
    ELSE
      NEW.version = OLD.version;   -- only the list order moved
    END IF;
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;
DROP TRIGGER IF EXISTS trg_app_records_versioning ON app_records;
CREATE TRIGGER trg_app_records_versioning BEFORE INSERT OR UPDATE ON app_records
  FOR EACH ROW EXECUTE FUNCTION app_records_versioning();
