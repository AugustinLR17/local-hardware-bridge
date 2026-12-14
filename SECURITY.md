# Security Policy & Hardening Guide

Local Hardware Bridge (LHB) bridges web applications running in a user's browser with local workstation peripherals (printers and serial ports). Because it exposes a local HTTP/WebSocket daemon capable of printing and serial I/O, proper origin isolation and authentication are critical in enterprise deployments.

## Supported Versions

| Version | Supported |
|---------|-----------|
| `2.4.x` (current) | Yes — active security and bug fixes |
| `< 2.4.0` | No — upgrade to the latest `2.4.x` release |

---

## 1. Localhost (`127.0.0.1`) Security Model

- By default, LHB binds exclusively to **`127.0.0.1:57212`** (loopback only). Remote hosts on the LAN cannot reach the daemon.
- **Never set `server.bind` / `LHB_BIND` to `0.0.0.0`** unless you explicitly require a shared network print/serial gateway **and** you simultaneously enable:
  1. TLS (`server.tls.enabled: true`) with a trusted certificate,
  2. Global token authentication (`server.authentication.enabled: true` / `LHB_TOKEN`),
  3. Strict CORS allowlist (`server.cors.allowAllOrigins: false` / `LHB_ALLOWED_ORIGINS`), and
  4. OS firewall rules restricting TCP `57212` to authorized subnets.
- The bridge runs unprivileged under the interactive user account on Windows (per-user installer in `%LOCALAPPDATA%`) or a dedicated unprivileged service user on Linux (`systemd` + `lp`/`dialout` group membership).

---

## 2. Chromium Private Network Access (PNA)

