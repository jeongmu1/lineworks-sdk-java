# ADR-0002: Classify token renewal failures and bound requests with exponential backoff

- Status: Accepted
- Date: 2026-12-25
- Related: #14, #28, #29

## Context

In the first implementation, a renewal that kept failing sent a token request on every call. Measured against a
local mock server:

| Situation | Calls | Token requests |
|---|---|---|
| Wrong client_secret (400 every time) | 1000 | 1000 |
| 429 every time, refresh token present | 100 | 200 |
| `expires_in` 60 seconds, `margin` 5 minutes | 1000 | 1000 |
| API keeps answering 401, caller calls `invalidate()` every time | 599 | 599 |

On a real tenant this can hit the rate limit or get the account suspended. Also, every JWT error is
`400 invalid_request` whatever the cause, and sending it again never succeeds.

## Decision

### 1. Failure classes

| Class | Response | Behavior |
|---|---|---|
| Refresh token problem | 4xx on the refresh path (except 429 and 408), broken 2xx | Drop the refresh token and get a new token with a JWT |
| Permanent | 4xx on the JWT path (except 429 and 408) | No retry; back off |
| Transient | 429, 408, 5xx, no response, broken 2xx on the JWT path | No fallback to JWT. Return a usable token if there is one, otherwise fail. Back off either way |

### 2. Exponential backoff

- Start at `retryInterval` (default 1 second) and double after each failure. A success resets it.
- Cap: `maxRetryInterval` (default 5 minutes) for permanent failures, and
  `min(max(1 minute, retryInterval), maxRetryInterval)` for transient ones.
- No requests are sent while backing off. A usable cached token is returned; otherwise the last failure is thrown
  again.
- `build()` rejects `retryInterval > maxRetryInterval`.

### 3. One attempt during backoff

When a failure would first become visible to the caller, one request is sent even during backoff: right after the
cached token becomes unusable with time, or right after the first `invalidate()`. This happens at most once per
token, and a failed attempt does not change the backoff schedule.

### 4. Margin cap

The margin actually used is `max(min(margin, lifetime / 2), safetyMargin)`. Even if `margin` is longer than the
token lifetime, the token is renewed at most once per half lifetime. A warning is logged once when the margin is
reduced.

### 5. Delay for repeated invalidate

- Repeated `invalidate()` calls are delayed from the second one on. The delay grows like the failure backoff and is
  capped at the transient cap.
- During the delay, `getToken()` throws `LineWorksAuthException` (status 0, error `invalidate_backoff`). The
  invalidated token is never returned again.
- A warning is logged on the third call in a row. If the API keeps answering 401 with new tokens, the cause is likely
  permissions, the bot settings, or a shared refresh token.
- The count resets when a token survives one minute without being invalidated.

### 6. Measuring time

The remaining time of a token is `min(lifetime − monotonic elapsed time, expiresAt − wall clock now)`. When the
clock moves backward or the machine sleeps and wakes up, the result can only be wrong toward renewing early. Retry
intervals use monotonic time only.

## Options considered

| Option | Why rejected |
|---|---|
| Fixed retry interval | 8,640 requests a day with a wrong client_secret, about 30 times more than exponential backoff |
| 5-minute cap for transient failures too | Calls keep failing for up to 5 minutes after the server recovers |
| Make the transient cap a setting | Adds a setting with little use |
| Count invalidate calls with the failure backoff counter | Every successful renewal resets it, so it has no effect |
| Return the invalidated token during the delay | Breaks the `invalidate()` contract of never handing back a rejected token |
| Block callers until the delay ends | Caller threads stall for up to the cap |
| Document it instead of the one attempt during backoff | Calls keep failing until the backoff ends even after the server recovers |
| Silently cap an invalid `retryInterval` | Hides the configuration mistake |

## Consequences

Better (measured against a mock server):

- One day with a wrong client_secret: about 300 requests (86,400 before)
- 401 from the API for 10 minutes: 11 requests (599 before)
- 1-hour token, 503 from 55:00, recovery at 59:10: 0 failed calls (33 without the one attempt)

Costs:

- After an outage ends, calls can still fail for the rest of the backoff: up to 1 minute for transient failures and
  up to `maxRetryInterval` for permanent ones.
- Status 0 on `LineWorksAuthException` no longer always means "no response". Use `getError()` to tell the cause
  apart (`invalidate_backoff`).
- More state (backoff step, invalidate count, one-attempt flag) means more work to verify concurrency.
