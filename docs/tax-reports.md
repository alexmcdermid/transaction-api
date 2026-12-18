# Tax Reports

Tax reports summarize a user's closed trades, round them up per position, and export them. Exports
are split in two:

- **Raw CSVs** (`TRANSACTIONS`, `TRADE_LEDGER`, `CLOSED_TRADES`, `OPEN_TRADES`): the recorded data,
  filterable by year, account and ticker, with nothing computed beyond each row's own arithmetic.
- **Computed reports** (`WORKBOOK` as Excel, `PDF_REPORT`): the tracker's figures in each trade's
  currency, next to a **CRA view** in Canadian dollars with pooled average cost, realized gains by tax
  year, superficial losses, option premiums and margin interest.

A report can cover one tax year or all years, and can be narrowed to some accounts, some symbols, or
both: for example one ticker in one year gives its average buy and sell prices, premium collected on
short calls, and margin interest for that year.

**Access:** admin-only for now (`app.security.admin-emails`), so admins can test the reports on their
own trades before they are sold. Every endpoint calls `UserIdResolver.requireAdmin` and answers
`403 Admin access required` to everyone else. Reports always read the caller's own trades; an admin
cannot read another user's reports.

**Next:** a tax year pass (one-time Stripe purchase per tax year, transaction-api PR #33 and
tradingView PR #52) will replace the admin gate for paying users. Those PRs need rebasing onto this
API: the tax year moved from the URL path into the filters, and `taxYear: null` (all years) has to
require a pass for every year it covers, or stay admin-only.

## Data rules

- The tax year is the calendar year of each trade's `closed_at`.
- Amounts stay in each trade's **recorded currency**. Nothing is FX-converted, and every aggregate
  row carries a `currency`.
- Reports read only what each trade stores (prices, quantity, fees, `margin_rate`, dates, recorded
  realized P/L) and its account's name and tax-free flag. User preferences, account default fees and
  margin rates (they only prefill new trades), and trade history snapshots play no part.
- Per-trade money math lives in `TradeCalculations`, shared with `TradeService`, so recorded P/L,
  dashboard stats and reports use the same amounts for each trade.
- Reports deduct a trade's whole margin interest in its closing year, as recorded. The dashboard's
  yearly P/L deducts margin in the year it accrues, so for positions held across a year end it differs
  from `netRealizedPnl` (see `marginInterestAccrued` below).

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
- Checks run in this order: request-body validation (`400`), admin (`403`), `today` for closed and open
  trade exports (`400`), the tax year (`400`), then account ownership (`403`).

## `GET /api/v1/reports/tax-years`

The year picker: every year with at least one closed trade, plus the current year, newest first.
`symbols` lists that year's closed-trade symbols alphabetically, for the symbol picker.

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
{ "reportType": "TRANSACTIONS", "filters": { "taxYear": 2025, "symbols": ["AAPL"] }, "includeNotes": false }
```

- `reportType` is required: `TRANSACTIONS`, `TRADE_LEDGER`, `CLOSED_TRADES` or `OPEN_TRADES` (CSV),
  `WORKBOOK` (Excel), or `PDF_REPORT`.
- `filters` is optional (shape above); none exports every year.
- `today` and `includeTradesClosingToday` only affect `CLOSED_TRADES` and `OPEN_TRADES` (below).
- `includeNotes` only affects `TRADE_LEDGER`, `CLOSED_TRADES` and `OPEN_TRADES`. It is a `Boolean`, so
  omitted or `null` means `false`. It is not a primitive because Jackson 3 fails on `null` primitives
  (`FAIL_ON_NULL_FOR_PRIMITIVES` is on by default).
- Response `200`, `Content-Disposition: attachment; filename="..."`, `X-Content-Type-Options: nosniff`,
  `Cache-Control: no-store`, and the format's `Content-Type`: `text/csv;charset=UTF-8`,
  `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet` or `application/pdf`. The body
  is the file whatever the `Accept` header asks for.
- The frontend calls the API cross-origin, so CORS exposes `Content-Disposition`
  (`Access-Control-Expose-Headers`, set in both `SecurityConfig` and `CorsConfig`) for it to read the
  filename.
- A valid empty CSV is the header row only.

### Closed and open trades

```json
{ "reportType": "OPEN_TRADES", "today": "2026-12-18", "includeTradesClosingToday": true }
```

Every trade stores a `closed_at`, planned or actual, so the close date alone decides which report a trade
is in. Both have the trade ledger's columns; for an open trade the exit price and P/L are the planned ones.

| `closed_at` | `CLOSED_TRADES` | `OPEN_TRADES` |
| --- | --- | --- |
| before `today` | yes | no |
| `today` | only with `includeTradesClosingToday` | only with `includeTradesClosingToday` |
| after `today` | no | yes |

- `today` is required, otherwise `400 Today is required for closed and open trades`. It is the user's
  local date, sent by the client, because the server's date can already be tomorrow.
- `includeTradesClosingToday` omitted or `null` means `false`.
- Filters apply as in every export. `taxYear` still means the closing year, so leave it null for every
  closed or open trade; open trades closing after the current year are only reachable that way.

### Filenames

`tradelog-<year or all-years>-<slug>[-<filters>].<csv|xlsx|pdf>`, so exports for different accounts
or symbols don't overwrite each other in a downloads folder. Slugs: `transactions`, `trade-ledger`,
`closed-trades`, `open-trades`, `workbook` and `report`.

The filter suffix lists, in order: up to two selected account names (lower-case), `unassigned`, up to
three symbols, then any asset type, currency and direction filters (lower-case). Names keep ASCII
letters and digits joined by hyphens, with accents dropped; an account name with nothing left becomes
`account`. Three or more accounts become `<n>-accounts`, four or more symbols `<n>-symbols`, and a
suffix over 60 characters becomes `filtered`. Examples:

- `tradelog-2025-transactions.csv`
- `tradelog-2025-trade-ledger-ibkr-margin-AAPL.csv`
- `tradelog-all-years-workbook-tfsa-unassigned.xlsx`
- `tradelog-2024-report-3-accounts-4-symbols-option.pdf`

### CSV rules, shared by every raw export

- Use Apache Commons CSV (`CSVFormat.DEFAULT`, CRLF records). Never hand-roll quoting.
- **Formula injection:** text cells (symbols, account names, notes) starting with `=`, `+`, `-`,
  `@`, tab, CR, or LF get a leading `'`. Only the first character is checked. Numeric cells are
  written as plain decimals and are never prefixed.
- Decimals use `BigDecimal.toPlainString()`, so there is no exponent notation and no locale
  grouping. Money has 2 decimals (`HALF_UP`), except exact amounts (`gross_pnl`, `gross_amount`),
  which keep every decimal with at least 2. Quantities, prices, strikes and margin rates drop
  trailing zeros, e.g. `100`, `1.1`, `150`. Dates use ISO `yyyy-MM-dd` and instants ISO-8601 UTC.
  Booleans are `true`/`false`, blank when unknown.
- UTF-8 without a byte order mark.
- No auth ids, emails or internal user ids. Never log CSV contents or notes.

### `TRANSACTIONS` (CSV): both sides of every round trip

```text
transaction_id,trade_id,date,action,account_id,account_name,account_tax_free,symbol,asset_type,
option_type,strike_price,expiry_date,currency,quantity,price,multiplier,gross_amount,fees,
related_trade_id
```

A trade records one closed round trip, so each gives two rows: `<trade_id>-open` on `opened_at` and
`<trade_id>-close` on `closed_at`. Rows sort by date, opening rows before closing rows on a day, then
by trade id. With a tax year, only rows dated in that year are listed: a trade opened in December and
closed in January has its opening row in one year's file and its closing row in the next.

- `action`: shares `BUY` / `SELL` (long) or `SELL_SHORT` / `BUY_TO_COVER` (short); options
  `BUY_TO_OPEN` / `SELL_TO_CLOSE` or `SELL_TO_OPEN` / `BUY_TO_CLOSE`. An option's close is
  `EXPIRED` or `ASSIGNED` instead when inferred (see below).
- `gross_amount` = `price * quantity * multiplier`, exact.
- `fees`: the round trip's one recorded fee, on the closing row; `0.00` on the opening row.
- `related_trade_id`: on an `ASSIGNED` row, the share trade the option settled into.
- **Inferring expiries and assignments.** Trades store no close reason. An option closed at a price of
  `0` is `ASSIGNED` when a share trade in the same account settles it at the strike on the option's
  close date: a written call when shares are sold at the strike that day, a written put when shares
  are bought at the strike that day. Otherwise it is `EXPIRED`. Bought options are never read as
  exercised.

### `TRADE_LEDGER` (CSV): every filtered closed trade, as recorded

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

### `WORKBOOK` (Excel): the computed report

One `.xlsx` with these sheets. Numbers are real numbers with a display format (money `#,##0.00`,
prices up to 4 decimals, rates 4 decimals, dates `yyyy-mm-dd`), so they sum and sort; text is always
text, never a formula.

| Sheet | Contents |
| --- | --- |
| Summary | What it covers, the disclosure and CRA notes, the **CRA view by tax year** (proceeds, cost, outlays, gains, losses, superficial losses denied, net capital gain for Schedule 3, the tracker's lot view net, their difference, option premiums net, margin interest), and the tracker's totals in recorded currency. |
| CRA gains | Every taxable disposition in CAD: shares (pooled cost), short sales, options. |
| CRA cost ledger | Per symbol, one row per pooled share transaction with shares held, total cost and average cost after it; an opening balance row for a single year. |
| Superficial losses | Every losing share sale with shares bought within 30 days, shares held after day 30, the denied amount and where it went. |
| Option premiums | Every written option: premium, cost to close, fees, net, outcome (bought back, expired, assigned) and whether it was written in an earlier year. |
| Margin interest | Estimated interest per year and currency, in CAD at the year's average rate. |
| Lot view | The tracker's per-trade lots in recorded currency and in CAD, tax-free accounts included and flagged. |
| Positions | The position round-ups (`positions` in the summary). |
| Tracker summary | The summary sections: total, year, month, account, symbol, asset type, tax treatment. |
| Repurchase review | Taxable losses paired with same-symbol positions (any instrument) opened within 30 days. Past 100,000 pairs it is a note asking to narrow the filters. |
| USD-CAD rates | The Bank of Canada rates the CRA view used. |

### `PDF_REPORT`: the summary as a printable report

A landscape Letter PDF (OpenPDF) with: what the report covers (year, accounts, symbols, other
filters), trade count and close-date range, the disclosure, totals per currency, margin interest
accrued, the **CRA view by tax year** in CAD with its notes, the position round-ups, by year (all
years) or by month (one year), by account, taxable vs tax-free, and the repurchase review count. Tables
repeat their header row on each page. Text uses the built-in Helvetica (Windows-1252), so characters
outside it, such as CJK account names, do not render.

## CRA view

The workbook and PDF compute a CRA-style view of the caller's **taxable** trades (tax-free accounts are
excluded; unassigned trades count as taxable). It is an aid for an accountant, not a tax filing.

- **Currency.** Every amount is converted to CAD at the Bank of Canada daily USD/CAD rate (series
  `FXUSDCAD`) of its own date: purchases at the buy date, sales at the sale date. A day without a rate
  (weekend, holiday) uses the latest earlier business day, up to 7 days back; a longer gap answers
  `422`. History since 2017 ships in `src/main/resources/fx/bank-of-canada-usd-cad.csv` (source: Bank
  of Canada); later days come from the app's daily rate feed in `exchange_rates`. Refresh the file
  from `https://www.bankofcanada.ca/valet/observations/FXUSDCAD/json?start_date=2017-01-01` when the
  feed has gaps.
- **Scope.** Cost is pooled across accounts and superficial losses look at every account and past the
  year end, so the CRA view reads every trade of the symbols in scope, in every year. Only the symbol
  filter narrows it; account, asset type, currency and direction filters don't apply.
- **Shares (long)** are pooled per symbol at average cost (adjusted cost base). A sale's gain is
  proceeds - average cost of the shares sold - fees. Same-day buys are processed before sales.
- **Superficial loss.** Each losing share sale is checked against shares of the symbol bought from 30
  days before to 30 days after it, and held at the end of day 30, in any account including tax-free
  ones. Denied = `loss * min(sold, bought, held) / sold`. The denial follows the substitute shares:
  those bought in the window (other than the sold trade) and still held after it, split by quantity.
  A taxable substitute bought by the sale date is already in the pool, so its part is added to the
  pool's cost at the sale; one bought later gets its part when it is bought, so shares sold in between
  aren't affected; a tax-free substitute's part is lost. When the only substitutes are shares held from
  before the window, their account split decides. Allowable gain or loss = gain or loss + denied.
- **What gets converted.** Only what the period needs: its dispositions, and the pooled share history
  behind them. An unrelated trade in another year needs no rate. The rates sheet lists exactly the rates
  applied. A finished year's average rate (for margin interest) needs rates from its first week through
  its last; otherwise the export answers `422`.
- **Short sales** are each their own disposition when covered: proceeds at the short sale's date,
  cost at the cover's date. They are not checked for superficial losses.
- **Options** are each their own disposition when closed. A written option is recognized net at close
  (premium - cost to close - fees), as the tracker records it. Under s.49(1) of the Income Tax Act a
  premium belongs to the year the option was written, so options written in an earlier year than they
  closed are flagged for the accountant. An **assigned written call** adds its premium to the proceeds
  of the share sale it settled into, and an **assigned written put** takes its premium off the cost of
  the shares bought; its fees follow the premium.
- **Margin interest** is the tracker's estimate (entry notional * rate * days held / 365) accrued in
  each year, converted at the year's average Bank of Canada rate, and kept on its own line: it is not
  netted into gains. Claim what your broker actually charged.
- **Lot view.** The tracker treats each recorded round trip as its own lot. The workbook shows both;
  they can disagree per sale (pooled average cost, superficial losses) even when the year totals match.
  The pooled view is the one to file with.

## Copy guardrails (UI and docs)

- Prefer *tax report*, *accountant export*, *recorded realized P/L*, *proceeds and cost*, and
  *review list*.
- Avoid *official tax document*, *tax filing*, *CRA/IRS compliant*, *verified cost basis*, and
  *taxable gain*.
- Keep this disclosure next to exports:
  > Exports summarize trades recorded in tradelog. They are not official tax slips, tax filings,
  > or tax advice. The tracker's figures are in each trade's recorded currency; the CRA view is in
  > Canadian dollars at Bank of Canada daily rates.

## Known limitations

- **Round trips, not fills.** Trades record one entry and one exit, so partial fills, adds to a
  position and partial closes only appear as separate trades. Positions that are still open aren't
  recorded at all, so they are missing from pooled cost and from superficial-loss holdings.
- **Fees** are recorded once per round trip and applied at the close, not split between purchase cost
  and sale outlays. Gains over a position's life are the same; a year boundary can shift them.
- **Assignments are inferred** from same-day share trades at the strike, in the same account and
  currency, each share trade settling at most its own quantity (100 shares per contract). Exercises of
  bought options aren't inferred.
- **Capital vs business income.** The CRA view assumes trades are on capital account. Frequent trading
  can make gains business income instead, which changes how they're reported.
- **Affiliated persons.** Superficial losses only look at the caller's own accounts, not a spouse's or
  a corporation's.
- **Formula-injection guard:** it checks the leading character only. Every text cell is the account
  owner's own data, so a crafted value can only reach that owner's spreadsheet.
- **No UTF-8 BOM:** Excel can mis-decode non-ASCII text, such as accented account names, when it
  opens a CSV directly. Importing the file as UTF-8 works.
- **Trade date, not settlement date:** the tax year follows each trade's `closed_at` date, and
  trades store no settlement date. CRA places a disposition in the year it settles (T+1), so a trade
  closed on the last trading day of December can belong to the next CRA tax year.
- **Deleting an account** unassigns its trades (`ON DELETE SET NULL`), and unassigned trades count as
  taxable. Deleting a tax-free account therefore moves its trades into the taxable totals.
- **Year list:** the overview lists years with a closed trade. A year whose only activity is margin
  accrual on a position closed later (opened in 2024, closed in 2025) is not listed, though a 2024
  summary request still reports that accrual.
- **Current year:** `Year.now()` on the server (UTC on App Runner), so the new year opens a few hours
  early or late for users outside UTC.

## Not done yet

- **Paid access** for non-admins: the tax year pass PRs (see the top of this page).
- **Close reasons on trades** (closed, expired, assigned, exercised), if inference turns out wrong.
- **Corporate actions, transfers in kind, and other currencies** than USD and CAD.
- **Saved or custom report definitions.**
