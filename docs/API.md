# HTTP & WebSocket API Reference

This document specifies the complete HTTP REST and WebSocket protocol exposed by Local Hardware Bridge (default base URL: `http://127.0.0.1:57212`, protocol version `2.0`).

---

## Common Conventions

### Authentication

When `server.authentication.enabled` is `true` (or `LHB_TOKEN` is set), every endpoint **except** `GET /health`, `GET /system/health`, and `OPTIONS` preflights requires valid credentials via any of:

1. `X-Bridge-Token: <token>` header *(recommended for ERP/browser fetch clients)*
2. `Authorization: Bearer <token>` header
3. HTTP Basic Auth (`Authorization: Basic <base64(user:token)>` — username ignored, password checked)
4. Query parameter `?token=<token>` *(intended for browser `WebSocket` connections)*

If an endpoint has its own rule under `security.endpoints`:
- `"enabled": false` returns `403 Forbidden` (takes priority over authentication).
- A non-empty `"password"` is accepted as an alternative to the global token for that specific endpoint (or required on its own when global auth is disabled).

### CORS & Chromium Private Network Access (PNA)

- **Allowed origins (`OPTIONS` preflight):** returns `200 OK` with:
  - `Access-Control-Allow-Origin: <Origin>` (or `*` when no `Origin` header is sent and `allowAllOrigins: true`)
  - `Vary: Origin` (when reflecting `Origin`)
  - `Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS`
  - `Access-Control-Allow-Headers: Authorization, Content-Type, X-Requested-With, X-Bridge-Token, X-Confirm`
  - `Access-Control-Allow-Private-Network: true`
  - `Access-Control-Max-Age: 3600`
- **Disallowed origins** (when `allowAllOrigins: false`): returns `403 Forbidden` (`{"error":"Origin not allowed"}`) with **no** `Access-Control-Allow-Origin` header, on `OPTIONS`, regular cross-origin HTTP requests, and WebSocket upgrades.

### Confirmation Guard

Destructive operational endpoints require explicit confirmation via **either**:
- Query parameter: `?confirm=true`
- Header: `X-Confirm: true`

Missing confirmation returns `400 Bad Request`.

### Standard HTTP Status Codes

| Status | Meaning |
|--------|---------|
| `200` | Request succeeded (for `POST /printer`, check `PrintResult.success` for spooler/validation outcome) |
| `400` | Missing `?confirm=true` / `X-Confirm: true`, empty/malformed JSON body, or OS-restricted operation |
| `401` | Missing or invalid authentication token / endpoint password |
| `403` | Disallowed `Origin` (CORS/PNA) or endpoint explicitly disabled in `security.endpoints` |
| `404` | Printer, mapping, or mock endpoint (when `mockMode` is disabled) not found |
| `409` | Conflict (restart already in progress, or update download/apply precondition not met) |
| `500` | Unexpected server/JSON/OS error (`{"error": "..."}`) |
| `503` | Subsystem disabled (e.g. `POST /printer` when `printer.enabled` is `false`) |

---

## 1. Health & System Endpoints

### `GET /health` and `GET /system/health`

Unauthenticated liveness and status probe. Both paths return the exact same JSON payload.

**Response (`200 OK`):**
```json
{
  "status": "UP",
  "appName": "Local Hardware Bridge",
  "version": "2.4.0",
  "protocolVersion": "2.0",
  "mockMode": false,
  "printerEnabled": true,
  "serialEnabled": true,
  "uptimeMillis": 48120,
  "services": {
    "PrinterWebSocketService": true
  },
  "activeConnections": 1,
  "connections": {
    "/printer": 1
  }
}
```

### `GET /system/version.json`

Returns application identifiers (including legacy compatibility identifiers).

```json
{
  "appName": "Local Hardware Bridge",
  "appId": "io.github.augustinlr17.localhardwarebridge",
  "version": "2.4.0",
  "legacyAppName": "WebApp Hardware Bridge",
  "legacyAppId": "tigerworkshop.webapphardwarebridge"
}
```

### `GET /system/connections`

Returns a map of active WebSocket client counts per channel, e.g. `{"/printer": 1, "/serial/SCALE": 2}`.

### `GET /icon.png`

Serves the PNG application icon (`image/png`).

### `POST /system/notification`

Dispatches a desktop/tray notification via the `/notification` internal channel.

