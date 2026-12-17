# Tax Reports

Tax reports summarize a user's closed trades, round them up per position, and export them as CSV
files for an accountant or as a PDF report. A report can cover one tax year or all years, and can be
narrowed to some accounts, some symbols, or both: for example one ticker in one year gives its average
buy and sell prices, premium collected on short calls, and margin interest for that year.

**Access:** the tax year overview is free for every signed-in user. Summaries and exports need a
`PAID` tax year pass for the requested year, bought through Stripe (see
[tax-year-pass.md](tax-year-pass.md)). Admins (`app.security.admin-emails`) read every year without a
pass, and only admins can run all-years reports (`taxYear: null`). Reports always read the caller's
own trades; an admin cannot read another user's reports.

## Data rules

- The tax year is the calendar year of each trade's `closed_at`.
- Amounts stay in each trade's **recorded currency**. Nothing is FX-converted, and every aggregate
  row carries a `currency`.
- Reports read only what each trade stores (prices, quantity, fees, `margin_rate`, dates, recorded
  realized P/L) and its account's name and tax-free flag. User preferences, account default fees and
  margin rates (they only prefill new trades), and trade history snapshots play no part.
- Per-trade money math lives in `TradeCalculations`, shared with `TradeService`, so recorded P/L,
  dashboard stats and reports always agree.

## Filters (shared request shape)

```json
{
  "taxYear": 2025,
  "accountIds": ["5b6ab7cd-..."],
  "includeUnassigned": true,
  "symbols": ["AAPL"],
  "assetTypes": ["STOCK", "OPTION"],
  "currencies": ["USD", "CAD"],
  "directions": ["LONG", "SHORT"]
}
```

Every field is optional. Fields combine with AND and values within a field with OR. A missing body,
`{}`, null fields and empty lists all mean no filter, so no filters at all is every closed trade in
every year.

- `taxYear`: one calendar year, `2000` to the current year, otherwise
  `400 Tax year must be between 2000 and <current year>`. Null means all years.
- Accounts work like the trade list's account filter: the selection is `accountIds` plus, when
  `includeUnassigned` is `true`, trades with no account. An empty selection (no ids, and
  `includeUnassigned` not `true`) means every account and unassigned trades too. So:
  - `{}`: all trades.
  - `{"accountIds": [A]}`: account A only.
  - `{"accountIds": [A], "includeUnassigned": true}`: account A and unassigned trades.
  - `{"includeUnassigned": true}`: unassigned trades only.
- `accountIds`: each id must belong to the caller, otherwise `403 Account access denied`. Unowned ids
  are not silently dropped. Max 100.
- `symbols`: trimmed and upper-cased, max 100, each at most 12 characters.
- `assetTypes`, `currencies`, `directions`: max 10 each.
- Rows sort by `closed_at`, then trade id, so output is deterministic.
- Every query of one report runs in a single read-only `REPEATABLE READ` transaction, so a trade saved
  while a report runs is either in all of its figures or none.
- Checks run in this order: request-body validation (`400`), the tax year (`400`), access (`403`:
  admin, or a `PAID` pass for that year), then account ownership (`403`).

## `GET /api/v1/reports/tax-years`

