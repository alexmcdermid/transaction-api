# Tax Year Pass: Billing, Entitlements, and Reports

A **tax year pass** is a one-time purchase that unlocks tradelog reports and exports for one
calendar tax year, like buying tax software for a filing season. There is no subscription and no
recurring charge. Buying 2025 never unlocks 2024 or 2026.

This replaces the earlier subscription scaffold (`feat/stripe-subscriptions`, transaction-api PR #22
and tradingView PR #32).

## Why Payment Links instead of the Checkout Sessions API

The prod backend runs on App Runner with **VPC egress and no NAT** (see
[private-app-runner-neon.md](private-app-runner-neon.md)). It cannot reach `api.stripe.com`, so any
design where the backend creates Checkout Sessions, Customers, or Prices fails in prod.

Inbound traffic still works, so the backend never calls Stripe:

1. The backend creates a `PENDING` pass row and returns the Stripe **Payment Link** URL with
   `client_reference_id=<pass id>`.
2. The browser goes to Stripe, the customer pays, and Stripe redirects back to `/reports`.
3. Stripe sends a signed webhook to the backend. Signature verification is a local HMAC check. The
   webhook checks that the session came from the tax year pass Payment Link, resolves the pass by
   `client_reference_id`, and marks it `PAID`.

Dev and local use the same flow with a test-mode Payment Link, so there is one code path.

## Data model

`tax_year_passes` (migration `V18__tax_year_passes.sql`). Each row is one purchase attempt.

| Column | Notes |
| --- | --- |
| `id` | UUID. Also the Payment Link `client_reference_id`. Unguessable. |
| `user_id` | FK to `users.id` (internal UUID, not the auth id). |
| `tax_year` | Calendar year of trade `closed_at` dates. `CHECK (tax_year >= 2000)`. |
| `status` | `PENDING`, `PROCESSING`, `PAID`, `FAILED`, `REFUNDED`. A `CHECK` allows only these, so a typo in hand-written SQL fails at once instead of making that user's overview and pass list fail to load. |
| `stripe_checkout_session_id` | Unique. Set from the completed checkout session. |
| `stripe_payment_intent_id` | Used to match `charge.refunded`. |
| `stripe_customer_id` | Support lookups only. |
| `amount_total`, `currency` | What Stripe actually charged (minor units, upper-case ISO). Promo codes make this differ from the list price. |
| `paid_at`, `refunded_at` | Audit timestamps. |

Status transitions (`TaxYearPassStatus.canTransitionTo`) are monotonic, so replayed or out-of-order
webhooks are harmless:

```text
PENDING    -> PROCESSING | PAID | FAILED
PROCESSING -> PAID | FAILED | REFUNDED   (a full refund can arrive before a late async success)
FAILED     -> PROCESSING | PAID      (customer retries the same pass)
PAID       -> REFUNDED
REFUNDED   -> (terminal; buying again creates a new PENDING pass)
```

**Entitlement:** a user may read a tax year's reports only while a `PAID` pass exists for that user
and year. `TaxReportService.loadReportData` is the only gate: after validating the tax year, it calls
`TaxYearPassService.requirePaidPass(user, taxYear)` before querying trades, and the error is `403`
with the stable message `Tax year pass required for <year>`. Admins (`app.security.admin-emails`) skip
the pass check. All-years reports (`taxYear: null`) stay admin-only: anyone else gets
`403 Choose a tax year: a tax year pass unlocks one year at a time`.

`User.premium` is unrelated legacy state and is not used for gating.

## Configuration

| Property | Env var | Purpose |
| --- | --- | --- |
| `app.billing.stripe.webhook-secret` | `STRIPE_WEBHOOK_SECRET` | Webhook signing secret (`whsec_...`). |
| `app.billing.tax-year-pass.payment-link-url` | `APP_TAX_YEAR_PASS_PAYMENT_LINK_URL` | Payment Link URL (`https://buy.stripe.com/...`). |
| `app.billing.tax-year-pass.payment-link-id` | `APP_TAX_YEAR_PASS_PAYMENT_LINK_ID` | That Payment Link's id (`plink_...`). The webhook ignores checkout sessions from any other link. |
| `app.billing.tax-year-pass.price-cents` | `APP_TAX_YEAR_PASS_PRICE_CENTS` | Optional display price, e.g. `3900`. |
| `app.billing.tax-year-pass.price-currency` | `APP_TAX_YEAR_PASS_PRICE_CURRENCY` | Optional display currency, e.g. `CAD`. |

Billing is enabled only when the webhook secret, Payment Link URL and Payment Link id are all set.
Leave all three blank to disable it: reports stay locked, `POST .../checkout` returns
`503 Tax year pass checkout is not configured`, and the webhook returns
`503 Stripe webhook is not configured`. `BillingSettings` refuses to start on partial or malformed
configuration: only some of the three set, a non-`whsec_` secret, a non-https link, an id that does
not start with `plink_`, or half a display price. The display price is only for the UI. Stripe is
the source of truth for charges, so keep it in sync with the Payment Link price by hand.

No Stripe secret API key is needed, because the backend makes no Stripe API calls.

## Stripe setup runbook

Do this in test mode for local and for dev, then in live mode for prod. Local and dev each need their
own test-mode Payment Link, because a link has a single redirect URL. Every test-mode event reaches
both (`stripe listen` locally, the webhook endpoint on dev), and each ignores the other's checkout
sessions because the Payment Link ids differ.

1. **Product and price:** Products -> Add product `tradelog Tax Year Pass`. Add a one-time price,
   e.g. 39.00 CAD.
2. **Payment Link:** Payment Links -> New, using that price.
   - Quantity: fixed at 1. Do not let customers adjust quantity.
   - After payment: *Don't show confirmation page* -> redirect to
     `https://<frontend-origin>/reports?checkout=success&session_id={CHECKOUT_SESSION_ID}`
     (local: `http://localhost:5173/reports?checkout=success&session_id={CHECKOUT_SESSION_ID}`).
   - Optional: allow promotion codes. A 100% code gives a zero-amount `PAID` pass, which is handy
     for comps and testing.
   - Optional: enable Stripe Tax for GST/HST once registered. No code change is needed.
   - Copy the link URL into `APP_TAX_YEAR_PASS_PAYMENT_LINK_URL`, and its id (`plink_...`, the end
     of the Payment Link's Dashboard URL) into `APP_TAX_YEAR_PASS_PAYMENT_LINK_ID`.
   - To replace the link, for example for a new price, update both values together and deactivate
     the old link. Sessions completed on the old link after the switch are ignored, so unlock or
     refund those by hand (see [Support](#support)).
   - Receipts are an account setting: turn on Stripe's customer emails for successful payments. The
     app sends no email itself.
3. **Webhook endpoint:** Developers -> Webhooks -> Add endpoint
   `https://<api-origin>/api/v1/billing/stripe/webhook`. Select these events:
   - `checkout.session.completed`
   - `checkout.session.async_payment_succeeded`
   - `checkout.session.async_payment_failed`
   - `charge.refunded`

   Create it at the API version stripe-java pins (`2026-10-28.endive` for stripe-java 34.1.0), and
   match the endpoint to the new version when stripe-java is upgraded. Other versions only get a
   best-effort parse (see API version skew under [Webhook handling](#webhook-handling)). Copy the
   signing secret into `STRIPE_WEBHOOK_SECRET`.
4. **App Runner env:** add the five env vars through GitHub environment secrets.
   `.github/workflows/ci.yml` (dev) and `deploy-prod.yml` (prod) pass them through as optional
   runtime variables: `DEV_STRIPE_WEBHOOK_SECRET`, `DEV_TAX_YEAR_PASS_PAYMENT_LINK_URL`,
   `DEV_TAX_YEAR_PASS_PAYMENT_LINK_ID`, `DEV_TAX_YEAR_PASS_PRICE_CENTS`,
   `DEV_TAX_YEAR_PASS_PRICE_CURRENCY`, with the same names prefixed `PROD_` for prod. An environment
   that has the secret and URL but no id will not start, so add the id first.

   Shared dev App Runner is paused while no PR needs it. Stripe's deliveries to dev fail meanwhile
   and are retried only for a limited time, so test dev checkouts while a PR keeps dev running, or
   resend the event from the Dashboard.

### Local testing

```bash
stripe login
stripe listen --forward-to localhost:8080/api/v1/billing/stripe/webhook
# copy the printed whsec_... into STRIPE_WEBHOOK_SECRET, set the test-mode Payment Link's URL and
# plink_ id, then start the backend
```

Use the app's **Unlock** button so the link carries a real pass id. Then pay with test card
`4242 4242 4242 4242`, any future expiry, and any CVC. `stripe trigger checkout.session.completed`
sends a session that did not come from the Payment Link, which the webhook acknowledges and ignores
by design.

To unlock a year locally without Stripe, use the insert under [Support](#support).

## Webhook handling

`POST /api/v1/billing/stripe/webhook` is public (no session, no CSRF, no legal-agreement gate). The
Stripe signature is the authentication. It verifies `Stripe-Signature` against the raw body with
`Webhook.constructEvent` and the default 5-minute tolerance.

**Payment Link binding:** a checkout session event changes a pass only when the session has
`mode=payment` and its `payment_link` is the configured `plink_` id. The pass id in
`client_reference_id` is visible in the buyer's checkout URL, so without this check it could be
appended to any other Payment Link in the account, such as a cheaper price or a free-trial
subscription that completes with `no_payment_required`. Any other session is logged at `WARN`
(event id, type, `payment_link`, `mode`) and acknowledged with `200` before a pass is looked up.
`charge.refunded` needs no check: it only matches payment intents recorded from bound sessions.

| Event | Effect on the pass resolved by `client_reference_id` |
| --- | --- |
| `checkout.session.*` from another Payment Link, with no `payment_link`, or not in `mode=payment` | No change; no pass is looked up. `WARN`, `200` |
| `checkout.session.completed`, `payment_status=paid` or `no_payment_required` | -> `PAID`; record session, payment intent, customer, amount, currency, `paid_at` |
| `checkout.session.completed`, `payment_status=unpaid` (delayed methods such as ACSS debit) | -> `PROCESSING`; record session, payment intent, customer, amount, currency |
| `checkout.session.async_payment_succeeded` | -> `PAID` |
| `checkout.session.async_payment_failed` | -> `FAILED` |
| `charge.refunded` with `refunded=true` (full refund) | Pass matched by `payment_intent` -> `REFUNDED`, `refunded_at` |
| `charge.refunded` partial refund | No change. Access is kept. |
| anything else | Ignored, `200` |

Rules:

- Responses: `200` on success, on ignored events, on sessions that fail the Payment Link binding,
  and on sessions whose `client_reference_id` is missing, malformed, or unknown. Those are logged
  and acknowledged so Stripe stops retrying; they need manual support. `400` means a bad or missing
  signature. `503 Stripe webhook is not configured` means billing is off.
  `500 Stripe event could not be processed` means an unknown `payment_status` on
  `checkout.session.completed` or a data object that cannot be read; it is logged at `ERROR`, and
  Stripe retries the event. Any other unexpected error is also a `5xx`.
- Rows are locked with a native `SELECT ... FOR UPDATE` (`findByIdForUpdate`,
  `findByStripePaymentIntentIdForUpdate`) during a transition. Native, because Hibernate renders
  `@Lock(PESSIMISTIC_WRITE)` on PostgreSQL as `FOR NO KEY UPDATE`, which the H2 test database cannot
  parse; the two differ only for foreign keys into `tax_year_passes`, and there are none.
- A transition that `canTransitionTo` rejects is a no-op, so replays and out-of-order deliveries are
  safe. Two stale deliveries that it allows are no-ops too: a late `unpaid` completion for a session
  that already failed (`FAILED -> PROCESSING` is for a retry with a new session), and
  `async_payment_failed` from any session other than the one a `PROCESSING` pass is waiting on.
- **Duplicate payment:** if a pass is already `PAID` or `REFUNDED` and a different checkout session
  completes for it, nothing is overwritten. Log a `WARN` with the pass id, session id, and payment
  intent so an operator can refund it in Stripe.
- **API version skew:** stripe-java pins an API version. When the endpoint's version differs,
  `EventDataObjectDeserializer.getObject()` is empty, so fall back to `deserializeUnsafe()`.
- Never log emails, card data, or full payloads. Log only ids (event, pass, checkout session,
  payment intent, payment link), the event type, the session mode, and the outcome.

## Support

The webhook acknowledges cases that need a person and only logs them, at `WARN` from
`StripeWebhookService`:

| Log message contains | What to do |
| --- | --- |
| `was not applied. Refund that payment in Stripe.` | A second payment for a pass that is already `PAID` or `REFUNDED`. Refund the named payment intent in Stripe. |
| `matches no tax year pass` | Usually a refund of another product's charge; nothing to do. If it overtook its checkout event, a pass records that payment intent later: revoke that pass. |
| `not the tax year pass payment link` | A session from another Payment Link. If it bought a tax year pass on a replaced link, unlock that pass or refund the payment; otherwise ignore it. |
| `missing or malformed client_reference_id`, `): no tax year pass` | A payment that names no usable pass. Find the buyer in Stripe, then insert a pass or refund the payment. |

A checkout session's `client_reference_id` in the Stripe Dashboard is the pass id. Recording the
payment intent on a pass by hand lets a later full refund in Stripe revoke it automatically.

```sql
-- A user's passes
SELECT p.id, p.tax_year, p.status, p.stripe_checkout_session_id, p.stripe_payment_intent_id, p.paid_at, p.refunded_at
FROM tax_year_passes p JOIN users u ON u.id = p.user_id
WHERE u.email = '<email>'
ORDER BY p.tax_year DESC, p.created_at DESC;

-- Unlock an existing pass
UPDATE tax_year_passes
SET status = 'PAID', stripe_checkout_session_id = 'cs_...', stripe_payment_intent_id = 'pi_...',
    paid_at = now(), updated_at = now()
WHERE id = '<pass id>' AND status IN ('PENDING', 'FAILED');

-- Unlock a year that has no usable pass. Locally without Stripe, leave the Stripe ids NULL and
-- match the user by auth_id instead.
INSERT INTO tax_year_passes (id, user_id, tax_year, status, stripe_checkout_session_id,
                             stripe_payment_intent_id, paid_at, created_at, updated_at)
SELECT gen_random_uuid(), id, 2025, 'PAID', 'cs_...', 'pi_...', now(), now(), now()
FROM users WHERE email = '<email>';

-- Revoke a pass whose payment was refunded
UPDATE tax_year_passes SET status = 'REFUNDED', refunded_at = now(), updated_at = now()
WHERE id = '<pass id>' AND status = 'PAID';
```

## Billing API

All routes require a session except the webhook.

### `GET /api/v1/billing/tax-year-passes`

The caller's passes, newest tax year first and then newest pass first, for purchase history and
post-checkout polling.

```json
[
  {
    "id": "8a6c...",
    "taxYear": 2025,
    "status": "PAID",
    "amountTotal": 3900,
    "currency": "CAD",
    "paidAt": "2026-02-03T18:22:11Z",
    "refundedAt": null,
    "createdAt": "2026-02-03T18:20:40Z"
  }
]
```

### `POST /api/v1/billing/tax-year-passes/{taxYear}/checkout`

Creates a `PENDING` pass, or reuses the newest `PENDING`/`FAILED` pass for that user and year, and
returns the Payment Link URL for the browser to open.

```json
{ "checkoutUrl": "https://buy.stripe.com/test_abc?client_reference_id=8a6c...&prefilled_email=a%40b.com" }
```

- `client_reference_id` is the pass id. `prefilled_email` is the account email, URL-encoded, and
  omitted when unknown. `+` must be encoded as `%2B`.
- `400`: tax year outside `2000..currentYear`.
- `409`: already `PAID` (`Tax year <year> is already unlocked`) or a payment is `PROCESSING`
  (`A payment for tax year <year> is still processing`).
- `503`: checkout not configured (`Tax year pass checkout is not configured`).

## Reports API

The report endpoints, filters, summary, position round-ups, CSV exports and PDF report are specified
in [tax-reports.md](tax-reports.md). This page adds only who may read them:

- `GET /api/v1/reports/tax-years` is free and adds the pass fields to each year:

  ```json
  {
    "currentTaxYear": 2026,
    "checkoutEnabled": true,
    "price": { "amountCents": 3900, "currency": "CAD" },
    "allYearsUnlocked": false,
    "years": [
      { "taxYear": 2026, "closedTradeCount": 120, "symbols": ["AAPL"], "passStatus": null, "unlocked": false, "purchasable": true },
      { "taxYear": 2025, "closedTradeCount": 412, "symbols": ["AAPL", "MSFT"], "passStatus": "PAID", "unlocked": true, "purchasable": false }
    ]
  }
  ```

  - `passStatus` is the most significant status for that year (PAID > PROCESSING > PENDING > FAILED >
    REFUNDED), or `null`.
  - `unlocked` is `admin || passStatus == PAID`. `allYearsUnlocked` is `admin`.
  - `purchasable` is `checkoutEnabled && passStatus != PAID && passStatus != PROCESSING &&
    2000 <= taxYear <= currentTaxYear`. It ignores admin access, so admins can test checkout.
  - `price` is `null` when no display price is configured.
- `POST /api/v1/reports/summary` and `POST /api/v1/reports/exports` need a `PAID` pass for
  `filters.taxYear` (see Entitlement). Checks run in this order: request-body validation (`400`), the
  tax year range (`400`), the pass (`403`), then account ownership (`403`), so an unowned account id is
  only reported once the year is unlocked.

## Copy guardrails (UI and docs)

- Prefer *tax year pass*, *accountant export*, *recorded realized P/L*, *proceeds and cost*, and
  *review list*.
- Avoid *official tax document*, *tax filing*, *CRA/IRS compliant*, *verified cost basis*, and
  *taxable gain*.
- Keep this disclosure next to exports:
  > Exports summarize trades recorded in tradelog. They are not official tax slips, tax filings,
  > or tax advice. Amounts are in each trade's recorded currency, with no exchange-rate conversion.

## Known limitations

- **Refund before checkout:** a pass learns its payment intent from the checkout event, so a full
  refund delivered before that event matches no pass. It is only logged at `WARN`
  (`... matches no tax year pass ... revoke it by hand`). The pass still unlocks when the checkout
  event arrives, and an operator has to revoke it.
- **Report limitations** (settlement dates, CSV quirks, deleted accounts) are in
  [tax-reports.md](tax-reports.md#known-limitations).
- **Two checkouts racing:** checkout requests for the same user and year that interleave can each
  create a `PENDING` pass. Paying both leaves two `PAID` passes and no duplicate-payment `WARN`. The
  frontend blocks repeat clicks while a checkout starts, so this takes two tabs within milliseconds.

## Not done yet

- **All-years reports for paying users:** they stay admin-only; a pass covers one year.
- **Disputes:** `charge.dispute.*` is not handled. Refund or revoke manually.
- **Admin comps/grants:** use a 100% promotion code for now.
- **Admin view of passes:** the admin page shows no passes (its `Premium` column is unrelated
  legacy state). Use the Stripe Dashboard and the [Support](#support) SQL.
- **Alerts** on the [Support](#support) `WARN` lines, for example a CloudWatch Logs metric filter.
- **Report features** not done yet are listed in [tax-reports.md](tax-reports.md#not-done-yet).
