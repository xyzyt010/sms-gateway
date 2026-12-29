// Node.js (>=18) example for the fully-local SMS Gateway.
// No dependencies: global fetch + built-in https option for the
// self-signed local certificate. In production, pin the fingerprint
// (GET /api/v1/tls-cert) instead of rejectUnauthorized:false globally.
//
// Usage: node example.mjs <baseUrl> <username> <password> [to] [body]

const [, , baseUrl, username, password, to, body] = process.argv;
if (!baseUrl || !username || !password) {
  console.error("usage: node example.mjs <baseUrl> <username> <password> [to] [body]");
  process.exit(2);
}

process.env.NODE_TLS_REJECT_UNAUTHORIZED = "0"; // dev convenience for the self-signed cert — pin in real use

const auth = "Basic " + Buffer.from(`${username}:${password}`).toString("base64");

async function api(path, init = {}) {
  const res = await fetch(baseUrl.replace(/\/$/, "") + path, {
    ...init,
    headers: { Authorization: auth, "content-type": "application/json", ...(init.headers || {}) },
  });
  const text = await res.text();
  if (!res.ok) throw new Error(`HTTP ${res.status}: ${text}`);
  return JSON.parse(text);
}

console.log("health:", await api("/api/v1/health"));
const messages = await api("/api/v1/messages?limit=5");
console.log("latest messages:", messages.total);
for (const m of messages.messages) console.log(`  ${m.direction} ${m.peer} [${m.status}] ${m.body.slice(0, 60)}`);

if (to && body) {
  const queued = await api("/api/v1/messages/send", { method: "POST", body: JSON.stringify({ to, body }) });
  console.log("queued:", queued);
}