The year picker: every year with at least one closed trade, plus the current year, newest first.
`symbols` lists that year's closed-trade symbols alphabetically, for the symbol picker. Pass fields
(`checkoutEnabled`, `price`, `allYearsUnlocked`, and per year `passStatus`, `unlocked`, `purchasable`)
are described in [tax-year-pass.md](tax-year-pass.md#reports-api); the example below leaves them out.

```json
{
  "currentTaxYear": 2026,
  "years": [
    { "taxYear": 2026, "closedTradeCount": 120, "symbols": ["AAPL", "SHOP"] },
    { "taxYear": 2025, "closedTradeCount": 412, "symbols": ["AAPL", "MSFT", "NVDA"] }
  ]
}
```

## `POST /api/v1/reports/summary`

Body: filters (optional). Response:

```json
{
  "taxYear": 2025,
  "tradeCount": 412,
  "firstClosedOn": "2025-01-03",
  "lastClosedOn": "2025-12-30",
  "repurchaseFlagCount": 7,
  "totals":       [ SummaryRow ],
  "years":        [ SummaryRow ],
  "months":       [ SummaryRow ],
  "accounts":     [ SummaryRow ],
  "symbols":      [ SummaryRow ],
  "positions":    [ PositionSummaryRow ],
  "assetTypes":   [ SummaryRow ],
  "taxTreatment": [ SummaryRow ],
  "marginInterestAccrued": [ { "currency": "USD", "tradeCount": 3, "marginInterest": 41.10 } ]
}
```

`taxYear` echoes the filter (`null` for all years). No matching trades gives `tradeCount: 0`, empty
sections, and `null` dates.

`SummaryRow`, one per group and currency:

```json
{
  "key": "2025-01",
  "label": "2025-01",
  "currency": "USD",
  "taxFree": null,
  "tradeCount": 31,
  "winningTrades": 19,
  "losingTrades": 11,
  "gains": 4210.55,
  "losses": -1980.10,
  "fees": 61.25,
  "marginInterest": 3.10,
  "netRealizedPnl": 2230.45
}
```

| Section | `key` / `label` | Order |
| --- | --- | --- |
| `totals` | `ALL` / `All trades` | by currency |
| `years` | `YYYY` / `YYYY` | chronological, then currency |
| `months` | `YYYY-MM` / `YYYY-MM` | chronological, then currency |
| `accounts` | account id or `UNASSIGNED` / account name or `Unassigned`; `taxFree` set (unassigned = `false`) | label (case-insensitive), then currency, then key |
| `symbols` | symbol / symbol | `netRealizedPnl` desc, then symbol, then currency |
| `assetTypes` | `STOCK` / `Stocks`, `OPTION_CALL` / `Calls`, `OPTION_PUT` / `Puts` | that order, then currency |
| `taxTreatment` | `TAXABLE` / `Taxable accounts`, `TAX_FREE` / `Tax-free accounts` (unassigned trades count as taxable) | that order, then currency |

Currency ties sort by ISO code, so `CAD` comes before `USD`.

Metric definitions, applied identically to every group:

- `tradeCount`: closed trades in the group. Breakeven trades (P/L exactly 0) count here but are
  neither winning nor losing.
- `winningTrades` / `losingTrades`: recorded realized P/L `> 0` / `< 0`.
- `gains` / `losses`: sum of recorded realized P/L of winning / losing trades (`losses <= 0`).
- `fees`: sum of recorded fees.
- `marginInterest`: estimated margin interest over each trade's whole holding period, the amount its
  recorded realized P/L already deducts (`TradeCalculations.marginInterest`).
- `netRealizedPnl`: sum of recorded realized P/L (`gains + losses`).
- All money is scaled to 2 decimals, `HALF_UP`.
- `repurchaseFlagCount`: distinct loss trades in the repurchase review with at least one match
  where `possible_same_position` is false.

`PositionSummaryRow` rounds up the closed trades of one symbol, instrument (`STOCK`, `OPTION_CALL`,
`OPTION_PUT`), direction and currency, such as AAPL short calls in USD. Rows sort by symbol, then
instrument, then direction, then currency.

```json
{
  "symbol": "AAPL",
  "instrument": "OPTION_CALL",
  "direction": "SHORT",
  "currency": "USD",
  "tradeCount": 9,
  "winningTrades": 7,
  "losingTrades": 2,
  "quantity": 9,
  "averageBuyPrice": 0.7278,
  "averageSellPrice": 2.3500,
  "totalBought": 655.00,
  "totalSold": 2115.00,
  "fees": 11.70,
  "marginInterest": 0.00,
  "netRealizedPnl": 1448.30,
  "averageNetPnlPerTrade": 160.92,
  "averageNetPnlPerUnit": 160.92,
  "averageDaysHeld": 22.0
}
```

- Buy and sell follow the direction: a long buys at entry and sells at exit; a short sells at entry and
  buys back at exit. So `totalSold` on short options is the premium collected and `totalBought` the
  cost of buying back.
- `quantity`: shares, or option contracts, trailing zeros dropped.
- `averageBuyPrice` / `averageSellPrice`: quantity-weighted, per share (the quoted price for
  options), 4 decimals `HALF_UP`.
- `totalBought` / `totalSold`: price * quantity * multiplier, 2 decimals.
- `fees`, `marginInterest`, `netRealizedPnl`: as in `SummaryRow`.
- `averageNetPnlPerTrade`: `netRealizedPnl / tradeCount`; `averageNetPnlPerUnit`:
  `netRealizedPnl / quantity`, so per share or per option contract. Both 2 decimals `HALF_UP`.
- `averageDaysHeld`: mean of open-to-close days, 1 decimal.

`marginInterestAccrued` answers a different question: how much estimated margin interest accrued
**during the tax year**, the carrying-charge figure an accountant asks for. It matches the dashboard's
yearly margin stat:

- It covers every filtered margin trade held for part of the year, whenever it closed. A position
  held across a year end is split by days (`TradeCalculations.marginInterestAccruedBetween`, which
  subtracts cumulative amounts so the yearly slices add up to the whole to the cent).
- It ignores the close-date year, so a position opened in 2025 and closed in 2026 counts in 2025 too,
  and a year can show accrued interest with `tradeCount: 0`.
- For all years it is each filtered margin trade's whole-holding interest.
- `tradeCount` counts the trades that accrued interest in the period. Trades accruing nothing are
  left out, and so are currencies with no interest.

## `POST /api/v1/reports/exports`

```json
{ "reportType": "TRADE_LEDGER", "filters": { "taxYear": 2025 }, "includeNotes": false }
```

- `reportType` is required: `TRADE_LEDGER`, `DISPOSITIONS`, `ANNUAL_SUMMARY`, `POSITION_SUMMARY`,
  `REPURCHASE_REVIEW` (CSV), or `PDF_REPORT`.
- `REPURCHASE_REVIEW` answers `422` when it would list more than 100,000 (loss, match) pairs, which a
  dense single-ticker history can reach; narrow it by year, account or symbol. The summary's
  `repurchaseFlagCount` is counted without building the pairs, so it has no limit.
- `filters` is optional (shape above); none exports every year.
- `includeNotes` only affects `TRADE_LEDGER`. It is a `Boolean`, so omitted or `null` means `false`.
  It is not a primitive because Jackson 3 fails on `null` primitives (`FAIL_ON_NULL_FOR_PRIMITIVES`
  is on by default).
- Response `200`, `Content-Type: text/csv;charset=UTF-8` (or `application/pdf` for `PDF_REPORT`),
  `Content-Disposition: attachment; filename="..."`, `X-Content-Type-Options: nosniff`,
  `Cache-Control: no-store`. The body is the file whatever the `Accept` header asks for.
- The frontend calls the API cross-origin, so CORS exposes `Content-Disposition`
  (`Access-Control-Expose-Headers`, set in both `SecurityConfig` and `CorsConfig`) for it to read the
  filename.
- A valid empty result returns the header row only.

### Filenames

`tradelog-<year or all-years>-<slug>[-<filters>].<csv|pdf>`, so exports for different accounts or
symbols don't overwrite each other in a downloads folder. Slugs: `trade-ledger`, `dispositions`,
`annual-summary`, `position-summary`, `repurchase-review`, and `report` (PDF).

The filter suffix lists, in order: up to two selected account names (lower-case), `unassigned`, up to
three symbols, then any asset type, currency and direction filters (lower-case). Names keep ASCII
letters and digits joined by hyphens, with accents dropped; an account name with nothing left becomes
`account`. Three or more accounts become `<n>-accounts`, four or more symbols `<n>-symbols`, and a
suffix over 60 characters becomes `filtered`. Examples:

- `tradelog-2025-trade-ledger.csv`
- `tradelog-2025-dispositions-ibkr-margin-AAPL.csv`
- `tradelog-all-years-annual-summary-tfsa-unassigned.csv`
- `tradelog-2024-repurchase-review-3-accounts-4-symbols-option.csv`

### CSV rules, shared by every export

- Use Apache Commons CSV (`CSVFormat.DEFAULT`, CRLF records). Never hand-roll quoting.
- **Formula injection:** text cells (symbols, account names, notes, descriptions, labels) starting
  with `=`, `+`, `-`, `@`, tab, CR, or LF get a leading `'`. Only the first character is checked.
  Numeric cells are written as plain decimals and are never prefixed.
- Decimals use `BigDecimal.toPlainString()`, so there is no exponent notation and no locale
  grouping. Money has 2 decimals (`HALF_UP`), except the ledger's exact `gross_pnl`. Quantities, prices, strikes, and margin rates
  drop trailing zeros, e.g. `100`, `1.1`, `150`. Dates use ISO `yyyy-MM-dd` and instants ISO-8601
  UTC. Booleans are `true`/`false`, blank when unknown.
- UTF-8 without a byte order mark.
- No auth ids, emails or internal user ids. Never log CSV contents or notes.

### `TRADE_LEDGER`: every filtered closed trade, as recorded

```text
trade_id,account_id,account_name,account_tax_free,symbol,asset_type,option_type,strike_price,
expiry_date,currency,direction,quantity,entry_price,exit_price,fees,margin_rate,margin_interest,
opened_at,closed_at,gross_pnl,recorded_realized_pnl,notes,created_at,updated_at
```

- `gross_pnl` = `(exit - entry) * quantity * multiplier`, negated for `SHORT`. It is exact, with at
  least 2 decimals (`0.005` stays `0.005`), because fractional quantities and 4-decimal prices can
  land between cents. `multiplier` is 100 for options and 1 for stocks.
- `margin_interest` is the whole-holding estimate (`TradeCalculations.marginInterest`), and
  `recorded_realized_pnl = gross_pnl - fees - margin_interest` rounded half-up to cents, as stored on
  the trade. Rounding gross on its own could break that by a cent.
- `notes` is blank unless `includeNotes=true`. The column always exists.
- Unassigned trades have a blank `account_id`, `account_name` `Unassigned`, and `account_tax_free`
  `false`.

### `DISPOSITIONS`: proceeds and cost per closed trade, taxable accounts only

Schedule 3 / Form 8949 style input for an accountant. Trades in tax-free accounts are excluded.
Unassigned trades are included.

```text
trade_id,description,symbol,asset_type,position,quantity,opened_on,closed_on,currency,
proceeds,cost,outlays_and_expenses,gain_loss,account_name
```

- `description`: stocks `"<qty> <SYMBOL>"`, e.g. `100 AAPL`. Options
  `"<qty> <SYMBOL> <expiry> <strike> <CALL|PUT>"`, e.g. `2 AAPL 2025-03-21 150 CALL`.
- `LONG`: `proceeds = exit * qty * multiplier`, `cost = entry * qty * multiplier`.
- `SHORT`: `proceeds = entry * qty * multiplier`, `cost = exit * qty * multiplier`.
- `proceeds` and `cost` are rounded to 2 decimals, `HALF_UP`.
- `outlays_and_expenses` = recorded fees. A trade records a single fee amount, so buying and selling
  commissions both land here instead of being split between `cost` and outlays; the gain is the same
  either way.
- `gain_loss` = `proceeds - cost - outlays_and_expenses`, so every row foots exactly.
- Estimated margin interest is left out. It is a cost of borrowing, not of the sale, and an estimate
  besides; `ANNUAL_SUMMARY` reports it per tax year. So `gain_loss` = recorded realized P/L +
  estimated margin interest, give or take 0.01 from rounding `proceeds` and `cost` separately.

### `ANNUAL_SUMMARY`: the summary sections as one long-format CSV

```text
section,key,label,currency,tax_free,trade_count,winning_trades,losing_trades,gains,losses,fees,
margin_interest,net_realized_pnl
```

`section` is `TOTAL`, `YEAR`, `MONTH`, `ACCOUNT`, `SYMBOL`, `ASSET_TYPE`, `TAX_TREATMENT`, then
`MARGIN_INTEREST_ACCRUED`, in that order with the same rows and ordering as the JSON summary.
`MARGIN_INTEREST_ACCRUED` rows have key `<year>` (or `ALL`), label `Margin interest accrued in <year>`
(or `Margin interest accrued, all years`), and fill only `currency`, `trade_count` and
`margin_interest`.

### `POSITION_SUMMARY`: the position round-ups

```text
symbol,instrument,direction,currency,trade_count,winning_trades,losing_trades,quantity,
average_buy_price,average_sell_price,total_bought,total_sold,fees,margin_interest,net_realized_pnl,
average_net_pnl_per_trade,average_net_pnl_per_unit,average_days_held
```

The JSON `positions` rows, in the same order. Prices and quantity drop trailing zeros; money has 2
decimals.

### `REPURCHASE_REVIEW`: losses with a same-symbol position opened within 30 days

The review list is meant for someone checking superficial loss (CRA) or wash sale (IRS) exposure.
**No adjustments are applied.**

```text
loss_trade_id,symbol,loss_closed_on,loss_currency,loss_amount,loss_account_name,match_trade_id,
match_asset_type,match_direction,match_opened_on,match_account_name,match_account_tax_free,
days_from_loss,possible_same_position
```

- **Loss trades** pass the filters (tax year included), sit in a taxable account (unassigned counts
  as taxable), and have recorded realized P/L `< 0`.
- **Matches** come from all of the caller's trades, in any account including tax-free ones, with
  report filters **ignored**. A match has the same symbol, a different trade id, and
  `opened_at` within `[loss.closed_at - 30 days, loss.closed_at + 30 days]` inclusive. The window
  crosses year boundaries.
- `days_from_loss` = `match.opened_at - loss.closed_at` in days, signed.
- `possible_same_position` = the match has the same `opened_at`, account (including both
  unassigned), and direction as the loss trade. This usually means one position closed in parts.
- One row per (loss, match) pair, sorted by loss `closed_at`, loss id, match `opened_at`, match id.
  Losses without matches are omitted.

### `PDF_REPORT`: the summary as a printable report

A landscape Letter PDF (OpenPDF) with the same numbers as the JSON summary: what the report covers
(year, accounts, symbols, other filters), trade count and close-date range, the disclosure, totals per
currency, margin interest accrued, the position round-ups, by year (all years) or by month (one year),
by account, taxable vs tax-free, and the repurchase review count. Tables repeat their header row on
each page. Text uses the built-in Helvetica (Windows-1252), so characters outside it, such as CJK
account names, do not render.

## Copy guardrails (UI and docs)

- Prefer *tax report*, *accountant export*, *recorded realized P/L*, *proceeds and cost*, and
  *review list*.
- Avoid *official tax document*, *tax filing*, *CRA/IRS compliant*, *verified cost basis*, and
  *taxable gain*.
- Keep this disclosure next to exports:
  > Exports summarize trades recorded in tradelog. They are not official tax slips, tax filings,
  > or tax advice. Amounts are in each trade's recorded currency, with no exchange-rate conversion.

## Known limitations

- **Formula-injection guard:** it checks the leading character only. Every text cell is the account
  owner's own data, so a crafted value can only reach that owner's spreadsheet.
- **No UTF-8 BOM:** Excel can mis-decode non-ASCII text, such as accented account names, when it
  opens the file directly. Importing the file as UTF-8 works.
- **Trade date, not settlement date:** the tax year follows each trade's `closed_at` date, and
  trades store no settlement date. CRA places a disposition in the year it settles (T+1), so a trade
  closed on the last trading day of December can belong to the next CRA tax year.
- **Deleting an account** unassigns its trades (`ON DELETE SET NULL`), and unassigned trades count as
  taxable. Deleting a tax-free account therefore moves its trades into `DISPOSITIONS` and the taxable
  totals.
- **Year list:** the overview lists years with a closed trade. A year whose only activity is margin
  accrual on a position closed later (opened in 2024, closed in 2025) is not listed, though a 2024
  summary request still reports that accrual.
- **Current year:** `Year.now()` on the server (UTC on App Runner), so the new year opens a few hours
  early or late for users outside UTC.

## Not done yet

- **All-years reports for paying users:** a pass covers one year, so all years stays admin-only.
- **FX conversion** (for example, USD trades in CAD at Bank of Canada daily rates). Prod has no
  egress, and `exchange_rates` only has history from when the app started persisting rates.
- **Adjusted cost base across lots, assignments, exercises, corporate actions, transfers.** The
  `Trade` model records closed round trips only.
- **Saved or custom report definitions.**