**Request:**
```json
{
  "type": "INFO",
  "title": "ERP Dispatch",
  "message": "Packing slip printed"
}
```
(`type`: `"INFO"`, `"WARNING"`, or `"ERROR"`)

**Response (`200 OK`):** `{"status": "sent"}`

### `POST /system/restart.json` *(Confirmation Required)*

Asynchronously stops and restarts the embedded Javalin server and hardware services. Requires `?confirm=true` or `X-Confirm: true`.

- `200 OK`: `{"status": "restarting"}`
- `400 Bad Request`: confirmation missing
- `409 Conflict`: `{"status": "already restarting"}`

### `POST /system/shutdown` *(Confirmation Required)*

Cleanly stops the server and exits the JVM with exit code `0`. Requires `?confirm=true` or `X-Confirm: true`.

- `200 OK`: `{"status": "shutting down"}`

### `POST /system/install-service` & `POST /system/uninstall-service` *(Linux Only)*

Installs or removes `/etc/systemd/system/local-hardware-bridge.service` (copying the running JAR to `/opt/local-hardware-bridge/local-hardware-bridge.jar` and migrating any legacy `webapp-hardware-bridge.service`). Returns `400` on non-Linux operating systems.

---

## 2. Configuration Endpoints

Sensitive fields (`server.authentication.token`, `webhook.secret`, and `security.endpoints.*.password`) are always masked to `"***"` in responses. Sending `"***"` on `PUT`/`POST` preserves the stored secret.

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/config.json` | Retrieve full masked `Config` object |
| `PUT` | `/config.json` | Replace full `Config` and save atomically to disk (preserves `"***"` secrets) |
| `POST` | `/config.json` | Alias for `PUT /config.json` |
| `GET` | `/system/server.json` | Retrieve masked `config.server` section |
| `PUT` | `/system/server.json` | Update `config.server` (preserves `"***"` token; restart required for bind/port/TLS) |
| `GET` | `/system/downloader.json` | Retrieve `config.downloader` section |
| `PUT` | `/system/downloader.json` | Update `config.downloader` (applied immediately) |
| `GET` | `/system/gui.json` | Retrieve `config.gui` section |
| `PUT` | `/system/gui.json` | Update `config.gui` |
| `GET` | `/system/update.json` | Retrieve `config.update` section |
| `PUT` | `/system/update.json` | Update `config.update` and reschedule update checks |

---

## 3. Printer Endpoints

### `GET /system/printers.json`

Lists OS printers via `PrinterJob.lookupPrintServices()` — or virtual printers when global `mockMode` is enabled.

**Response (`200 OK`):**
```json
[
  {
    "name": "Mock-A4-Laser",
    "description": "Virtual A4 Laser Printer (Mock Mode)",
    "acceptingJobs": true,
    "state": "IDLE"
  },
  {
    "name": "Mock-Thermal-80mm",
    "description": "Virtual 80mm ESC/POS Thermal Printer (Mock Mode)",
    "acceptingJobs": true,
    "state": "IDLE"
  },
  {
    "name": "Mock-ZPL-Label",
    "description": "Virtual ZPL Label Printer (Mock Mode)",
    "acceptingJobs": true,
    "state": "IDLE"
  }
]
```

### `GET /system/printers/{name}/trays.json`

Lists available input paper trays for a printer (`MAIN`, `MANUAL`, `TOP`, `BOTTOM`, `SIDE`, `ENVELOPE`, `LARGE_CAPACITY`, or driver-defined trays). In mock mode, returns `MAIN`, `MANUAL`, and `TOP` for the three virtual printers.

**Response (`200 OK`):**
```json
[
  { "value": "MAIN", "description": "Main Tray" },
  { "value": "MANUAL", "description": "Manual Feed" },
  { "value": "TOP", "description": "Top Tray" }
]
```
Returns `404` with `{"error": "Printer not found: ..."}` if `{name}` does not exist.

### `POST /printer`

Submits a print job synchronously and broadcasts the resulting `PrintResult` to connected `/printer` WebSocket clients.

#### Request Schema (`PrintDocument`)

| Field | Type | Required | Default | Description |
|-------|------|----------|---------|-------------|
| `type` | `string` | Yes | — | Logical printer mapping type (case-insensitive, e.g. `"INVOICE"`, `"RECEIPT"`, `"LABEL"`) or direct virtual mock printer name in mock/dry-run mode |
| `url` | `string` | Conditional | `null` | `http://` or `https://` URL to download a PDF or image (or filename hint when `file_content` is supplied) |
| `file_content` | `string` | Conditional | `null` | Base64-encoded PDF or image (PNG, JPEG, GIF). Magic bytes are sniffed automatically if `url` has no extension |
| `raw_content` | `string` | Conditional | `null` | Base64-encoded raw bytes (ESC/POS, ZPL, EPL, plain text). Takes precedence over `file_content`/`url` |
| `id` | `string` | No | `null` | Client-supplied correlation ID echoed back in `PrintResult.id` |
| `qty` | `integer` | No | `1` | Number of copies (**validated to `1..1000`**; values `< 1` or `> 1000` return `success: false`) |
| `paper_tray` | `string` | No | `null` | Input tray (`MAIN`, `MANUAL`, `TOP`, `BOTTOM`, `SIDE`, `ENVELOPE`, `LARGE_CAPACITY`; case-insensitive) |
| `duplex` | `boolean` | No | `null` | `true` = two-sided (`DUPLEX`), `false` = single-sided (`ONE_SIDED`), `null` = printer default |
| `color` | `boolean` | No | `null` | `true` = color, `false` = monochrome, `null` = printer default |
| `dry_run` | `boolean` | No | `null` | When `true`, validates and records the job in simulation mode without touching the physical OS spooler |
| `extras` | `array` | No | `[]` | Optional text annotations overlaid on PDF/image pages (`{text, x, y, size, bold}`) |

