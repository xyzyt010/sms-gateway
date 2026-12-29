# API (`/api/v1`)

Full machine-readable spec: **`backend/openapi.json`** (also served live at
`GET /api/v1/openapi.json`, authenticated). The notes below cover semantics
the schema alone does not.

## Auth

Every endpoint except `GET /api/v1/health` (and `GET /`) requires one of:

- `Authorization: Basic base64(username:password)` — from the app's Server panel
- `Authorization: Bearer <token>` — same panel

`401` responses include `WWW-Authenticate: Basic`. Rate limit: 429 after the
per-IP budget (default 300 req/min, burst = budget).

## Base URLs

One per enabled interface: `https://<address>:<port>` (scheme follows the
app's TLS toggle). Loopback is ideal for `adb forward`. IPv6 literals are
bracketed.

## Endpoints

| Method & path | Purpose |
|---|---|
| `GET /api/v1/health` | Public: `{status, version, device_name, scheme}` |
| `GET /api/v1/status` | Full status: listeners, fingerprint, counts, last-activity times, recent events |
| `GET /api/v1/interfaces` | Interfaces with API/discovery toggles + live listeners |
| `GET /api/v1/config` | Redacted config (never secrets) |
| `GET /api/v1/diagnostics` | Transparency bundle: auth counters, recent events, log tail |
| `GET /api/v1/tls-cert` | `{cert_pem, fingerprint_sha256}` for pinning bootstrap |
| `GET /api/v1/sim` | `[{slot, subscription_id, carrier, state}]` |
| `GET /api/v1/messages` | List (newest first): `limit` (≤1000), `offset`, `sender` (substring), `direction=in\|out`, `status`, `sim`, `since` (epoch ms, inclusive), `before` (epoch ms, exclusive — older messages) |
| `GET /api/v1/messages/{id}` | One message (full body) |
| `GET /api/v1/messages/{id}/status` | `{status, sent_result_code, delivery_result_code, error}` |
| `POST /api/v1/messages/{id}/read` | Mark inbound message read |
| `GET /api/v1/messages/stream` | SSE: `data: {"type":"event","event":{...},"message":{...}}` (+ `call` for call events) + heartbeats |
| `POST /api/v1/messages/send` | Queue SMS: `{"to","body","simSlot"?}` → `202 {id,status,sim_slot,segments}` |
| `GET /api/v1/calls` | List calls (newest first): `limit` (≤1000), `offset`, `peer` (substring), `direction=in\|out`, `state`, `sim`, `since`, `before` |
| `POST /api/v1/calls` | Queue an outbound call: `{"to","simSlot"?}` → `202 {id,status:"queued",to,direction,sim_slot,...}` |
| `GET /api/v1/calls/{id}` | One call record (state, timestamps, duration, muted, disconnect_cause, error…) |
| `POST /api/v1/calls/{id}/answer` | Answer a ringing inbound call → `202` command |
| `POST /api/v1/calls/{id}/reject` | Reject a ringing inbound call → `202` command |
| `POST /api/v1/calls/{id}/hangup` | End a live call, or cancel a queued outbound call before it is placed |
| `POST /api/v1/calls/{id}/hold` \| `unhold` | Hold / resume an active call (**default dialer only**, else `409 default_dialer_required`) |
| `POST /api/v1/calls/{id}/mute` \| `unmute` | Mute / unmute the microphone (**default dialer only**) |
| `POST /api/v1/calls/{id}/route` | `{"route":"earpiece"\|"speaker"\|"bluetooth"\|"wired"}` (**default dialer only**) |
| `POST /api/v1/calls/{id}/dtmf` | `{"digits":"0-9*#"}` during an active call (**default dialer only**) |
| `GET /api/v1/calls/stream` | Alias of the SSE stream (`/api/v1/events/stream` also works); call events carry the full `call` object |
| `GET /api/v1/calls/commands` | Inspect queued/executed call commands: `limit`, `offset`, `callId` |
| `GET /api/v1/calls/commands/{cmdId}` | One command + its execution result (`pending → dispatched → done\|failed` + `detail`) |
| `GET /api/v1/events` | Audit history: `limit`, `offset`, `since`, `type` (substring) |

`/api/v1/status` additionally reports `counts.calls_inbound`,
`counts.calls_outbound`, `counts.calls_live`, `counts.call_commands_pending`
and a `telephony` object (`default_dialer`, `can_place_calls`,
`can_answer_calls`, `can_read_call_log`) pushed by the Android app.

A dev-only endpoint `POST /api/v1/dev/inject-call` (`{"from","simSlot"?}`)
simulates a ringing inbound call when the gateway runs with `simulate=true`
(host/testing only — always `404` in the Android app).

Message statuses: `queued → sending → sent → delivered` or `failed`;
inbound: `received → read`. Android result codes follow `SmsManager`
(`-1` = OK); failures include a human-readable `error` (e.g.
`RESULT_ERROR_NO_SERVICE`).

## Older messages (received while the gateway was off)

The message store is persistent (`messages.json` in the app-private data
dir) and messages are listed **newest-first by `timestamp_ms`**, regardless
of when they were inserted. Messages that arrived while the gateway was not
running are brought in automatically and served by the same API:

- **Pending queue:** SMS received by the app's broadcast receiver while the
  service/core is stopped are stored durably and imported on the next start
  (original timestamp preserved).
- **Phone inbox backfill:** with `READ_SMS` granted and *Settings → Messages →
  Import SMS history* enabled (default on), the service imports the newest
  500 inbox messages on first sync, then incrementally imports new rows on
  every start (and every ~15 s while running). This covers messages received
  while the app was force-stopped, while the phone was off, or before the app
  was installed. Already-captured messages are deduplicated; per-SIM
  attribution uses the inbox `sub_id` when the ROM exposes it.
- **Dedup:** same sender + body + timestamp within 3 s is stored once.

To page through history, either use `offset` or walk backwards with
`before=<oldest timestamp_ms you already have>`:

```bash
curl -k -u "$USER:$PASS" "https://192.168.1.50:8080/api/v1/messages?limit=50"
curl -k -u "$USER:$PASS" "https://192.168.1.50:8080/api/v1/messages?limit=50&before=<oldest timestamp_ms>"
```

The inbox backfill is local-only: it reads Android's `Telephony.Sms.Inbox`
provider inside the app process and never transmits anything. Turning the
setting off stops future imports; the gateway still receives new SMS live.

## Calls (optional) — states, commands and Android limits

Call records live in `calls.json` and are listed newest-first by `timestamp_ms`
(ties: `created_at_ms`). States:

- outbound: `queued` (accepted by the API, command pending) → `dialing` →
  `active` → `held` (toggled) → `ended` | `failed`
- inbound: `ringing` → `active` → `held` → `ended`; or `missed` / `rejected`
- `held` can only be reached through hold/unhold; terminal states
  (`ended`, `missed`, `rejected`, `failed`) never change again.
- `source` is `api` (queued through `POST /calls`), `device` (telephony state
  monitor, non-default-dialer mode), `incall` (default-dialer `InCallService`),
  `call_log` (history backfill) or `simulate`. `provider_id` is the Android
  `CallLog` row id for `call_log` rows.
- Calls that were still live when the Rust core process died are closed as
  `ended` with `disconnect_cause: "gateway_restarted"` on the next start;
  unfinished commands are marked `failed` and are never replayed (at-most-once
  so a restart can never dial or answer twice).

How control works: the Rust core never touches telephony itself. Each control
request enqueues a `CallCommand`; the Android app polls the queue over JNI
(`nativeTakeCallCommands`, marking commands `dispatched` atomically) and
reports the outcome back (`nativeReportCallCommand`). `GET /api/v1/calls/commands`
shows exactly what was queued, dispatched, succeeded or failed (`detail` holds
the reason, e.g. `CALL_PHONE permission not granted`).

Validation and safety:

- `POST /api/v1/calls` accepts the same phone-number charset as SMS (3–32
  chars, optional leading `+`, digits/space/`-`/`.`/`()`), **rejects MMI and
  service codes** (`*`, `#`) with `400 invalid_destination`, rejects the most
  common emergency numbers with `400 emergency_number_forbidden`, and
  re-checks emergency numbers on-device (`TelephonyManager.isEmergencyNumber`
  on Android 10+, plus a static list) before dialing. Unknown `simSlot` →
  `400`.
- User-initiated dialing in the app's dial pad is never filtered: when the
  app is the default dialer it must be able to place emergency calls (always
  via `TelecomManager.placeCall`).

What works without being the default dialer (the normal mode): `POST /calls`
(needs `CALL_PHONE`), live call events via the telephony state monitor (needs
`READ_PHONE_STATE`; caller number only when Android exposes it, typically with
`READ_CALL_LOG`), `answer` via `TelecomManager.acceptRingingCall()`, and
`reject`/`hangup` via `TelecomManager.endCall()` — all best effort, need
`ANSWER_PHONE_CALLS`, and reject/end without the role require Android 9+.
`hold`, `unhold`, `mute`, `unmute`, `route` and `dtmf` return
`409 default_dialer_required` unless *Settings → Calls → Default dialer* is
active (`telephony.default_dialer` in `/status`). In this mode a call that
ends while still ringing is recorded as `missed` (the public three-state
telephony callback cannot tell caller hang-up from a local decline); as the
default dialer the app sees the real `DisconnectCause` and records `rejected`
vs `missed` separately. Outbound calls placed by other dialers in
non-default mode are recorded with an empty `peer` until the call-log backfill
adds the history row.

With the optional default-dialer role, `InCallService` receives the real
`Call` objects, shows incoming/ongoing call notifications and the in-call
screen, and supports hold, mute, audio route and DTMF. **Cellular call audio
is never captured or streamed** — Android has no public API for a normal app
to do that, and the audio stays on the phone's own telephony audio path.

Other transitions: `answer`/`reject` require state `ringing` (`409
call_not_ringing`), `hangup` requires a non-terminal call (`409 call_not_live`),
`hold` requires `active`, `unhold` requires `held`, `dtmf` requires `active`
(otherwise `409 call_not_active` / `call_not_held`). `hangup` on a `queued`
call cancels the pending `place` command before it is ever dispatched
(`202`, command state `done`, call state `ended`, cause `cancelled`); once the
command was dispatched, hangup is queued as a normal command. If placing
fails, the call becomes `failed` with `disconnect_cause: "command_failed"` and
the error in `error`.

Call history backfill: with `READ_CALL_LOG` granted and *Settings → Calls →
Import call history* on (default), the service imports the newest 300 call-log
rows on first sync and then new rows incrementally (every ~15 s and on each
start). Row types map to `incoming` (duration>0 → `ended`, else `missed`),
`missed`, `outgoing`, `rejected`, `blocked` (`rejected`/`blocked`),
`voicemail` (`ended`/`voicemail`) and `answered externally`. Rows are
deduplicated by provider id and merged with live-captured calls that overlap
within 10 s (real duration is filled in when the live call lacked it).

## Sending semantics

- Validation: destination (phone-number charset, ≥3 digits or short-code
  characters `*`/`#`), body 1–16000 chars, `simSlot` must exist when SIMs are
  known (unknown slot → `400`). Omitting `simSlot` picks slot 0/first SIM.
- `202` means *queued on the phone*, not sent. Poll
  `GET /api/v1/messages/{id}/status` or subscribe to the SSE stream.
- Multi-part bodies are split by Android (`segments` estimates the count).

## Errors

JSON always: `{"error": "<code>"}` with codes `unauthorized`, `rate_limited`,
`invalid_destination`, `emergency_number_forbidden`, `invalid_body`,
`invalid_json`, `invalid_route`, `invalid_dtmf`, `message_not_found`,
`call_not_found`, `command_not_found`, `call_not_ringing`, `call_not_live`,
`call_not_active`, `call_not_held`, `default_dialer_required`, `not_found`
(+ a plain message for unknown SIM slots via the `400` path). Conflict codes
(`call_*`, `default_dialer_required`) use HTTP `409`; unknown ids use `404`.

## Examples

```bash
# list inbound from a sender, newest first
curl -k -u "$USER:$PASS" "https://192.168.1.50:8080/api/v1/messages?direction=in&sender=+1555&limit=20"

# send on the second SIM and watch delivery
curl -k -u "$USER:$PASS" -X POST https://192.168.1.50:8080/api/v1/messages/send \
  -H 'content-type: application/json' -d '{"to":"+15550001111","body":"test","simSlot":1}'

# stream events (messages + calls)
curl -k -u "$USER:$PASS" https://192.168.1.50:8080/api/v1/messages/stream

# calls: place, poll state, hang up, list history
curl -k -u "$USER:$PASS" -X POST https://192.168.1.50:8080/api/v1/calls \
  -H 'content-type: application/json' -d '{"to":"+15550001111","simSlot":0}'
curl -k -u "$USER:$PASS" https://192.168.1.50:8080/api/v1/calls?limit=20
curl -k -u "$USER:$PASS" -X POST https://192.168.1.50:8080/api/v1/calls/<id>/hangup
curl -k -u "$USER:$PASS" https://192.168.1.50:8080/api/v1/calls/commands?callId=<id>
```

Python/Rust/JS clients only need HTTPS + Basic/Bearer — see
`clients/python/smsgateway_client.py` for a complete stdlib implementation
to port from.
