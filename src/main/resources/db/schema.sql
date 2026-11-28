-- Design to Cost — PostgreSQL schema (Draft 2: core costing workflow)
-- See schema_design.md for the plain-language explanation of each table.
-- Draft 2 fixes all 10 issues found in the Draft 1 audit (approvals history,
-- attachments, legacy IDs, free-text approver names, missing columns,
-- updated_at triggers, audit log, soft deletes). See schema_design.md's
-- "What changed from Draft 1" section for the full list.

CREATE EXTENSION IF NOT EXISTS pgcrypto; -- for gen_random_uuid()

-- ---------------------------------------------------------------------------
-- Generic "touch updated_at on every UPDATE" trigger (Fix 9). Attached to
-- every table below that has an updated_at column, so the app layer never
-- has to remember to set it by hand.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION set_updated_at() RETURNS TRIGGER AS $$
BEGIN
  NEW.updated_at = now();
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- ---------------------------------------------------------------------------
-- companies: one row per OEM company. On a single on-prem install there is
-- only ever one row here; every other table carries a company_id so the
-- schema needs no redesign if that ever changes.
-- ---------------------------------------------------------------------------
CREATE TABLE companies (
  company_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  name           TEXT NOT NULL,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- suppliers: Supplier DATA Base (pct_supplier_db)
-- ---------------------------------------------------------------------------
CREATE TABLE suppliers (
  supplier_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  company_id      UUID NOT NULL REFERENCES companies(company_id),
  legacy_id       TEXT,                 -- Fix 5: this row's old uid() string from localStorage, kept for one-time migration traceability
  supplier_code   TEXT NOT NULL,
  supplier_name   TEXT,
  gst_no          TEXT,
  address         TEXT,
  city            TEXT,
  state           TEXT,
  country         TEXT,
  pincode         TEXT,
  contact_person  TEXT,
  phone           TEXT,
  email           TEXT,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  deleted_at      TIMESTAMPTZ,          -- Fix 10: soft delete -- a supplier used on old costing lines is never hard-deleted
  UNIQUE (company_id, supplier_code),
  UNIQUE (company_id, legacy_id)
);
CREATE TRIGGER trg_suppliers_updated_at BEFORE UPDATE ON suppliers
  FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- ---------------------------------------------------------------------------
-- users: login accounts. password_hash, never the password itself.
-- ---------------------------------------------------------------------------
CREATE TABLE users (
  user_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  company_id     UUID NOT NULL REFERENCES companies(company_id),
  login_id       TEXT NOT NULL,          -- e.g. "Admin", or a supplier code
  display_name   TEXT,                   -- Fix 6: the free-text name this user types into approver-name boxes (approverName / curUser()) -- what actually gets stamped on an approval, not a guess derived from login_id
  password_hash  TEXT NOT NULL,
  user_level     TEXT,                   -- "4" etc. -- permission level
  is_admin       BOOLEAN NOT NULL DEFAULT false,
  user_type      TEXT NOT NULL,          -- 'admin' | 'internal' | 'supplier'
  supplier_id    UUID REFERENCES suppliers(supplier_id), -- set only for user_type='supplier'
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (company_id, login_id)
);

-- ---------------------------------------------------------------------------
-- materials: Material Master (rmt_material_master)
-- ---------------------------------------------------------------------------
CREATE TABLE materials (
  material_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  company_id        UUID NOT NULL REFERENCES companies(company_id),
  legacy_id         TEXT,                -- Fix 5
  rm_code           TEXT NOT NULL,        -- e.g. "STEMFEHROCOI1010"
  description       TEXT,
  category          TEXT,
  type_of_material  TEXT,
  type_code         TEXT,
  core_material     TEXT,
  core_code         TEXT,
  group_code        TEXT,
  dispatch_condition TEXT,
  dispatch_code     TEXT,
  rm_name           TEXT,
  sub_group_code    TEXT,
  number_code       INTEGER,
  uom               TEXT,
  density           NUMERIC(12,4),
  ghg_factor        NUMERIC(14,6),
  created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  deleted_at        TIMESTAMPTZ,          -- Fix 10
  UNIQUE (company_id, rm_code),
  UNIQUE (company_id, legacy_id)
);
CREATE TRIGGER trg_materials_updated_at BEFORE UPDATE ON materials
  FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- ---------------------------------------------------------------------------
-- costing_lines: unifies pct_should_cost / pct_rfq_cost / pct_project_cost
-- (SC_TABLE / SC_TABLE_RFQ, confirmed field-by-field against the real column
-- definitions -- Fix 7 adds the columns Draft 1 was missing: sr_no, density,
-- model_mix, sob, last_price/last_price_date/last_eff_date, next_cost_rev,
-- next_eff_date.)
-- ---------------------------------------------------------------------------
CREATE TYPE costing_register AS ENUM ('shouldcost', 'rfq', 'project');

CREATE TABLE costing_lines (
  costing_line_id   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  company_id        UUID NOT NULL REFERENCES companies(company_id),
  legacy_id         TEXT,                -- Fix 5: this row's old uid() string
  register          costing_register NOT NULL,
  material_id       UUID REFERENCES materials(material_id),
  supplier_id       UUID REFERENCES suppliers(supplier_id),
  sr_no             INTEGER,             -- Fix 7: "Material Sr.No" (srNo)
  group_label       TEXT,
  unit              TEXT,
  density           NUMERIC(12,4),       -- Fix 7
  model_mix         NUMERIC(8,4),        -- Fix 7: "Model MIX" (modelMix) -- calculated in the app, stored as of last save
  sob                NUMERIC(8,4),       -- Fix 7: "Supplier SOB %"
  qty_front_loader      NUMERIC(14,4),
  qty_top_loader        NUMERIC(14,4),
  qty_air_conditioner   NUMERIC(14,4),
  qty_refrigerator      NUMERIC(14,4),
  qty_cloth_dryer       NUMERIC(14,4),
  payment_term_type     TEXT,      -- 'days' | 'advance'
  payment_term_days     INTEGER,
  final_cost            NUMERIC(16,4),   -- "Part Price" / "Quoted Price" (finalCost)
  last_price             NUMERIC(16,4),  -- Fix 7 (lastPrice)
  last_price_date         DATE,          -- Fix 7 (lastPriceDate)
  last_eff_date            DATE,         -- Fix 7 (lastEffDate)
  next_cost_rev             DATE,        -- Fix 7 (nextCostRev)
  next_eff_date              DATE,       -- Fix 7 (nextEffDate)
  rfq_number            TEXT,
  rfq_group_id          TEXT,           -- Fix 5: real values look like "rg"+base36 timestamp+random, NOT a UUID -- was UUID in Draft 1
  rfq_issued            BOOLEAN NOT NULL DEFAULT false,
  rfq_received           BOOLEAN NOT NULL DEFAULT false,
  price_freq_label      TEXT,
  price_freq_days       INTEGER,
  created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
  deleted_at              TIMESTAMPTZ,  -- Fix 10
  UNIQUE (company_id, legacy_id)
);
CREATE INDEX idx_costing_lines_material ON costing_lines(material_id);
CREATE INDEX idx_costing_lines_supplier ON costing_lines(supplier_id);
CREATE INDEX idx_costing_lines_rfq_group ON costing_lines(rfq_group_id);
CREATE TRIGGER trg_costing_lines_updated_at BEFORE UPDATE ON costing_lines
  FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- ---------------------------------------------------------------------------
-- cost_breakdowns: one row per saved Cost Revision (or a Should be Cost
-- estimate, flagged is_should_cost = true)
-- ---------------------------------------------------------------------------
CREATE TABLE cost_breakdowns (
  cost_breakdown_id  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  legacy_id          TEXT,               -- Fix 5
  costing_line_id    UUID NOT NULL REFERENCES costing_lines(costing_line_id),
  is_should_cost     BOOLEAN NOT NULL DEFAULT false,
  revision_number    INTEGER,           -- null for a Should be Cost estimate
  gross_wt           NUMERIC(14,4),
  net_wt             NUMERIC(14,4),
  rm_rate            NUMERIC(16,4),
  net_rm_cost        NUMERIC(16,4),
  total              NUMERIC(16,4),
  saved_by           UUID REFERENCES users(user_id),
  saved_on           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_cost_breakdowns_line ON cost_breakdowns(costing_line_id);

-- ---------------------------------------------------------------------------
-- cost_breakdown_items: the cost-element rows inside one breakdown
-- (e.g. "1. Raw Material Cost", value, display order)
-- ---------------------------------------------------------------------------
CREATE TABLE cost_breakdown_items (
  cost_breakdown_item_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  cost_breakdown_id      UUID NOT NULL REFERENCES cost_breakdowns(cost_breakdown_id) ON DELETE CASCADE,
  label                  TEXT NOT NULL,
  value                  NUMERIC(16,4) NOT NULL,
  sort_order             INTEGER NOT NULL
);
CREATE INDEX idx_cost_breakdown_items_breakdown ON cost_breakdown_items(cost_breakdown_id);

-- ---------------------------------------------------------------------------
-- attachments (Fix 4): metadata for the four RFQ attachment fields
-- (attach3d / attach2d / attachTech / attachOther, from pct_rfq_attach_blobs
-- and scAttachBlobs()/scSaveAttachBlobs()). The actual file bytes are NOT
-- stored here -- storage_path points at the filesystem or object storage,
-- same reasoning as any file-upload feature: a database is a poor place to
-- keep binary blobs at scale.
-- ---------------------------------------------------------------------------
CREATE TABLE attachments (
  attachment_id   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  costing_line_id UUID NOT NULL REFERENCES costing_lines(costing_line_id) ON DELETE CASCADE,
  field_key       TEXT NOT NULL,        -- 'attach3d' | 'attach2d' | 'attachTech' | 'attachOther'
  file_name       TEXT NOT NULL,
  file_size       BIGINT,
  mime_type       TEXT,
  storage_path    TEXT NOT NULL,        -- where the bytes actually live (filesystem/object storage)
  legacy_blob_key TEXT,                 -- Fix 5: original "groupId::fieldKey" blobKey from pct_rfq_attach_blobs, kept for migration traceability
  uploaded_by     TEXT,                 -- free text, same reasoning as Fix 6 below
  uploaded_on     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_attachments_line ON attachments(costing_line_id);

-- ---------------------------------------------------------------------------
-- approval_chain_steps: configurable per-company approval chain
-- ("Costing Head" -> "Finance" -> "GM / Plant Head")
-- ---------------------------------------------------------------------------
CREATE TABLE approval_chain_steps (
  step_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  company_id    UUID NOT NULL REFERENCES companies(company_id),
  label         TEXT NOT NULL,
  sort_order    INTEGER NOT NULL
);

-- One shared action enum, since every approval chain in the app (Part Price
-- Approval, RM Costing Sheet approval, RM Price Approval) allows some form
-- of "Sent Back for Revision" alongside Approved/Rejected (Fix 2).
CREATE TYPE approval_action AS ENUM ('Approved', 'Rejected', 'Sent Back for Revision');

-- ---------------------------------------------------------------------------
-- approval_requests + approval_decisions (Fix 1, rebuilt from Draft 1):
-- unifies pct_part_approvals / pct_rfq_approvals / pct_project_approvals --
-- i.e. the real "7. Part Price Approval" screen, confirmed against
-- paRegister()/paDecide() in the source. This is the live, currently-used
-- approval mechanism for Should/Running Costing, RFQ and Project Costing
-- lines -- Draft 1 modeled this as a single current-status row per line,
-- which throws away the approval history (who approved level 1, when,
-- with what comment) the moment level 2 is decided. Real data needs one
-- row per submission (approval_requests) PLUS one row per level decision
-- (approval_decisions), matching the real rec + rec.history[] shape exactly.
-- ---------------------------------------------------------------------------
CREATE TABLE approval_requests (
  approval_request_id  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  legacy_id             TEXT,             -- Fix 5: the real paRegister row's own uid()
  costing_line_id       UUID NOT NULL REFERENCES costing_lines(costing_line_id),
  cost_breakdown_id     UUID REFERENCES cost_breakdowns(cost_breakdown_id), -- the specific cost/price revision this submission covers (kind+ri in the source)
  kind                  TEXT NOT NULL,    -- 'cost' | 'price' (which revision series this is)
  revision_label        TEXT,             -- e.g. "Cost Rev.01"
  status                TEXT NOT NULL DEFAULT 'Pending', -- 'Pending' | 'Approved' | 'Rejected'
  current_level         INTEGER NOT NULL DEFAULT 0,
  chain_length          INTEGER NOT NULL, -- how many levels this submission needs (snapshot at submit time)
  enabled               BOOLEAN NOT NULL DEFAULT true,   -- a submission can be disabled without deleting it
  batch_id              TEXT,             -- groups several lines submitted/decided together
  batch_supplier        TEXT,
  final_cost            NUMERIC(16,4),
  effective_date        DATE,
  submitted_by          TEXT,             -- Fix 6: free text (curUser()), not a required FK
  submitted_by_user_id  UUID REFERENCES users(user_id), -- optional link, once logins are wired up
  submitted_on          TIMESTAMPTZ NOT NULL DEFAULT now(),
  approved_on           TIMESTAMPTZ,
  snapshot              JSONB             -- frozen copy of the sheet + calc snapshot at submission (snap/sheet in the source) so the certificate never recomputes
);
CREATE INDEX idx_approval_requests_line ON approval_requests(costing_line_id);
CREATE INDEX idx_approval_requests_batch ON approval_requests(batch_id);

CREATE TABLE approval_decisions (
  approval_decision_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  approval_request_id  UUID NOT NULL REFERENCES approval_requests(approval_request_id) ON DELETE CASCADE,
  level                 INTEGER NOT NULL,
  decision               approval_action NOT NULL,
  decided_by              TEXT,          -- Fix 6: free text (curUser()), matches what the app actually captures
  decided_by_user_id       UUID REFERENCES users(user_id), -- optional link
  decided_on                TIMESTAMPTZ NOT NULL DEFAULT now(),
  comment                     TEXT       -- Fix 3
);
CREATE INDEX idx_approval_decisions_request ON approval_decisions(approval_request_id);

-- ---------------------------------------------------------------------------
-- master_costings: RM Base Rate revision-controlled structure templates
-- (rmt_master_costings). Its own approval chain (the RM Costing Sheet
-- "Approved"/"Rejected"/"Sent Back for Revision" flow, s.approvals[]) is
-- deferred to pass 2 along with the rest of the RMT structure detail --
-- flagged here rather than silently dropped, so it isn't mistaken for
-- "already covered". It will reuse the same approval_requests/
-- approval_decisions pattern above, pointed at master_costings instead of
-- costing_lines, when that pass is scoped.
-- ---------------------------------------------------------------------------
CREATE TABLE master_costings (
  master_costing_id  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  legacy_id            TEXT,             -- Fix 5
  material_id         UUID NOT NULL REFERENCES materials(material_id),
  revision_number      INTEGER NOT NULL,
  tax_percent           NUMERIC(6,3),
  structure_json         JSONB,   -- process steps / landed-cost items -- kept as JSON for now, second pass may normalize further
  created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
  deleted_at              TIMESTAMPTZ  -- Fix 10
);
CREATE INDEX idx_master_costings_material ON master_costings(material_id);

-- ---------------------------------------------------------------------------
-- price_revisions: lighter-weight price-only revisions (rmt_price_revisions)
-- ---------------------------------------------------------------------------
CREATE TABLE price_revisions (
  price_revision_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  legacy_id               TEXT,          -- Fix 5
  material_id             UUID NOT NULL REFERENCES materials(material_id),
  price_revision_number     INTEGER NOT NULL,
  rm_rate                    NUMERIC(16,4),
  forex_rate                  NUMERIC(16,6),
  effective_date               DATE,
  created_at                    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_price_revisions_material ON price_revisions(material_id);

-- ---------------------------------------------------------------------------
-- price_approvals: RM price proposals awaiting approval (rmt_price_approvals,
-- the "6. RM Price Approval" screen). Confirmed against the real
-- pushApproval()/paDecide()-equivalent code (levelHistory[], currentLevel,
-- priorRejectionReason/priorRejectionLevel): like Part Price Approval, this
-- is a multi-level chain with a resubmit-after-rejection flow, not a single
-- status row -- rebuilt the same way as approval_requests/approval_decisions
-- above (Fix 1's fix applies here too, since Draft 1 made the same mistake
-- in this table).
-- ---------------------------------------------------------------------------
CREATE TABLE price_approvals (
  price_approval_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  legacy_id               TEXT,          -- Fix 5
  material_id              UUID NOT NULL REFERENCES materials(material_id),
  cost_revision_id          UUID REFERENCES master_costings(master_costing_id),
  price_revision_id          UUID REFERENCES price_revisions(price_revision_id),
  costing_month                DATE,
  proposed_rate                  NUMERIC(16,4),
  status                          TEXT NOT NULL DEFAULT 'Pending', -- 'Pending' | 'Approved' | 'Rejected'
  current_level                    INTEGER NOT NULL DEFAULT 1,
  chain_length                      INTEGER NOT NULL DEFAULT 4,
  prior_rejection_reason              TEXT,      -- carried forward from the last rejection, shown on resubmission
  prior_rejection_level                INTEGER,
  submitted_by                          TEXT,     -- Fix 6: free text (currentUserId())
  submitted_by_user_id                   UUID REFERENCES users(user_id),
  submitted_on                            TIMESTAMPTZ NOT NULL DEFAULT now(),
  breakdown_snapshot                       JSONB, -- frozen cost-structure snapshot at submission time
  created_at                                TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_price_approvals_material ON price_approvals(material_id);

CREATE TABLE price_approval_decisions (
  price_approval_decision_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  price_approval_id           UUID NOT NULL REFERENCES price_approvals(price_approval_id) ON DELETE CASCADE,
  level                         INTEGER NOT NULL,
  decision                       approval_action NOT NULL,
  decided_by                      TEXT,          -- Fix 6
  decided_by_user_id               UUID REFERENCES users(user_id),
  decided_on                        TIMESTAMPTZ NOT NULL DEFAULT now(),
  comment                            TEXT        -- Fix 3
);
CREATE INDEX idx_price_approval_decisions_request ON price_approval_decisions(price_approval_id);

-- ---------------------------------------------------------------------------
-- live_rates: the approved RM rate per material per month (rmt_liverate_values,
-- previously nested as values[rmCode][month] -- one row per material/month here)
-- ---------------------------------------------------------------------------
CREATE TABLE live_rates (
  live_rate_id   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  material_id      UUID NOT NULL REFERENCES materials(material_id),
  rate_month        DATE NOT NULL,   -- first-of-month
  rate                NUMERIC(16,4) NOT NULL,
  UNIQUE (material_id, rate_month)
);

-- ---------------------------------------------------------------------------
-- forex_history: monthly forex rates (rmt_forex_history)
-- ---------------------------------------------------------------------------
CREATE TABLE forex_history (
  forex_history_id  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  company_id           UUID NOT NULL REFERENCES companies(company_id),
  currency_pair          TEXT NOT NULL,   -- e.g. "USD/INR"
  rate_month              DATE NOT NULL,
  rate                       NUMERIC(16,6) NOT NULL,
  UNIQUE (company_id, currency_pair, rate_month)
);

-- ---------------------------------------------------------------------------
-- pct_parts (legacy "4. Part Costing" module, Fix 8): confirmed via
-- savePart()/loadPart()/deletePart() and the earlier project note that this
-- tab was removed and replaced by Project Costing (tab 6, which costing_lines
-- + cost_breakdowns already cover). No table is created for it -- it is
-- treated as dead/superseded functionality with nothing left to migrate.
-- If Amit has old pct_parts data he still wants preserved, say so and a
-- one-off migration (parts -> costing_lines register='project') can be
-- written; until then this is a documented decision, not an oversight.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- audit_log (Fix 10): a generic, app-level change history mirroring
-- dtc_dev_change_history -- every INSERT/UPDATE/DELETE the backend performs
-- on a tracked table gets one row here. This is written by the application
-- layer (not a database trigger), so it can capture who made the change
-- (the logged-in user) alongside what changed.
-- ---------------------------------------------------------------------------
CREATE TABLE audit_log (
  audit_log_id   BIGSERIAL PRIMARY KEY,
  company_id     UUID NOT NULL REFERENCES companies(company_id),
  table_name     TEXT NOT NULL,
  record_id      UUID NOT NULL,
  action         TEXT NOT NULL,     -- 'INSERT' | 'UPDATE' | 'DELETE'
  changed_by     TEXT,              -- free text, matches curUser()/currentUserId()
  changed_by_user_id UUID REFERENCES users(user_id),
  changed_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  old_data       JSONB,
  new_data       JSONB
);
CREATE INDEX idx_audit_log_record ON audit_log(table_name, record_id);
CREATE INDEX idx_audit_log_company_time ON audit_log(company_id, changed_at);