At least one of `raw_content`, `file_content`, or `url` must be provided.

#### Response Schema (`PrintResult`)

```json
{
  "success": true,
  "message": "Success",
  "id": "INV-2026-0042",
  "printerName": "Office-Laser-Printer",
  "jobId": null,
  "queued": null
}
```

In mock / dry-run mode:
```json
{
  "success": true,
  "message": "Dry-run simulated raw print to Mock-Thermal-80mm",
  "id": "TICKET-101",
  "printerName": "Mock-Thermal-80mm",
  "jobId": "c34a2b7e-0f12-43ab-92bc-6421d0e8f4aa",
  "queued": false,
  "dryRun": true
}
```
(`dryRun` is omitted from JSON when not in dry-run mode.)

#### Supported Formats & Smart Fallback

- **RAW ESC/POS & ZPL (`raw_content`):** Sent directly via `DocFlavor.BYTE_ARRAY.AUTOSENSE` on thermal/raw-only printers. If the target printer driver advertises image/PDF capabilities (laser/inkjet), LHB strips control codes, renders the text to an image, and prints cleanly via the Printable API.
- **PDF (`file_content` or `url`):** Rendered via Apache PDFBox with per-page crop-box paper sizing (`SHRINK_TO_FIT`), optional `autoRotate`, `resetImageableArea`, `forceDPI`, and `extras` overlays.
- **Images (PNG, JPEG, GIF):** Printed via `ImagePrintable` (with automatic conversion to PDF if the target printer supports PDF but not images).

### Printer Mapping & Service Endpoints

| Method | Path | Body / Notes |
|--------|------|--------------|
| `GET` | `/printer/mappings` | Returns `config.printer` (enabled, autoAddUnknownType, fallbackToDefault, mockMode, mappings) |
| `POST` | `/printer/mappings` | Adds a `PrinterMapping`: `{"type":"INVOICE","name":"Office-Laser-Printer","autoRotate":false,"resetImageableArea":true,"forceDPI":0}` |
| `PUT` | `/printer/mappings/{type}` | Updates mapping (case-insensitive `{type}`); `404` JSON if absent |
| `DELETE` | `/printer/mappings/{type}` | Deletes mapping (case-insensitive `{type}`); `404` JSON if absent |
| `PUT` | `/printer/enabled` | `{"enabled": true}` or `{"enabled": false}` |

### Mock / Dry-Run Inspection Endpoints *(Only Active When Global `mockMode` Is Enabled)*