Modern Chromium-based browsers (Chrome, Microsoft Edge, Brave) enforce the [Private Network Access (PNA)](https://wicg.github.io/private-network-access/) specification: when a public or intranet **HTTPS** web application (such as an ERP or WMS) sends a `fetch` / `XMLHttpRequest` to a loopback address (`http://127.0.0.1:57212`), the browser sends a CORS preflight `OPTIONS` request containing:

```http
OPTIONS /printer HTTP/1.1
Origin: https://erp.example.com
Access-Control-Request-Method: POST
Access-Control-Request-Headers: content-type, x-bridge-token
Access-Control-Request-Private-Network: true
```

LHB handles PNA securely and explicitly:

- When the request `Origin` is **allowed** (either `allowAllOrigins: true` or matching `allowedOrigins`), LHB responds `200 OK` with:
  - `Access-Control-Allow-Origin: <reflected Origin>` (plus `Vary: Origin`)
  - `Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS`
  - `Access-Control-Allow-Headers: Authorization, Content-Type, X-Requested-With, X-Bridge-Token, X-Confirm`
  - `Access-Control-Allow-Private-Network: true`
- On regular (non-`OPTIONS`) cross-origin requests carrying `Access-Control-Request-Private-Network: true` from an allowed origin, LHB also emits `Access-Control-Allow-Private-Network: true`.
- When the `Origin` is **not allowed**, LHB returns **`403 Forbidden`** with **no** `Access-Control-Allow-Origin` and **no** `Access-Control-Allow-Private-Network` header, and immediately short-circuits handler execution.

---

## 3. Strict CORS Allowlist Configuration

For out-of-the-box local testing, `server.cors.allowAllOrigins` defaults to `true`. **For enterprise production deployments, always lock CORS down to your ERP origin(s).**

### Via `config.json`

```json
{
  "server": {
    "bind": "127.0.0.1",
    "port": 57212,
    "cors": {
      "allowAllOrigins": false,
      "allowedOrigins": [
        "https://erp.example.com",
        "https://pos.example.com"
      ]
    }
  }
}
```

### Via Environment Variable (Zero-Touch Enterprise Override)

```bash
LHB_ALLOWED_ORIGINS="https://erp.example.com,https://pos.example.com"
```

Setting `LHB_ALLOWED_ORIGINS` automatically sets `allowAllOrigins = false` in memory without writing secrets or policy to disk.

### Enforcement Rules

- Origin comparison trims whitespace and matches **scheme + host (case-insensitive) + exact port**. Paths, query strings, userinfo, and `"null"` origins are rejected.
- If `allowAllOrigins` is `false` and `allowedOrigins` is empty (`[]`), **all** cross-origin requests are denied (`403`) — LHB never falls back to `*`.
- The exact same strict origin policy is enforced across:
  - `OPTIONS` preflights,
  - Regular HTTP requests (`GET`, `POST`, `PUT`, `DELETE`) — same-origin requests from the built-in Web UI remain allowed,
  - WebSocket upgrade handshakes (`wsBeforeUpgrade` on `/printer` and `/serial/{type}`).

---

## 4. Local Authentication & Token Management

Enable authentication in production so malicious local scripts or unapproved browser tabs cannot invoke print or admin endpoints.

### Supported Credentials

All token and password checks use constant-time byte comparison (`MessageDigest.isEqual`) and reject null or blank configured tokens:

| Mechanism | Example | Supported On |
|-----------|---------|--------------|
| `X-Bridge-Token` header (recommended for ERP fetch clients) | `X-Bridge-Token: <token>` | All HTTP endpoints & WebSocket upgrade |
| `Authorization: Bearer` header | `Authorization: Bearer <token>` | All HTTP endpoints & WebSocket upgrade |
| HTTP Basic Auth (password field) | `Authorization: Basic <base64(:token)>` | All HTTP endpoints |
| Query parameter | `?token=<token>` | WebSocket upgrade (browser `new WebSocket(...)`) & REST fallback |

### Provisioning Tokens Securely

- Prefer environment variable injection (`LHB_TOKEN=<high-entropy-secret>`) in `systemd` drop-ins, `launchd` plists, or managed workstation profiles so secrets stay out of source control.
- Rotate tokens with at least 256 bits of entropy (e.g., `openssl rand -hex 32`).
- Use per-endpoint rules under `security.endpoints` to disable sensitive endpoints (`"enabled": false` -> `403`, evaluated **before** global auth) or assign distinct per-endpoint passwords.
- **Unauthenticated health probes:** `GET /health` and `GET /system/health` are intentionally exempt from authentication so monitoring agents, Intune/GPO remediation checks, and ERP liveness checks can probe daemon availability without exposing secrets. They return only operational metadata (`status`, `version`, `protocolVersion`, `mockMode`, service flags, and connection counts) and never expose tokens, printer mappings, or config secrets.

---

## 5. Secret Redaction & Preservation

- **API responses:** `GET /config.json`, `PUT/POST /config.json`, and `GET/PUT /system/server.json` redact all non-empty `token`, `secret` (webhook HMAC key), and `password` (per-endpoint rule passwords) fields to `"***"`.
- **Round-trip preservation:** When `PUT /config.json`, `POST /config.json`, or `PUT /system/server.json` receives `"***"` for any masked secret field, LHB preserves the previously stored secret instead of overwriting it with `"***"`.
- **Log hygiene:** `ConfigService` redacts `token`, `secret`, and `password` before writing any configuration JSON to application logs, and never logs the value of `LHB_TOKEN`.

---

## 6. Additional Built-In Defenses

- **Before-handler short-circuiting:** Rejected HTTP requests (`401`, `403`) immediately call `skipRemainingHandlers()` so downstream route handlers can never execute after an auth or origin failure.
- **Confirmation guard on destructive actions:** `POST /system/restart.json`, `POST /system/shutdown`, `POST /system/update/apply`, and `POST /system/update/rollback` require `?confirm=true` or `X-Confirm: true`.
- **Print quantity bounds:** `PrintDocument.qty` is validated to `1..1000` to prevent spooler DoS via excessive copy counts.
- **SSRF & path traversal protections (`DocumentService`):**
  - Only `http://` and `https://` download URLs are accepted (`file:`, `ftp:`, `jar:` rejected).
  - HTTP `3xx` redirects are explicitly refused so redirect chains cannot bypass host checks.
  - Optional `downloader.blockPrivateNetworks: true` blocks loopback, link-local, RFC 1918 site-local, any-local, and multicast targets.
  - Downloaded files are verified via canonical path containment inside the configured downloads directory and deleted in `finally` blocks.
- **OS command safety (`GUI.notify`):** Control characters (`\r`, `\n`, ASCII `0x00-0x1F`, `0x7F`) are stripped before macOS `osascript` invocation, and Linux `notify-send` always receives `--` before untrusted title/message arguments.
- **Windows code signing:** Release Windows binaries (installer, launcher, and uninstaller) are Authenticode-signed via SSL.com eSigner (see [`docs/CODE-SIGNING-POLICY.md`](docs/CODE-SIGNING-POLICY.md)).

---

## 7. Reporting a Vulnerability

If you discover a security vulnerability in Local Hardware Bridge:

1. **Do not open a public GitHub issue.**
2. Report it privately using [GitHub Security Advisories](https://github.com/AugustinLR17/local-hardware-bridge/security/advisories/new) on `AugustinLR17/local-hardware-bridge`.
3. Include:
   - Affected version and OS/platform,
   - Minimal reproduction steps or proof-of-concept request,
   - Assessed impact and any suggested remediation.
4. We aim to acknowledge reports within **72 hours** and coordinate a patched release prior to public disclosure.
