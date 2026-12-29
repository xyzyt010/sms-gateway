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
| `GET /api/v1/messages` | List: `limit` (≤1000), `offset`, `sender` (substring), `direction=in\|out`, `status`, `sim`, `since` (epoch ms) |
| `GET /api/v1/messages/{id}` | One message (full body) |
| `GET /api/v1/messages/{id}/status` | `{status, sent_result_code, delivery_result_code, error}` |
| `POST /api/v1/messages/{id}/read` | Mark inbound message read |
| `GET /api/v1/messages/stream` | SSE: `data: {"type":"event","event":{...},"message":{...}}` + heartbeats |
| `POST /api/v1/messages/send` | Queue SMS: `{"to","body","simSlot"?}` → `202 {id,status,sim_slot,segments}` |
| `GET /api/v1/events` | Audit history: `limit`, `offset`, `since`, `type` (substring) |

Message statuses: `queued → sending → sent → delivered` or `failed`;
inbound: `received → read`. Android result codes follow `SmsManager`
(`-1` = OK); failures include a human-readable `error` (e.g.
`RESULT_ERROR_NO_SERVICE`).

## Sending semantics

- Validation: destination (phone-number charset, ≥3 digits or short-code
  characters `*`/`#`), body 1–16000 chars, `simSlot` must exist when SIMs are
  known (unknown slot → `400`). Omitting `simSlot` picks slot 0/first SIM.
- `202` means *queued on the phone*, not sent. Poll
  `GET /api/v1/messages/{id}/status` or subscribe to the SSE stream.
- Multi-part bodies are split by Android (`segments` estimates the count).

## Errors

JSON always: `{"error": "<code>"}` with codes `unauthorized`, `rate_limited`,
`invalid_destination`, `invalid_body`, `invalid_json`, `message_not_found`,
`not_found` (+ a message for unknown SIM slots via the `400` path).

## Examples

```bash
# list inbound from a sender, newest first
curl -k -u "$USER:$PASS" "https://192.168.1.50:8080/api/v1/messages?direction=in&sender=+1555&limit=20"

# send on the second SIM and watch delivery
curl -k -u "$USER:$PASS" -X POST https://192.168.1.50:8080/api/v1/messages/send \
  -H 'content-type: application/json' -d '{"to":"+15550001111","body":"test","simSlot":1}'

# stream events
curl -k -u "$USER:$PASS" https://192.168.1.50:8080/api/v1/messages/stream
```

Python/Rust/JS clients only need HTTPS + Basic/Bearer — see
`clients/python/smsgateway_client.py` for a complete stdlib implementation
to port from.