When `printer.mockMode` is `false`, both endpoints return `404 Not Found` (`{"error": "Mock mode is not enabled"}`).

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/printer/mock/jobs` | Returns the bounded in-memory ring buffer (up to 100 latest simulated jobs) as a JSON array of `MockPrintJobDTO` |
| `DELETE` | `/printer/mock/jobs` | Clears all recorded simulated jobs and returns `{"status": "cleared", "cleared": <count>}` |

**`MockPrintJobDTO` schema:**
```json
{
  "jobId": "c34a2b7e-0f12-43ab-92bc-6421d0e8f4aa",
  "id": "TICKET-101",
  "type": "Mock-Thermal-80mm",
  "printerName": "Mock-Thermal-80mm",
  "format": "raw",
  "qty": 1,
  "payloadBytes": 32,
  "url": null,
  "duplex": null,
  "color": null,
  "paperTray": null,
  "dryRun": true,
  "timestamp": 1765702400123
}
```

---

## 4. Serial Port Endpoints

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/system/serials.json` | List OS serial ports (`[{name, description, manufacturer}]`) |
| `GET` | `/serial/mappings` | Get `config.serial` (enabled + mappings) |
| `POST` | `/serial/mappings` | Add a `SerialMapping`: `{"type":"SCALE","name":"/dev/ttyUSB0","baudRate":9600,"numDataBits":8,"numStopBits":1,"parity":0,"readMultipleBytes":false,"readCharset":"ISO-8859-1"}` |
| `PUT` | `/serial/mappings/{type}` | Update serial mapping (case-insensitive); `404` JSON if absent |
| `DELETE` | `/serial/mappings/{type}` | Delete serial mapping (case-insensitive); `404` JSON if absent |
| `PUT` | `/serial/enabled` | `{"enabled": true}` or `{"enabled": false}` |
| `GET` | `/serial/status` | Live open/closed and mapping status per detected serial port |
| `GET` | `/serial/connections` | Active WebSocket client count per `/serial/*` channel |
| `POST` | `/serial/{type}` | Write raw text body to the mapped serial port (`{"status": "submitted"}`) |

Serial parity codes: `0` = NONE, `1` = ODD, `2` = EVEN, `3` = MARK, `4` = SPACE.
Supported `readCharset` values: `"ISO-8859-1"`, `"UTF-8"`, `"US-ASCII"`, or `"BINARY"` (sends WebSocket binary frames).

---

## 5. Auto-Update Endpoints

| Method | Path | Confirmation | Description |
|--------|------|--------------|-------------|
| `GET` | `/system/update/status` | No | Return current `UpdateStatusDTO` |
| `GET` | `/system/update/check` | No | Query GitHub Releases synchronously for newer versions |
| `POST` | `/system/update/download` | No | Download available update JAR into `updates/` (`409` if no update available) |
| `POST` | `/system/update/apply` | **Yes** | Apply downloaded update JAR and restart (`409` if none pending or restart in progress) |
| `POST` | `/system/update/rollback` | **Yes** | Restore previous JAR backup and restart |

---

## 6. WebSocket Protocol

WebSocket connections are authenticated during the HTTP upgrade handshake (`wsBeforeUpgrade`) via `?token=<token>`, `Authorization: Bearer <token>`, or `X-Bridge-Token: <token>`, and enforce the same CORS `Origin` policy when `allowAllOrigins` is `false`. Automatic pings run every **5 seconds**; message size limits are unbounded (`-1`).

### Printer Channel: `ws://127.0.0.1:57212/printer`

- **Client -> Bridge:** JSON text frame matching `PrintDocument` (identical to `POST /printer`, including `dry_run`). Binary frames are rejected and logged.
- **Bridge -> Client:** JSON text frame matching `PrintResult` broadcast to all subscribers on `/printer`.

### Serial Channel: `ws://127.0.0.1:57212/serial/{type}`

- **Client -> Bridge:** Text frames or binary frames are queued on a non-blocking write queue and flushed sequentially to the mapped serial port.
- **Bridge -> Client:** Bytes read from the serial port are pushed as text frames decoded with `readCharset`, or as binary frames when `readCharset` is `"BINARY"`.

---

## 7. Timeouts & Operational Limits

| Parameter | Default | Configurable Via |
|-----------|---------|------------------|
| Document download connect & read timeout | `30` seconds | `downloader.timeout` |
| WebSocket automatic keepalive ping | `5` seconds | Built-in |
| Printer service list cache TTL | `30` seconds | Built-in |
| Serial port reconnect poll interval | `1` second | Built-in |
| Print copies (`qty`) bounds | `1` – `1000` | Built-in safety bound |
| Mock job ring buffer capacity | `100` jobs | Built-in (`MAX_MOCK_JOBS`) |
| Go TUI HTTP request / client timeout | `8s` / `10s` | Built-in |
