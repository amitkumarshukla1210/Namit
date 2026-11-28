# Design to Cost — Spring Boot backend (Milestone 1)

This folder holds a Java (Spring Boot 3, Java 21) version of the Node backend in
`D:\Project\Software\Database\backend\backend`. In Milestone 1 it does exactly
what the Node server does, with the same addresses (`/api/...`), the same
PostgreSQL tables and the same login tokens. The HTML app does not change.

Both servers can run at the same time against the one database: Node stays on
port 4000 (and the Cloudflare tunnel keeps pointing at it), and Spring Boot runs on
port 8080 for testing. A login token from one server also works on the other.

## Settings

Nothing secret is stored in this folder. On start, the Spring Boot server reads
the Node backend's own `.env` file (`PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`,
`PGPASSWORD`, `JWT_SECRET`, `JWT_EXPIRES_IN`, `BOOTSTRAP_*`, `ATTACHMENTS_DIR`,
`APP_HTML`, `OVERVIEW_VIDEO`) using the same rules as Node's `dotenv` package.
Windows environment variables still take priority, as they do with Node.

| Setting | Default | Meaning |
|---|---|---|
| `DTC_BACKEND_DIR` | `D:/Project/Software/Database/backend/backend` | Node backend folder (its `.env` and `db\` SQL files) |
| `DTC_ENV_FILE` | `<DTC_BACKEND_DIR>\.env` | Use a different settings file |
| `DTC_PORT` | `8080` | Port for this server |
| `DTC_JAVA_HOME` | newest `C:\Program Files\Eclipse Adoptium\jdk-21*` | Java used by the scripts |

## Build and run

1. Double-click `build.cmd`. The first time, it downloads Maven and the Spring Boot
   libraries, which takes a few minutes. It ends with `BUILD OK`.
2. Double-click `start-springboot.cmd`. The window prints
   `Design to Cost (Spring Boot) listening on http://localhost:8080`.
3. Open http://localhost:8080 and sign in as usual.

On start it does the same work as `server.js`: it waits for PostgreSQL,
applies any new `db\migrations\*.sql` files (read from the Node backend
folder, so both servers share one set of migrations), and creates the first
company and admin only if the database is empty.

## How it is built

`src/main/java/com/dtc/core` holds plain Java: the SQL from the Node routes,
the login token code, and JavaScript's own rules for `||`, `String()`,
`Number()` and `JSON.stringify`. With these rules, stored records match the
Node server's byte for byte. `src/main/java/com/dtc/web` is the thin Spring
layer: controllers, the login check, CORS and error replies.

## Checked before hand-over

- **API responses:** 178 API requests were sent to both the Node backend and this
  code. Every status code and response body matched.
- **Stored data:** the stored rows and the database schema were identical.
- **Browser test:** the real HTML signed in through its own login screen and
  synced a full backup of 2,277 records. An empty browser then pulled them all
  back. The results were the same on both servers.
- **Shared database:** login tokens, settings parsing and number formatting were
  checked to be compatible between the two servers.

## Milestone 2: costing formulas on the server (in progress)

The Part Cost engine (the costing sheet's `calcAll`) is being rewritten in Java
in `src/main/java/com/dtc/core/costing`, one stage at a time. Each stage must
pass an audit before the next one starts: the browser's own engine and the
Java engine cost every saved sheet, plus 1,500 seeded stress variants, and
must agree to the last digit, line by line. All eight stages have passed, and
the page is now being switched over to the server, screen by screen (see
"Switch-over" below); each screen's formulas are removed from the page once it
gets its figures from the server.

| Stage | Cost head | Status |
|---|---|---|
| 1 | Raw Material (RM lines, shapes, density, SOB rates, scrap, casting melt, wire harness) | Java done, audited |
| 2 | BOP (local, import with forex, approved), BOM child parts (wire / parts), assembly components | Java done, audited |
| 3 | Process (standard, special, outsource, other operations, set-up, shortcut modes) | Java done, audited |
| 4 | Packing and freight (one or two legs), rejection, tool amortization | Java done, audited |
| 5 | Finance, overhead and profit; Subtotal and Total Part Cost | Java done, audited |
| 6 | GHG footprint (raw material, BOM, BOP, process, packing & freight, rejection) | Java done, audited |
| 7 | Approval impact: price move split (commodity / forex / sourcing / design) and product BOM cost old vs new | Java done, audited |
| 8 | RM price move split: "7. RM Base Rate (Live / Current)" Impact columns, RM approval certificates, "8. Product Report" | Java done, audited |

The API (sign-in required) is:

- `POST /api/costing/part-cost` with `{ "sheet": {...}, "register": "shouldcost" }`
  (the page adds `"otherPasses": 1`, `"refHash"` / `"ref"` and `"summaryFxRate"`, see the switch-over below)
- `POST /api/costing/rm-rows` with `{ "rows": [...] }` (the RM table's line figures)
- `POST /api/costing/part-cost/batch` with `{ "sheets": [...], "register": "shouldcost" }`

`register` (`shouldcost`, `rfq` or `project`) says which approval register the
"Approved BOP" lines read their rate from, the same as the tab the sheet is on.

The answer carries `total` (Total Part Cost), `subtotal`, the cost heads as the
Cost Summary lists them (`headMaterial`, `headBop`, `headProcess`, `headPacking`,
`headRejection`, `headTool`, `headFinance`) and each stage's own break-up
(`rawMaterial`, `bopBom`, `process`, `packing`, `rejection`, `tools`, `finance`),
and `ghg`: the footprint in kg CO2e per part (`total`, `perKg`, each head, and
`tables` with every line). `ghg` is `null` on a sheet where the app itself
shows no GHG (its GHG step fails on that sheet); the cost is unaffected.

- `POST /api/costing/approval-impact` with `{ "register": "shouldcost", "ids": [...] }`
  (ids optional: all approvals on the register). For each approval:
  `split` -- the move from the line's previous approval split into
  `commodity`, `forex`, `sourcing`, `design` (they add up to `total`), or
  `null` when there is no earlier approval; and `bom` -- the product rows
  (`label`, `oldV`, `newV`) behind the "Product BOM Cost - Old vs New" chart.

- `POST /api/rm/latest-impact` with `{ "rmCodes": [...] }` (optional): for each
  RM costing line, the split of its latest approved price move
  (`commodity`, `forex`, `sourcing`, `design`), or `null` with fewer than two
  approved revisions.
- `POST /api/rm/approval-impact` with `{ "ids": [...] }` (optional): for each RM
  price approval, the split behind its certificate (`supported`, `step`) or
  the reason there is none.
- `POST /api/rm/product-report` with `{ "productKey": "qtyFrontLoader", "from":
  "2025-01", "to": "2026-06", "mode": "cost", "filters": { "suppliers": [...],
  "rmNames": [...] } }`: the "8. Product Report" bridge (Base, the four heads,
  Final, every RM line) and the trend value for every month.

The Commodity & Forex dashboard that read an uploaded Excel workbook is not
ported: its loader was taken off the Home page (2026-10-02) and nothing calls it.

GHG notes:

- The one-time GHG defaults the app fills into the reference lists (trip
  distance and km per litre, packaging weights and materials, diesel and gas
  lines in Power & Fuel) are filled in the same way by the server when the
  database does not yet have them (no `pct_ghg_seed_v1` marker).
- The Material Master is read as stored. (The app replaces a Material Master
  saved before its built-in version with its built-in list on opening; that
  list then reaches the database, so the server sees it too.)

Reference lists (material master, RM registers, wire masters, BOP price lists,
forex, approvals, machine hour rates, labour wages, bag / bin / pallet / trolley
libraries, transport routes, power & fuel, Machine Master, MHR standards, the
costing lines of each register, machine BOM, yearly plan) are read from
the shared database. A request may also send its own `"ref"`; the audit does
this so that both engines see identical inputs.

### Switch-over, Stage A: the Part Cost sheet (2026-10-12)

The Part Cost sheet in `Design to Cost.html` no longer works anything out
itself. Each time the sheet is drawn or changed, the page sends the sheet to
`POST /api/costing/part-cost` and prints what comes back: every line cost,
weight, rate, section total, the Cost Summary, the Total Part Cost, the
other-currency figure and the GHG tables. The page's costing formulas
(`calcAll`'s arithmetic, `rmEffectiveRates`, `castWeights`, the melt rate and
scrap rate, `pkComputeLeg`, `toolCostPerPart`, `bomLineCost` and the wire
weights, `bopImportCalc` on the sheet, `pctGhgCompute` and its helpers) are
removed from it.

- **The page's own data.** The page sends its current reference lists with the
  sheet, so an edit that has not reached the database yet is still costed
  correctly. Each list is sent by fingerprint (`refHash`), and its text
  (`ref`) only when it has changed. The server keeps the last few versions of
  each list per company. If it does not hold a list (for example after a
  restart), it answers `{ "needRef": [...] }` and the page sends that list.
- **Write-backs.** For the sheet on screen (`"otherPasses": 1`), the answer
  also carries `writeBack`: each casting line's melt scrap rate, and the Other
  Operations figures that the sheet keeps. If the page shows the total in
  another currency, it also carries `perCurrency`, when sent `summaryFxRate`.
- **The RM lines' own figures.** `POST /api/costing/rm-rows` with
  `{ "rows": [...] }` returns, for each RM line, what the Raw Material table
  shows:
  - the casting A / B / C weights;
  - the melt rate and blended scrap rate;
  - the Mix Ratio and SOB × Mix Ratio totals, and each melt line's share;
  - each supplier line's scrap credit per kg.
- **A sheet that cannot be costed** (the server refuses it, as the page itself
  did) is answered with `ok: false`, the reason, and `display`: the BOM and
  Import BOP lines' own figures, so those tables are still filled in. The
  Cost Summary shows the reason.
- **The page must be opened from the server:** http://localhost:8080 (or the
  public address). Opened as a file, it cannot reach the server, and the sheet
  shows "The costing server could not be reached" where the total is.

Checked before hand-over: every saved sheet and the seeded stress variants
were opened in the page before the switch and in the page after it, with the
same data. Then edits were made the way the sheet's boxes make them. The two
pages had to agree exactly on:

- the text on screen;
- the markup;
- every box;
- the figures the sheet keeps (`PC._calc`);
- the sheet as left behind.

See `audit\Audit_Switch_A_PartCostSheet.xlsx`.

### Switch-over, Stage B: approval impact (2026-10-14)

The approval certificates and "8. Part / Material Rate" now get these figures
from `POST /api/costing/approval-impact`:

- the price move split (Commodity / Forex / Sourcing / Design);
- the "Product BOM Cost - Old vs New" chart.

The page sends `"what": "split"` or `"what": "bom"`, along with its own
reference lists (`refHash` / `ref`, as for the sheet). These include the
register's costing lines, machine BOM and yearly plan. The split for every
approval still waiting is asked for in one call. The page's own step engine is
removed: `pctImpactStep`, the four `pctTake*` steps and `pctCalcHeads`, along
with the product impact arithmetic.

Checked before hand-over: every approval on the saved register and on
synthetic approval chains, in the original page and in the switched page. The
two pages had to agree exactly on:

- the split;
- the product chart;
- the whole certificate;
- the tab 8 table.

See `audit\Audit_Switch_B_ApprovalImpact.xlsx`.

### Switch-over, Stage C: RM price move screens (2026-10-15)

The Raw Material Tracker's RM price move screens now get their figures from
Spring Boot. They send their own RM registers with each call (material master,
SAP list, cost revisions, price revisions, price approvals, forex history), by
fingerprint, as above.

- **"7. RM Base Rate (Live / Current)".** The Impact columns show the latest
  move of each RM costing line, and the history rows and Excel export show
  every earlier approved move. One call:
  `POST /api/rm/latest-impact { "history": true }`. Each line now also
  carries `history: { priceRevId: split }`.
- **RM price approval certificate.** The split comes from
  `POST /api/rm/approval-impact { "records": [ the approval ] }`. The record
  itself is sent, so a submission still being reviewed is split too.
- **"8. Product Report".** The bridge and the trend come from
  `POST /api/rm/product-report`.

The page's `rmtProductBridgeBetween` is removed. The page's own RM split
engine (`rmtWaterfallStep` and its helpers) stays for now, because
"9. BOM Cost" still uses it, and that screen was not part of the 8 audited
stages.

Checked before hand-over, the original page and the switched page on the
saved data, 8 seeded variants of the RM data and an Import Group set. They had
to agree exactly on:

- every latest split and earlier move;
- every certificate's split and whole paper;
- the 7. table data;
- the 8. Product Report for many choices.

See `audit\Audit_Switch_C_RM_PriceMove.xlsx`.

### Switch-over, Stage D: "8. BOM Cost" (2026-10-15)

The BOM Cost table on the Raw Material Tracker's tab 8 (called "9. BOM Cost"
in older notes) now gets its figures from Spring Boot, with one call:
`POST /api/rm/bom-cost { "today": "YYYY-MM", "ghg": [ factor per line ] }`,
sending the same RM registers as Stage C, by fingerprint.

For every RM costing line and every month the server returns:

- the approved price in force, carried forward through months with no new
  approval, and its effective date;
- the Commodity / Forex / Sourcing / Design split in the month a new approval
  takes effect;
- per product, the BOM cost (price x Supplier SOB x Model Mix x BOM Qty) and the
  GHG (GHG factor x the same weighting).

The month range runs from the first approval to the later of the last approval
and the page's own current month (`today`), as before. The GHG factor of each
line is the one "5. Costing of RM" shows (typed on the row, else the reference
table); the page sends it, in line order, so the reference table is not copied
into Java. The page keeps the identity columns (RM No., density, supplier
code), the filters and the KPI card sums of the rows on screen.

The page's own RM split engine is now removed: `rmtWaterfallStep`,
`rmtGroupedWaterfallStep`, `rmtGroupedWaterfallCompute`, `rmtWaterfallCompute`,
`rmtFrozenSheetForEntry`, `rmtLiveFinalCostForEntry`, `rmtBomCostStep`,
`rmtBomCostMonthRange` and the unused `rmtProductLandedCostAsOf`.

Checked before hand-over: the original page and the switched page on the saved
data (with today's month, a month inside the data and a month in 2028) and on
seeded variants of the RM data, GHG factors and SAP supplier register, plus an
Import Group set. They had to agree exactly on every table row, the Excel
export values, the table, headers, KPI cards and row count on screen under
several filters, and the filter lists. See
`audit\Audit_Switch_D_BOM_Cost.xlsx`.

### Stage F: waterfall bars, chart labels, certificate product impact (2026-10-15)

- **"New RM lines" bar on the waterfalls** of "8. BOM Cost" (Product, Supplier
  and RM price) and the hidden Product Report tab. An RM line with no approved
  price yet in the From month is not in Base Cost but is in Final Cost; it now
  gets its own bar right after Base, at its first approved price x its weight,
  (the lines are in the BOM Cost table below the charts). The server's bridge returns
  `newLines` (and `newContribution` per line). When the split does not explain
  all of Final (the certificates' own Final Cost differs from what their frozen
  sheets add up to) an **"Other"** bar shows the rest (`other`); on consistent
  data it is zero and not shown. The bars now always add up from Base to Final.
- **Chart value labels on the approval certificates** (RM and Part) stay inside
  the plot area: a label that would sit on the y-axis figures or run off the
  right edge is moved to the other side of its point or slid in; one that would
  fall below the x-axis goes above its point; two labels on top of each other
  are separated where there is room. Page only (`paKeepInPlot`,
  `paUntangleLabels`).
- **RM price approval certificate, product impact table and Old vs New bar
  chart** from `POST /api/rm/approval-bom { "records": [ the approval ] }`:
  Old and New BOM cost per product (Supplier SOB x Model Mix x BOM Qty x Price,
  over every line of the request).

See `audit\Audit_Switch_F_Waterfall_Labels_Certificate.xlsx`.

### Switch-over, Stage E: "5. Costing of RM" (2026-10-15)

The RM costing sheet's figures come from Spring Boot, `POST /api/rm/sheet`,
reading the page's Reference Data (daily RM rates, material rate history, forex
history -- two new keys in `RefData.KEYS`) by fingerprint:

- `op: "compute"` -- computeSheet: the local INR sheet and the Import Group
  sheet (each group's Price Master rate pull, RM / process / other / CIF /
  landed / discount-premium, Part 2), with the rate pull written back onto the
  page's own lines;
- `op: "multi"` -- the full breakdown's multi-currency costing;
- `op: "refresh"` -- the Price Master rate pull of a cost revision or an Import
  Group (material, unit, day-weighted average rate);
- `op: "range"` -- the day-weighted average of a rate series over a window
  (`rmtPmComputeRange`), used wherever the page prices a window.

New Java: `RmSheetEngine`. The page keeps the Price Master line upkeep (pairing
lines, dates) and removes `rmtComputeSheetGrouped`, `rmtComputeSheetLocalInr`,
`rmtComputeImportGroup`, `rmtPmWeightedAvg`, `rmtCostLineBase`,
`rmtEffectiveLineCurrency` and the unused `rmtComputeSheetLegacy`,
`rmtPmCompute`, `rmtPmSpot`.

See `audit\Audit_Switch_E_RM_Costing_Sheet.xlsx`.

### Switch-over, Stage G: the cost revision editor's line cells (2026-10-16)

The per-line cells of the cost revision editor (Price Master rate, unit, unit
factor, rate after delta, line value, INR value and the Import Group foreign
currency preview) come from `POST /api/rm/sheet` with `op: "lines"`:
`{ rows: [ per Price Master line ], groups: [ { gi, rows: [...] } ] }`
(`RmSheetEngine.lines`). The page no longer works out any figure on that
screen; `rmtEffectiveLineUnitFactor` is removed.

See `audit\Audit_Switch_G_H_Editor_Lines_Master_Calculators.xlsx`.

### Switch-over, Stage H: the master-data calculators (2026-10-16)

`POST /api/master/calc { op, rows }` (new Java: `MasterCalcEngine`):

- `op: "labour"` -- labour wage: CTC (day wage x 25 x 1.2) and rate per hour;
- `op: "copper"` -- copper wire: area, weight, cost per km and per metre;
- `op: "pvc"` -- PVC insulation: overall OD, area, weight, cost per km and per metre;
- `op: "grade"` -- wire grade: copper + PVC + other + scrap per metre (reads the
  copper and PVC masters by fingerprint);
- `op: "mhr"` -- Machine Hour Rate: production and set-up build-up lines,
  working hours, the stated (Direct) rates (reads the plant MHR standards).

The page asks once per row and sends the rest of the same list along, and keeps
the answers until the row or the lists it reads change. The page functions keep
their names (`labourWageCalc`, `computeCopperWireRow`, `computePvcInsRow`,
`computeWireGradeCost`, `computeMachineMHR`) and now call the server.

See `audit\Audit_Switch_G_H_Editor_Lines_Master_Calculators.xlsx`.

### Switch-over, Stage I: register and certificate figures (2026-10-17)

- RM side, `POST /api/rm/sheet`: `op: "lineRate"` (a line's base + Delta -- the RM price a
  Direct line records on its price revision, and every rate shown in a breakdown) and
  `op: "breakdown"` (`{ rmLines, otherLines, landedLines, exWorksCost, cifInrPerKg }` -> each RM
  line's rate and Net Value, each Other / Landed line's amount) for the RM certificate, its
  Excel download and the full / live breakdown views.
- Part side, new `POST /api/costing/figures { op, rows }` (new Java: `FiguresEngine`):
  `snapPart` (a submission frozen per kg, read per part), `certBop` (certificate BOP Total
  Value), `importCalc` (Import BOP landed rate on the certificate), `perKg` and `bomProduct`
  (tab 8 rate per kg and BOM cost per product), `partGhg` (tab 8 GHG per kg).

### Switch-over, Stage J: the rest of the business figures (2026-10-17)

- RM side, `POST /api/rm/sheet`: `discPrem` (Discount / Premium amount), `rollRates` (a new
  cost revision: each Direct line's Delta and the Discount / Premium folded into the base
  rates -- the page writes the answer back onto its lines), `monthAvg` (Reference Data month
  rate), `usageTimesRate` (the older costing sheet and its CSV), `change` (review popup price
  change and %).
- Part side, `POST /api/costing/figures`: `freezeRate` (RM rate per kg frozen with a revision),
  `headMaterial` (material head of a legacy snapshot), `share` (RFQ analysis), `installCost`
  (machine form), `modelMix` / `mbModelMix`,
  `ghgLib` / `ghgElec` / `ghgKw` (GHG library columns, MHR and machine GHG per hour), and the
  gap analysis (`gapShare`, `gapBom`, `gapTop`, `gapPct`, `gapQty`, `diff`).

See `audit\Audit_Switch_I_J_Register_Certificate_Remaining.xlsx`.

Still in the page (presentation only, no business rule): differences between two figures
the server already gave that are shown side by side (New - Old on review and certificate
screens, Old vs New rows), chart scaling and label placement, percent formatting for Excel,
file sizes, dates and screen layout.

## Stage K: the database is the master copy (2026-10-17)

Until now every browser kept its own copy of the data and merged it with the database
when it connected ("the latest edit wins"). From Stage K the company database is the one
true copy, and a browser's storage is only a working cache of it.

- **Opening the page (signed in)** loads everything from the database. If the database
  differs from the browser's cache, the cache is replaced and the page reloads once.
- **Every save** goes to the database half a second later. Each record carries the version
  it was loaded at. If someone else saved that same record in the meantime, the database
  refuses the save (nothing is overwritten) and a box says who changed it: click
  **Refresh**, then make the change again. Different records, even in the same list, never
  block each other. Items stored whole (settings, rate tables, users, ...) count as one record.
- **Every 15 seconds** the page asks whether anyone else has saved something. If so, a
  banner says "Updated by X -- Refresh". Nothing changes on screen until Refresh.
- **Read-only** when the page is not connected (not signed in to the database, sign-in
  expired, or the server can't be reached): everything can be viewed, and a save is
  refused with a "NOT SAVED" note. When the server comes back the page reconnects by itself.
- **A save waiting when the page is closed** is sent on the way out. If that fails, it is
  sent the next time the page opens -- unless someone else changed that record in the
  meantime: then their version is kept and the page says so.
- **Restore from Backup** (Admin) now needs the connection: the restored items replace the
  database's copy (a restored list replaces the database's list exactly).
- **First open of this version on each computer:** the earlier merge runs once more, so
  nothing saved only in that browser is lost; after that the database is the master.
- Opened as a file (double-click), the page talks to `http://localhost:8080` (Spring Boot).
  The Node server is retired: it does not have the new save addresses, so a page opened
  through it stays read-only.

Server side: migration `003_record_versions.sql` adds `version`, `updated_by` and a change
number (`change_seq`) to `app_records`, kept by a database trigger. New addresses:

| Address | What it does |
|---|---|
| `GET /api/records/state` | everything (live records, and the keys of deleted ones), with versions and the latest change number |
| `GET /api/records/changes?since=N` | records changed after change number N (who, version; deleted ones included) |
| `PUT /api/records/{list}/commit` | `{upserts:[{key,data,base}], deletes:[{key,base}], order?}` -- refused with 409 and the current copies if any record's version is not `base`; `force` / `replaceAll` (Admin only) for Restore from Backup |

Saves of one company are made one after another (a database lock), so the change numbers
follow the order of the saves.

Known: the first time a screen opens after an update it may run a one-time upgrade of its
data (for example the GHG seed of the packing tables). If two people open that screen for
the first time at the same moment, before either has refreshed, the second gets the
"not saved -- Refresh" box for that table. Nothing is lost; Refresh shows the upgraded data.

See `audit\Audit_Stage_K_Database_Master.xlsx`.

## Stage L: approval decisions on the server (2026-10-17)

Approving and rejecting no longer happens inside the browser. Each decision is one request to
the server, which:

- works out **who is asking from the login** (not from the browser) and checks the approval
  right in Admin > Level Permissions: "Approval - Raw Material Costing" for RM decisions,
  "Approval - Part Costing" for part decisions. Admins always may; suppliers never may.
  **A different person at each level** (Amit's choice): whoever submitted a request, or signed
  an earlier level of it, cannot approve it. An Admin may, after confirming "Approve anyway as
  Admin?" -- that signature is marked `adminOverride` on the record. Rejecting is open to anyone
  with the right (a submitter may withdraw their own request).
- checks the request is **still waiting at the level the screen showed**. If someone else
  decided it first, nothing is saved and the page says so and offers to load the latest.
- makes **every change the decision brings in one database transaction**: the approval and its
  level history, the price revision, the costing's approved snapshot (Last Price Rev /
  Effective Date / Final Cost), the SAP register, the reference data (forex / base material),
  provisional certificates, and for parts the revision status, last price and dates. A
  multi-line request is decided for all its lines together.
- issues the **certificate number once, at final approval, and keeps it** on the record
  (same format as before). Requests approved earlier keep the number they showed; it is now
  kept too, the first time the approval list is opened. Part certificates use one running
  number across Should / Running, RFQ and Project Costing.

| Address | Decides |
|---|---|
| `POST /api/workflow/rm/decide` | 6. RM Price Approval: cost + price, multi-line, provisional, reference data change, new SAP RM code, older sheet prices |
| `POST /api/workflow/rmcode/decide` | RM Code Development (approve / reject / send for correction) |
| `POST /api/workflow/part/decide` | 7. Part Price Approval |

The certificates now show **the person who actually approved each level and the date**, in
place of the fixed sample names.

Also fixed: the Should Cost figures of tab 4 are worked out in the background a line at a time.
If RM data changed while that run was going, a line could keep a figure from before the
change. The run now starts again whenever the RM data changes under it.

**Plain saves cannot change an approval.** In the approval lists (`rmt_price_approvals`,
`pct_part_approvals`, `pct_project_approvals`, `pct_rfq_approvals`) an ordinary save (not by an
Admin) may add a new request only as Pending at the first level, may submit a Rejected one again
from the first level, and may change other fields (e.g. Enabled / Disabled) -- but never the
status, level or signatures, never an issued certificate number, and it may not delete a request.
Such a save is refused (403) and the page says "not allowed". **Reset / delete of approvals is
for Admins only** (Reset Cost & Price Approvals, delete an approval row, Reset Part Price
Approvals, Reset Price Revisions).

Submitting requests moved to the server in Stage M (below).

See `audit\Audit_Stage_M_N.xlsx` (sheet "Stage L (again)": the whole Stage L audit, run on the Stage M-N page).

## Stage M: numbers and Submit buttons on the server (2026-10-17)

**M1 -- numbers.** The numbers the app hands out are issued by the server, one after another,
under the company lock, so two people creating one at the same moment never get the same number:

| Number | Asked when |
|---|---|
| Price Revision number of an RM code (Price Rev.07) | a Price Revision is created (+ Create Price Rev., a Price Change Request, a new Cost Revision's paired price, Submit for Approval of a fresh Cost Revision) |
| Cost Revision number of an RM code (Cost Rev.02) | a new Cost Revision is raised (Add Revision, Create New Revision, a price-only revision promoted) |
| RM short code (RM1, RM2, ...) | materials without one get theirs (asked only by someone who may save) |
| RFQ number (RFQ0001, ...) | an RFQ line is added |

Rule: next = the highest of (what the saved data holds, what was issued lately) + 1 -- the same
rule the page had, so numbers continue from where they are. A number issued but not used within
15 minutes (the draft was deleted, the submit was refused) may be issued again, as before.
The last issued numbers are kept in the new table `workflow_counters` (migration 004).
Without the database (read-only) the page works the number out itself, as before -- and saves nothing.

**M2 -- Submit buttons.** Everything one Submit / Price Change Request / Send for Approval saves
-- the request and what goes with it (a new Price Revision, SAP rows "Waiting for Approval", the
cleared Reference Data list, the Part revision's "Pending Approval") -- goes to the server in ONE
request and is saved in one transaction, or not at all. The server:

- checks the person may edit (Admin > Level Permissions "Edit"; suppliers may),
- checks nobody changed any of those records since this page loaded them,
- takes every new request only as Pending at the first level, nothing signed, no number,
- refuses a second request while one is already waiting for the same thing (the same Price
  Revision, monthly sheet price, SAP RM row, provisional, or Part costing line),
- writes who pressed the button from the login (`submittedByLogin`; and `submittedBy` of an RM
  request) and when (`submittedOn` of a Part request). The "different person per level" rule of
  Stage L checks both.

The page's message ("Submitted for approval") shows once the server has saved it. If the server
refuses, the page says nothing was submitted and why, and shows the database's copy again.
Buttons covered: Reference Data "Submit for approval", SAP RM "Send for approval" (one row and a
group), RM Code Development "Submit for Approval", "Submit Cost + Price for approval" (RM
pairing), "Submit Price Change Request" (batch), the older monthly sheet "Submit for price
approval", Part "Submit" (tabs 4 / 6) and the Part batch Price Change Request. Any other save
that submits a request goes through the same server step. A plain save can no longer submit a
request.

**M3 -- Check Data Changes.** The "Check Data Changes" button is decided by the server: it re-costs
every approved RM price on today's Reference Data (the same costing engine the page already used)
and, where the final landed cost has moved, raises the provisional certificate for 4-level
approval -- in one transaction, under the company lock, so two people pressing it at once never
raise the same provisional twice.

| Address | Does |
|---|---|
| `POST /api/workflow/number` | `{ kind: priceRev / costRev / rmShort / rfq, scope, reserve, count, atLeast }` -> `{ number, count, text }` |
| `POST /api/workflow/submit` | `{ kind, sets: { list: { upserts, deletes, order } } }` -- one Submit button |
| `POST /api/workflow/provisionals` | `{ today, certs }` -> `{ issued, changes }` -- Check Data Changes |

See `audit\Audit_Stage_M_N.xlsx`.

## Stage N: who may save, delete and import (2026-10-17)

- **A save needs Edit permission** (Admin > Level Permissions "Edit"). The server refuses a save
  from someone without it (403); the page says once "Not saved -- you can look at the data but
  not change it" and does not keep retrying; the database's copy stays. Suppliers keep saving.
- **Every delete needs an Administrator** (Amit's choice). A save that takes rows out of a list,
  or leaves an item stored whole (a reference list, custom groups, supplier logins, RFQ
  attachments) with fewer records, is refused for anyone else; the page shows "not allowed" and
  keeps the row. A row whose key changes (removed and added in the same save) is an edit, not a
  delete. Lists that are emptied as part of normal work (the Reference Data changes waiting to
  be submitted) are not deletes.
- **Import from Excel goes through the server** (`POST /api/records/import`): everything one
  import saves, in one transaction, for someone with "Upload Data" permission. An import may
  replace what its file covers, so it may also remove rows -- import and export of data are for
  the person with Upload Data (Amit, 2026-10-17). It cannot submit or decide an approval. The page's message ("25 rows imported") shows once the server has saved it.
- Passwords and sign-in are unchanged.

## Stage P: Project Management on the server (2026-10-17)

- **The data is in the database**: list `dtc_pm_revisions` (one row per cost revision, with an
  `id` like `pm00001`) and list `dtc_pm_projects` (the 4 projects of the Overview export). The
  first time a company's data is loaded, the server fills them -- from that company's saved Data
  Management table if there is one, otherwise from the sample data (2,304 rows, 256 parts,
  `resources/costing/pm_seed.json`) plus any parts added in the browser. Never again after that.
- **Project Status is stored per project**: set once by the old rule (6 Hold, 3 Closed, the rest
  Active, picked at random), then kept; it changes only when someone edits it, and an edit
  applies to every row of that project. A new project starts Active.
- **Every figure is worked out by the server** (`POST /api/pm/calc`, `PmEngine`): the part
  summary rows, the 4 KPI cards, the cumulative trend / revision history line, the BOM Cost and
  Capex waterfalls (with their axes and the Rs / Rs Thousands choice), the Add Revision preview
  and the Overview export's variance %. The page only draws and formats them -- the same output
  as before, checked screen by screen.
- **Every change is made by the server** (`POST /api/pm/save`, `PmService`), in one transaction:
  a typed cell (a cost figure re-runs the part's Net Change / Running Cost / Tooling Cost chain),
  a new cost revision, + Add New, Add / Delete Column (Edit permission); deleting a row
  (Administrator); Import Excel (Upload Data -- it replaces the table). A blank Date is today's.
- The two lists are the server's own: the page reads them from `/api/pm/calc` and keeps them in
  memory, not in the browser's storage (which is nearly full); `/records/state` leaves them out
  and `/records` cannot save them.
- Audit: `audit\Audit_Stage_P.xlsx`.

## Stage Q: Costing > Product Report -- the Deep Dive charts from the database (2026-10-17/18)

The three Deep Dive charts used to sit on old product pages and read an Excel workbook
(`Raw_Material_Cost_Trend_Analysis_01072020.xlsx`) that had not been loaded since the Home page's
"Load / Refresh Excel Data" box was removed. They now have their own page, **Costing > Product
Report**, with one sub-tab per product (Front Load, Top Load, Air Conditioner, Refrigerator; not
shown to supplier logins); the old product pages and the unused Excel loader were removed. The
server builds the monthly series from the data already in the database
(`POST /api/products/deep-dive`, `DeepDiveEngine`) each time the page opens:

- **Raw Material Price Trend**: Market line = the Reference Data monthly rates (Material Rate
  History); Actual line = the approved RM price in force each month for every costing line (the
  same price as "8. BOM Cost"); forex pairs = Forex History.
- **Part Price Movement**: the approved part price in force each month (Part Approvals), one row
  per part and supplier; group from the Machine BOM (else the SAP data). All parts on every page.
- **Capacity vs Price**: a model's bar = its BOM cost each month from **Product BOM Data** (Qty x
  approved part price in force, each part from its BOM effective Date on; parts with no approved
  price yet are left out -- the model's name says how many are priced); a capacity line = the
  average of that capacity's models. Capacity = the row's Machine Capacity, else read from the
  model name (SERENA 7012 = 7 kg, ELENA 6510 = 6.5 kg, TL801 = 8 kg, WDR 11/7/3 = 11 kg).
- **Product BOM Data** (5th tab, 2026-10-18; `POST /api/products/bom`, `ProductBomService`): the
  BOM behind the charts -- Machine Type, Machine Capacity, Model Code, Model Name, Part Group,
  Part Code, Part Name, Qty, Date (BOM effective date; blank = always). Its own list in the database
  (`dtc_product_bom`, server only), filled once from "Part Costing > 2. Reference Data > H. Machine
  BOM"; "Bring in new rows from H. Machine BOM" adds the rows it does not have yet (same Model Code
  + Part Code). Every column head has a filter (search, Select all, Clear all). Download Excel =
  every row; Upload Excel replaces the table (Upload Data permission; each value checked, a wrong
  one refused with its row number); deleting rows needs an Administrator.
- **Part Price** and **BOM Value** columns (2026-10-18): Part Price = the approved part price in
  force this month (Part Approvals; suppliers weighted by SOB when every one has it, else a plain
  average -- the same price the charts use); BOM Value = Qty x Part Price. Worked out by the server
  on every read (`prices` in the "data" answer), never kept in the table; a file's copy of these two
  columns is ignored on upload. Blank = no approved price yet.
- H. Machine BOM has Front Loading and Top Loading machines only and no dates: Air Conditioner and
  Refrigerator BOMs (and BOM dates) come in by Download Excel -> add rows -> Upload Excel
  (template: `audit\Product_BOM_AC_Refrigerator_Template.xlsx`). Fill Machine Capacity as a number
  for AC (tons) and Refrigerator (litres) -- reading it from the name works for washing machines only.
- Audit: `audit\Audit_Stage_Q.xlsx`, `audit\Audit_Product_BOM_Data.xlsx`.

## Software versions: V0, V1, V2 ... one-click update (2026-10-24)

The whole software -- the page, the backend program (rules and formulas are in it), the database structure and the
seed/rule files -- is now delivered as numbered versions. A new version is one file, `V1.dtcpkg`. An Administrator
uploads it on **Admin > Software Update** and presses **Install**; the data is never touched except by the
version's own database steps, and a failed update puts everything back by itself.

**Parts**

* `tools\Launcher.java` -- the small program that runs the server (Windows task "Design to Cost App"). It starts the
  current version, restarts it if it stops, and performs updates. It is not part of a version (it never updates
  itself), so it stays simple.
* `tools\ReleaseTool.java` -- `keygen`, `pack`, `verify`, `unpack`. Used by `make-release.cmd` and `install-app.cmd`.
* `com.dtc.core.UpdateService` + `SystemUpdateController` -- the server side: `GET /api/system/version` (open),
  `GET /api/system/update/status`, `POST /api/system/update/upload`, `POST /api/system/update/apply` (the last three:
  Administrator only). While an update starts, every other request is answered 503 "being updated".
* The Admin card (`#swUpdateCard` in the page) lists installed versions, uploads a file, installs/switches, shows
  history and the last result, and reloads the page by itself when the new version answers.

**A package (`.dtcpkg`, a zip)**: `manifest.json` (product, version, name, notes, every file with SHA-256 and size),
`manifest.sig` (Ed25519 signature of the manifest), `design-to-cost.jar`, `Design to Cost.html`, `db\schema.sql`,
`db\migrations\*.sql`. Only a package signed with YOUR private key (kept in `D:\Project\Software\ReleaseKeys`,
never on the server) is accepted; the matching public key is inside the program (`release-public.pem`).

**Folder on the server PC** (`D:\Project\Software\App`): `releases\V0, V1 ...` (every installed version is kept),
`current.txt`, `previous.txt`, `backups\pre-V1_<date>.backup` (a full database backup before every update),
`update.log`, `last-update.json`, `logs\launcher.log`, `logs\server.log`, `launcher.properties`.

**What Install does** (all automatic):

1. The server writes `apply.json`, answers 503 to everything else, and exits (code 75).
2. The Launcher takes a `pg_dump` backup. **No backup, no update** (the old version keeps running).
3. It starts the new version with its own page and database folder; the server applies the version's new database
   steps (`schema_migrations` remembers which ran).
4. It waits until `/api/system/version` answers the new version (up to `healthTimeoutSec`, 240 s).
5. If that does not happen (it stops, or does not answer): the new version is stopped, the database is put back
   from the backup (`DROP SCHEMA public CASCADE` + `pg_restore`; the schema is re-created exactly as PostgreSQL makes it),
   `current.txt` goes back and the old version starts again. The Admin page tells the person what happened.
6. If even that restore fails, `manual-restore-needed.txt` is written, **nothing is started on a half database**,
   and `restore-backup.cmd <file>` puts the backup back.

Switching back to an older installed version uses the same machinery. A successful switch does NOT restore the
database (everything entered since stays); the card warns that an older program may not understand newer data.

**Making a version** (on the PC where the source is): `make-release.cmd V1 "Short name" "What changed"` -> builds,
packs, signs and verifies `D:\Project\Software\Releases\V1.dtcpkg`. The first run also makes your release key --
keep a copy of `D:\Project\Software\ReleaseKeys` somewhere safe: without the private key no new version can be made,
and a new key would not be accepted by installed servers.

**First installation** (once): `make-release.cmd V0 "Baseline" "Version running today"`, then `install-app.cmd`
(as Administrator; add `-Port 4000` to take over the port the links point to). Passwords and sign-in are not touched.

**Tests** (`audit\Audit_Software_Update.xlsx`): real Launcher, real PostgreSQL, real processes -- genuine and tampered
packages, install V1 (with a database change) from the Admin page, switch back, a broken migration, a version that never
answers, one that stops at once, backup failure, restore failure, a crash; the database is compared before/after with a
fingerprint of structure + every row. Mutation tests break each safety rule on purpose.

## Capex labels in Lacs, \u2014 text glitch (2026-10-24, shipped as V2)

* Project Management > Capex Change chart, its y axis and the Capex KPI cards (Baseline, Actual, Total Capex Overrun)
  read "₹0K": the amounts arrive in rupees and `ccFmtLacs` divided them by 1,00,000 (Lacs) and again by 1,000, then
  added "K". Now they read in Lacs, up to 2 decimals: "₹52.5 L", "₹6,380.1 L" (matching the chart hint "₹ Lacs").
* Two places in the page's plain HTML showed the code `\u2014` / `\u20B9` instead of — / ₹ (Data Management
  description; the "Number (₹)" column-type option). Codes inside scripts were fine and are unchanged.
* Tests: `audit\Audit_Capex_Lacs_Labels.xlsx` (new test 9/9, fails on the page before the fix; 6 mutants caught;
  Project Management 172/172, Product BOM 57/57, Deep Dive 35/35, every screen 7/7).

## GHG values editable (2026-10-24, shipped as V4)

* New tab **2. Reference Data > I. GHG Value** (collection `pct_ghg_values`): every value the part's GHG footprint
  is worked out from, with its recommended (published) figure, the value in use and a reset button -- grid factor,
  power tariff, gas, diesel (these four ARE the first per-kWh / fuel lines of D. Libraries > Power & Fuel: one copy),
  electricity share 50%, conversion share 20%, spend 0.006 kg/₹, wire Cu 4 / Tin 17 / PVC 2.4, and the 7 packaging
  materials. Only a person with Upload Data can change it; a negative / text value is refused.
* **4. Should / Running Costing**: Process and 3 · Packing & Freight each get a small table of the values they use,
  filled from I. GHG Value and editable on an editable costing / cost revision only (saved in the sheet as
  `ghgEdit`; Reference Data is not touched; approved revisions stay locked). Raw Material: the Factor / formula is
  editable per line (`rmRows[i].ghgFactor`, blank = "5. Costing of RM"). Standard Market BOP: GHG per part editable
  (`row.ghgPerPart`).
* Rule changes (Amit's choices, all saved sheets): RM GHG quantity = the line's Gross Wt the RM cost uses (a casting
  now counts the whole pour incl. runner); an Approved BOP line takes the part's GHG from 8. Part / Material Rate as
  GHG per unit x qty x SOB. Order everywhere: typed on the sheet > I. GHG Value > published default.
* No ₹ cost figure, tab 8 value or Library column moved (every saved sheet costed by V3 and V4 and compared); only
  casting lines (gross weight) and Approved BOP lines (tab 8) changed GHG.
* Server: `GhgEngine` (Vals: sheet > master > default), `FiguresEngine` (typed RM factor in tab 8 per kg), `RefData`
  (reads `pct_ghg_values`). No database migration.
* Tests: `audit\Audit_V4_GHG_Values.xlsx` (new test 121/121; 32 mutants caught; regressions).

## Page addresses: every screen has its own address (2026-10-26, shipped as V5)

* `AppFilesController` hands out the same page for `/home`, `/industries`, `/dtc-modules`, `/how-it-connects`,
  `/request-a-demo`, `/contact-us`, `/admin`, `/costing` and everything under `/costing/` (any other address is
  still 404; `/api/**` is unchanged). The page is public as before -- company data only comes from `/api` after
  sign-in.
* The page (one added script, "Page addresses (V5)") opens the screen the address names by pressing that screen's
  own menu / tab buttons (same permission checks), and writes the address of whatever screen is showing after every
  click; Back / Forward / reload / bookmarks work. Addresses:
  `/costing/raw-material/{reference-data, rm-code-development, sap-approved-rm-list, approved-rm-list, costing-of-rm,
  rm-price-approval, rm-base-rate, bom-cost}`,
  `/costing/part-costing/{home, reference-data/{forex-rate, rm-rate, supplier-database, libraries, mhr, sap-data,
  yearly-plan, machine-bom, ghg-value}, bop-cost/{local-bop, import-bop}, should-running-costing,
  rfq/{rfq-input-data, issue-rfq, rfq-analysis}, project-costing, part-price-approval, part-material-rate, gap-analysis}`,
  `/costing/project-management[/{front-load, top-load, air-conditioner, refrigerator, data-management}]`,
  `/costing/product-report/{front-load, top-load, air-conditioner, refrigerator, product-bom-data}`, `/admin`, `/home`.
* Signed out + a Costing / Admin address: the usual sign-in box, and after sign-in that screen opens (sign-in
  itself unchanged). Closing the box or Log Out puts the address back to `/home`. Opened as a file the address goes
  after `#` (`Design to Cost.html#/costing/part-costing/home`).
* Tests: `audit\Audit_V5_Page_Addresses.xlsx`.

## Part price certificate: Commodity / Forex / Sourcing / Design by head (2026-11-01, shipped as V6)

* The part price certificate ("Review Price Submission" on 7. Part Price Approval) has a new table after the
  head-by-head comparison: one row per head (Raw Material, BOP, Process, Packing & Freight, Rejection, Tool, Finance /
  Overhead / Profit) + Total, columns Old Price | Commodity | Forex | Sourcing | Design | Final Price. On every row
  Old + the four = Final. A first approval shows "No earlier approved price for this line".
* `ImpactEngine.headSplit` (replaces the old 4-step split): approval A's sheet is walked to B's one change at a time,
  every step costed by the Part Cost engine, each head's move put in the column of its cause (a move it carries
  along -- rejection / profit / process worked out as a % -- follows the cause):
  RM rate = the RM's own split from 7. RM Base Rate between the two rates (none -> Commodity); scrap / child-part cost
  = Commodity; exchange rate = Forex; Import BOP base price and Local BOP price (3. BOP Cost masters) = Commodity;
  Approved BOP = that part's own tab 8 split between the two dates; rates and % (finance / overhead / profit,
  rejection, tool cost and interest, RM and BOP SOB, typed process and packing rates, MHR / labour / packing library
  rate moves) = Sourcing; everything else (weights, materials, operations, cycle time, quantities, tool life) = Design.
* 8. Part / Material Rate's four columns = the certificate's column totals (same call, same earlier approval:
  `prevIds` on /api/costing/approval-impact). The page now sends the RM price history with that call
  (`rmt_master_costings`, `rmt_price_revisions`, `rmt_price_approvals`).
* No ₹ figure, BOM impact or other output changed; on the data at hand every tab 8 value is the same as V5
  (all its moves are pure RM or pure exchange-rate moves). No database migration.
* Tests: `audit\Audit_V6_Certificate_Impact_By_Head.xlsx`.

## Approved BOP GHG = the part's own GHG per part (2026-11-01, shipped as V7)

* Fixes V4's rule 6: an Approved BOP line on "4. Should / Running Costing" took the part's figure from 8. Part /
  Material Rate's "GHG Emissions (CO2/kg)" column as kg CO2e PER PART -- but that column is kg CO2e per kg of the
  part's raw material (TL221PPTCR020: 1.2 = the PP + CaCO3 factor). Now the line takes the part's own GHG per part:
  its approved costing sheet (the approval tab 8 shows) costed by the Part Cost engine -- raw material, process,
  packing, rejection (TL221PPTCR020 5.960, TL221ALFTB010 25.405 kg CO2e/part). Typed per part still wins; then the
  frozen GHG, else spend-based, as before. Tab 8's per-kg column is unchanged.
* `GhgEngine.partGhgPerPart` (a part inside a part is followed up to 4 deep; worked out once per request). The page
  note under the BOP GHG table says so. Only GHG figures of sheets with Approved BOP lines move (11 lines on the data
  at hand, e.g. TL321ECPCB361 BOP GHG 13.772 -> 32.437); no rupee figure moves.
* Tests: `audit\Audit_V7_Approved_BOP_GHG.xlsx`.

## Product BOM Data: Replace with tab 8 + RM 7 rates (2026-11-25)

* New button "Replace with tab 8 + RM 7 rates" on Costing > Product Report > Product BOM Data (Administrator only;
  asks first). Every row is deleted (kept as deleted in the database) and replaced by one row per part + supplier of
  Part Costing > 8. Part / Material Rate (Live / Current) and one row per RM code + supplier of Raw Material > 7. RM Base
  Rate (Live / Current): Part Code, Part Name, Supplier Name, Supplier Code, Unit, Part Price = the rate (RM: Final
  Cost/INR/KG, exact), Date = the effective date. Machine Type, Capacity, Model, Part Group and Qty are blank; BOM Value
  is blank while Qty is blank. An RM line with no approved price gets a row with a blank price.
* 3 new columns Supplier Name, Supplier Code, Unit (before Date) -- on screen, in Download Excel, kept by Upload Excel.
* Server: `ProductBomService` op `rates` (Administrator); each replaced row keeps its own `rate`. Rows from an upload or
  H. Machine BOM still take the approved part price from the server. The Product Report charts read only rows with a
  model, so after a replace they are empty until a BOM with models is uploaded (or brought in from H. Machine BOM).
* Page: `window.PCT.liveRateRows()` (tab 8 Live rows), `window.RMT_LIVE_RATE.bomRows()` (RM 7 rows), `pbReplaceRates()`.
* Tests: `audit\Audit_V21_Product_BOM_Replace_Rates.xlsx` (1,155 checks; 14 mutants caught).

## Project Management + Product Report downloads: all columns, formulas (2026-11-14, V19)

* Project Management > Export to Excel (`pmExportCurrentView`, overview and the 4 product pages): sheet 1
  "Part-Level Detail" = the screen table itself -- all 25 columns, exactly the rows the tree selection and column
  filters show, exact numbers shown `#,##0.00`; sheet 2 "Project Summary" = the 12-column summary as before (it was the
  only sheet, named "Export"). Net Change = Design + Commodity + Negotiation and Running = Baseline + Net Change are formulas.
* Data Management Excel (plain and styled / ExcelJS): every column as before (22, hidden ones included); Net Change is a
  formula on every row; Running = previous revision's Running + Net Change and Tooling Cost = previous Tooling Cost +
  Tooling Increment on a revision right below the same part's previous one (CR.00: Baseline + Net Change / the increment).
* Product BOM Data (`pbDownload`): Part Price and BOM Value exact (shown `#,##0.00`), BOM Value = Qty x Part Price formula.
  The import ignores those two columns, as before.
* Shared helper `window.dtcXlRowFormulas(ws, cols, firstRow, lastRow, perRevision)` (block 17), on top of `dtcXlFormula`:
  each formula only where it gives the cell's own number.
* Tests: `audit\Audit_V19_PM_Product_Report_Excel.xlsx` (1,124 checks; 10 mutants caught).

## Part Costing downloads: Gap Analysis formulas (2026-11-13, V18)

* Part Costing downloads checked: every screen column was already in each file (4. Should / Running, 8. Part / Material
  Rate, 9. Gap Analysis, part costing summary) -- no column change.
* 9. Gap Analysis Excel (`gaExport`): exact numbers (shown `#,##0.00` / `0.0%` as before) and Gap = Running - Should,
  Gap % = Gap / Should, Gap on BOM = Gap x BOM Qty x SOB x MIX as formulas in every cell of Top parts, BOM trend, Gap by
  product and Part trend. `dtcXlFormula` also understands ROUND(x, n).
* Tests: `audit\Audit_V18_Part_Costing_Excel.xlsx`.

## Logo header on every download; breakup Download Excel (2026-11-13, V17)

* Every Excel download: one wrapper around `XLSX.writeFile` (block 17, `dtcXlBrandBytes`) moves the sheet down 3 rows
  (formulas, merges, filter follow -- `dtcXlShift`), writes row 1 "Design to Cost" (bold 16, brand blue) + row 2 the
  table name (`dtcXlTitleFor`: from the file name, else the open page / sub-tab), puts the software's logo in as a
  picture (zip edit via XLSX.CFB) and a workbook name DTC_HEADER_ROWS=3. `XLSX.read` takes those 3 rows off again when
  it sees that name, so every import reads a new file exactly like an old one. Files that already open with "Design to
  Cost" (Data Management) are left as they are; its styled (ExcelJS) file gets the logo picture.
* PDFs: Part costing summary (`dtcPdfBrand`) and Data Management draw the logo + name; every "Print / Save as PDF"
  view gets the header on top while printing (beforeprint / afterprint).
* "Download Excel" beside the breakup buttons, shown only while open: Raw Material 8. BOM Cost (`rmtBomCostBrkExcel`,
  same filtered rows as the cards) and Part Costing tab 9 Product / RM / Part (`PCT.gaCo2Xl`): all 4 products, one sheet
  each, unrounded numbers with formulas (Rate = Cost / kg, CO2/kg = its split, weighted, totals; Cost = Qty x SOB x MIX x Rate).
* Tests: `audit\Audit_V17_Logo_Header_Breakup_Excel.xlsx`.

## Raw Material Excel downloads: formulas and all columns (2026-11-12, V16)

* Amit: every download with formulas and every column; 8. BOM Cost "rows | Download Excel" next to "Clear filters".
  One page per version: V16 Raw Material, then Part Costing, then Project Management + Product Report.
* `window.dtcXlFormula(ws, addr, formula|[candidates])` (block 17, shared): writes a formula on a cell only if it gives
  that cell's own number (own evaluator, Excel rules: text in arithmetic fails; never a self-reference). The stored number
  stays the screen's, so every file opens with the same numbers and Excel recalculates them. `dtcXlSerial(iso)` = Excel date.
* 8. BOM Cost: each product's BOM Cost = Qty x SOB x MIX x Price. Certificates and 7. Live breakdowns
  (`rmtXlCertFormulas`): Net Value, Total RM, Total Process, Ex Works, Other / Landed amounts, totals, CIF, Final.
  5. Costing of RM: + the 10 Price Master columns (dates as real dates; Next effective date = Effective Date +
  Frequency; Next Cost revision date = Next effective - 10). 4. Approved RM List: + SOB %, Status.
* 8. BOM Cost: row count + Download Excel moved from the heading line to the table toolbar (Clear filters joins it).
* Tests: `audit\Audit_V16_RM_Excel_Downloads.xlsx` (555 files recalculated in LibreOffice; 6,756 formulas).

## Raw Material 8. BOM Cost: Cost & CO2 Breakup (2026-11-12, V15)

* Raw Material > 8. BOM Cost, Amit: under the 4 product cards a "Cost & CO2 Breakup" button (no new cards). Closed each
  time the tab is opened; open shows a Product picker and one row per RM code for that product, added up over the SAME
  filtered rows the cards use (Month / column filters): kg = BOM Cost / Price (= Qty x SOB x MIX), Rate, Cost, CO2/kg split
  Basic RM / Process / Transportation by the RM certificate, weighted CO2; total = the card (rmtBomCostBrkRender, called
  from rmtBomCostRenderDashboard). This month it shows the same rows as Part Costing tab 9's RM table. Page only.
* Tests: `audit\Audit_V15_BOM_Cost_Breakup.xlsx`.

## Product & Part Report: RM section and Cost & CO2 Breakup buttons (2026-11-12, V14)

* Part Costing > 9. Product & Part Report, Amit on V13: three sections, each heading -> KPI cards (one per product) ->
  "Cost & CO2 Breakup" button -> its table (hidden until clicked): 1 Product cost & CO2 (RM + Part), 2 RM cost & CO2
  (new), 3 Part cost & CO2 (the Part cards moved here from the top). Tables closed each time tab 9 is opened; a click opens
  / closes only its own table (PCT.gaBrk, no redraw); the state stays while the product or End date changes.
* RM cost & CO2: own Product picker; one row per RM code of Raw Material > 8. BOM Cost for the End date's month (all its
  lines added): kg = BOM Cost / Price (= Qty x SOB x MIX), Rate = Cost / kg, CO2/kg split Basic RM / Process /
  Transportation by the RM certificate, weighted CO2; totals = the RM card (window.rmtProductCo2 now also returns .rms).
  Raw Material > 8. BOM Cost itself is not changed. Page only; no server or database change.
* Tests: `audit\Audit_V14_Tab9_RM_Section_Breakup.xlsx`.

## Product & Part Report: KPI cards (2026-11-12, V13)

* Part Costing > 9. Product & Part Report: two rows of KPI cards at the top of the tab (Amit's screenshot of the Gap
  cards), the tables stay below. Row 1 "Product cost & CO2" (RM level + Part level), row 2 "Part cost & CO2" (Part
  level only); one card per product (Front Loader, Top Loader, Air Conditioner, Refrigerator). Each card: Cost / unit,
  kg CO2e / unit, and a small line RM / Process / Transp. & Other. The cards read the same numbers as the Product cost &
  CO2 table (gaCo2Render, cols[].T and cols[].Pt), so they follow the End date. Page only; no server or database change.
* Tests: `audit\Audit_V13_Tab9_KPI_Cards.xlsx`.

## Product & Part Report: Product cost & CO2 and Part cost & CO2 (2026-11-11, V12)

* Part Costing > 9. Product & Part Report: two sections above "Gap Analysis -- Should be vs Running" (Amit's Word file).
  * Product cost & CO2 -- per product (the 4 of Raw Material > 8. BOM Cost): Product = RM level + Part level, each with
    Cost, Total CO2 and the CO2 split Raw Material / Process / Transportation & Other.
    RM level = Raw Material > 8. BOM Cost for the End date's month (all rows, window.rmtProductCo2), split by each RM's
    certificate (Basic RM / Process / Transportation). Part level = every part with a rate in force on the End date x BOM
    Qty x Supplier SOB x Model MIX (4. Should / Running Costing), split by its part certificate: Raw Material = 1 RM + 2 BOP,
    Process = 3 Process + 5 Rejection + 6 Tool, Transportation & Other = 4 Packing & Freight (+ 7 Finance, always 0).
  * Part cost & CO2 -- part by part for one product (picker), adding up to the Part level.
* The CO2 line on the Gap Analysis "Running BOM cost" card (V9) is removed. Page only; no server or database change.
* Tests: `audit\Audit_V12_Product_Part_CO2.xlsx`.

## Home page hub: no numbers, one at a time clockwise (2026-11-11, V11)

* Amit, on V10: no numbers 1-8 on the hub buttons, and not all eight blinking together -- one at a time, clockwise.
  The numbers are removed and the CSS blink replaced by the lighting script (as before V10, now over eight buttons):
  clockwise from Project Management, 1.25 s a button; pauses while the pointer / keyboard is on one, while the tab is
  hidden, and for people who ask their system for less motion. Page only; nothing else changed.
* Tests: `audit\Audit_V11_Home_Hub_One_By_One.xlsx`.

## Home page: eight modules (2026-11-11, V10)

* Hub picture and "DTC Modules" section now carry eight modules in Amit's order: 1 Project Management (top), 2 Tool &
  Mould (Capex), 3 Raw Material, 4 RFQ, 5 Part Costing, 6 Product Cost Movement, 7 Supply Chain, 8 Sustainability (CO2).
  All eight hub buttons blink together (CSS dhBlink; still for people who ask their system for less motion). Heading
  "Eight modules, one connected number". Write-up from Amit's PPT decks (D:\Project\PPT and video\PPT; the
  Backup_2026-11-10 folder untouched).
* Tool & Mould and Supply Chain have no screen in this software: their hub button goes to their card, the card's button to
  Request a demo. Product Cost Movement and Sustainability open Part Costing > 9. Product & Part Report
  (dtcOpenProductPartReport, sign-in first). The Products and Admin & Data cards are gone (Product Report stays in the
  Costing menu, Admin in the top menu); the one-at-a-time lighting and the Products-card menu scripts are removed.
* "How the modules connect" is an 8-step flow; facts band + "CO2 with the cost"; demo form + 3 choices. Everything else on
  the page byte-for-byte as V9.
* Tests: `audit\Audit_V10_Home_Page_Eight_Modules.xlsx` (with V9's tab 8 / tab 9 tests).

## Tab 8 GHG = the certificate's Total per part (2026-11-10, V9)

* Part Costing > 8. Part / Material Rate (Live / Current): the GHG column is now "GHG Emissions (CO2/part)" -- the Total
  kg CO2e per part of each revision's own price certificate (the "New GHG" Total of its GHG Footprint table: frozen with
  the submission, else worked out now from the sheet frozen with it), 3 decimals; older revision rows show their own.
  Before: kg CO2e per kg of the part's raw material. Screen, column filter and Download Excel. For a live revision it is
  the same "own GHG per part" the Approved BOP lines use.
* **Tab 9 (same day):** the tab button reads "9. Product & Part Report" (address /costing/part-costing/gap-analysis and the
  heading inside unchanged). Its "Running BOM cost" card also shows the product's GHG (kg CO2e) = tab 8's GHG per part x
  BOM Qty x Supplier SOB x Model MIX over the same parts and End date as the Rs figure (parts that also have a Should
  Cost); a part whose GHG cannot be worked out adds 0 and the card says so. `gaGhg` feeds the server's existing gapBom
  rule the GHG in place of the rate.
* Page only (plrGhgOf now uses paGhgOf; pctPartGhg removed; gaGhg); no server or database change.
* Tests: `audit\Audit_V9_Tab8_Tab9_GHG.xlsx`.

## GHG on the part price certificate (2026-11-08, shipped as V8)

* 7. Part Price Approval > the certificate ("Review Price Submission"): a new table "GHG Footprint (kg CO2e per part)"
  under the Commodity / Forex / Sourcing / Design table -- Head | Old GHG | New GHG | Change for the 7 heads + Total,
  the figures the Cost Summary's GHG column shows on 4. Should / Running Costing. Old = the certificate's earlier
  approval (the same one the impact table uses; "—" on a first approval). On the printed certificate too.
* Where the figures come from (Amit's choice): the GHG frozen with the submission when it has one (submissions from V4
  on); otherwise the costing server works it out now from the sheet frozen with the submission, with today's GHG
  factors -- the note under the table says which side. (All submissions on the data at hand predate V4.)
* Page only (`paGhgOf`, `paGhgHtml`, one call in `paOpenCert`); no server or database change. Everything else on every
  certificate is byte-for-byte as V7.
* Tests: `audit\Audit_V8_Certificate_GHG.xlsx`.

## GHG chain of a raw material (2026-11-09, shipped with V8)

* **5. Costing of RM**: the "GHG Emissions (CO2/kg)" column is typed on the row (Material Master row or SAP supplier line;
  blank = the reference value, shown as placeholder; same Edit rule as Supplier SOB; negative refused).
* **RM price certificate** (6. RM Price Approval, and the Full Cost Breakdown page): GHG per kg = RM (tab 5 value of that
  costing line) + Conversion (B. Process Rs/kg, incl. import groups x rate x share, x electricity share / power tariff x grid
  factor -- the part-costing rule, values from 2. Reference Data > I. GHG Value). Old | New | Change per line; Old = the
  approval behind the Old Price column. Frozen with the submission (breakdownSnapshot.ghg, in setPriceApprovals -- every
  submit path saves through it); a certificate with nothing frozen (all before this change) is worked out now, said in its note.
* **V9b (Amit, 2026-11-09): Basic RM + Process + Transportation = Total.** Transportation = the Rs/kg of every C. Other
  cost / D. Landed line whose name contains "Transport" or "Freight" (sheet + import groups x rate x share; resolved
  amounts, else fixed / % of ex-works resp. CIF) x the spend factor (I. GHG Value, kg CO2e per Rs -- the part-costing
  rule for a freight value in rupees). On the certificate, the Full Cost Breakdown page, frozen with a submission, and so
  in tab 7's total, 8. BOM Cost and part costing. 36 of the 439 certificates on the data at hand carry such lines.
  Tests: `audit\Audit_V9b_GHG_Chain_Transportation.xlsx`.
* **7. RM Base Rate**: new column "GHG (kg CO2e/kg)" after Final Cost/INR/KG = the GHG of the certificate in the Certificate
  column (latest approved; an approved provisional supersedes it); "—" with no approved certificate (23 lines on the data
  at hand). Also in "View old revisions" and the Excel download.
* **8. BOM Cost**: GHG = tab 7's. **4. Should / Running Costing** and part tab 8 (GHG per kg): an RM line's factor = tab 7
  only (text "x kg/kg (7. RM Base Rate)"); the V4 box to type a factor on a part's RM line is gone. Wire-harness copper
  uses the copper RM code's tab 7 figure.
* So a tab 5 edit reaches tab 7 / 8 / part costing through the next approved RM price (until then, only where nothing
  is frozen yet). No rupee figure moved (old-vs-new over every saved sheet).
* Server: `core/costing/RmGhgEngine.java` (new), `GhgEngine` (rmFactor -> tab 7, tab5ForKey per costing line, SAP lines'
  typed GHG), `FiguresEngine.partGhg`, `CostingService.rmGhg` + `POST /api/rm/ghg` (`CostingCalcController`).
  Page: switch_v9.py (20 surgical pairs). Tests: `audit\Audit_V8b_GHG_Chain.xlsx`.

## One-click update (2026-11-01)

* `D:\Project\Software\5 - Update Software (one click).bat` runs `tools\OneClickUpdate.java` (Java 21 via
  `tools\find-java.cmd`): reads `NEXT-RELEASE.txt` (in this folder; `name=` / `notes=`, written by Claude with every
  change; none = nothing new, nothing done) -> checks the server answers -> next version = highest of the running one
  and every `Releases\Vn.dtcpkg`, + 1 -> asks an Administrator's User ID + password (hidden, not saved; the normal
  app sign-in, refused for anyone not an Administrator) -> `4 - Backup Database.bat` -> `make-release.cmd Vn "name"
  "notes"` -> upload + install through the server's own Software Update calls (the Launcher's own backup and
  automatic roll-back as before) -> waits until Vn answers (or reports the Launcher's reason from
  `App\last-update.json`) -> moves `NEXT-RELEASE.txt` to `Releases\Vn-release-notes.txt`.
* Every step goes to `Releases\one-click-update.log` (never the password). Any failure stops at that step; nothing
  after it is done. The manual way (make-release.cmd + Admin > Software Update) still works the same.
* Tests: `audit\Audit_One_Click_Update.xlsx` (the real tool, the real Launcher and packages).

## Small intended differences from Node

- An uploaded attachment is saved to disk only after the request passes all its
  checks. Only the file-name part of the uploaded name is used, so a name cannot
  point outside the uploads folder.
- A browser "pre-flight" (CORS) check is answered with 200 instead of 204.

## Switching over later

When you are satisfied, stop Node and start Spring Boot on port 4000:
`set DTC_PORT=4000` in the window before `start-springboot.cmd`. The Cloudflare
tunnel then reaches Spring Boot without any change.
