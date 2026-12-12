# Hospital Metric Dictionary & Field Mapping System

## What it is

A resident service for hospital statistics staff who must answer "which in-house metric
definition (口径) does this column actually mean?" when a department asks for a number and the
only thing on hand is a vendor export with headers like `DRUG_CD` and `AMT_TOT`. Paste one
Chinese request sentence, drop in a table header, and the browser shows the candidate in-house
definitions with their original wording and effective periods, plus a per-column mapping draft
with a confidence score. Columns that cannot be matched are listed separately instead of being
force-fitted to the nearest definition. A metric administrator confirms or rejects each mapping
one by one; only after human confirmation does the system write the metric version back to the
hospital's master-data dictionary interface and export a reconciliation-ready comparison table.

## Core capabilities

- **One sentence → in-house definitions.** A Chinese data request is parsed into a structured
  metric expression and expanded into ≥2 candidate in-house definitions, shown with the original
  wording so it can be reviewed in a department meeting.
- **Every column gets an answer, or an explicit "not matched".** Headers are mapped one by one with
  a confidence score; unmatched columns go to a dedicated list with **no nearest-neighbour
  fallback**, so nothing is silently attached to a merely similar definition.
- **Unavailable terminology service fails loudly.** If the FHIR terminology endpoint is
  unconfigured or unreachable, the screen reports an error code and marks that column
  `未判定 / undetermined` instead of presenting it as "no mapping exists".
- **State advances only by human confirmation.** Mappings follow a state machine
  (proposed → pending confirmation → published → retired); model output always lands in pending
  confirmation, and illegal transitions are rejected with current and target state shown.
- **Publishing only counts if it writes back.** Publication calls the hospital metric-dictionary
  master-data interface; on 4xx/5xx the local state does not change, the item enters a replay
  queue with an error code and retry entry, a change-impact list is shown before any edit, and
  circular dependencies disable the publish button.

## Quick Start

```bash
# Requirements: JDK 17+, Maven 3.8+, a browser with EventSource support
cd hospital-metric-dictionary
cp .env.example .env          # fill HOSP_DB_URL / TERMINOLOGY_BASE_URL / DICT_WRITE_BASE_URL / MODEL_*
mvn -q -DskipTests package    # build the runnable fat-jar
mvn spring-boot:run           # start the resident service
```

Then open **http://localhost:8080** — the main screen shows the request → candidate definition set
on top and this batch's per-column mapping result below, both refreshed live over SSE. All
credentials come from environment variables; any unconfigured endpoint reports
"integration endpoint not configured" explicitly instead of falling back to a local stand-in.

Run `mvn -q test` for the full test suite, or narrow to one module with
`mvn -q test -Dtest=ExpandParserTest`.

## Repository layout

```
hospital-metric-dictionary/
├── src/main/java/com/hospital/metricdict/   # caliber, expand, mapping, terms, integration,
│                                            #   ledger, impact, graph, rule, model, web, ops
├── src/main/resources/                      # application config and packaged assets
├── docs/                                    # architecture.md, cli.md, examples.md, benchmark.md,
│                                            #   concepts/, screenshots/
├── scripts/                                 # capture_screenshots.sh, demo_closed_loop.sh
├── tools/                                   # local protocol stand-ins used for verification only
├── pom.xml, .env.example, README.md
```

Full documentation: see **README.md** (Chinese).

---

## Follow Us

Scan the QR code to follow our official account for updates and community access:

![Follow Us](qrcode.jpg)