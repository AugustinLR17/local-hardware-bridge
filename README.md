# Local Hardware Bridge

[![CI](https://github.com/AugustinLR17/local-hardware-bridge/actions/workflows/ci.yml/badge.svg)](https://github.com/AugustinLR17/local-hardware-bridge/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/AugustinLR17/local-hardware-bridge?sort=semver)](https://github.com/AugustinLR17/local-hardware-bridge/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/AugustinLR17/local-hardware-bridge/total)](https://github.com/AugustinLR17/local-hardware-bridge/releases)
[![License](https://img.shields.io/github/license/AugustinLR17/local-hardware-bridge)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-21%2B-orange?logo=openjdk&logoColor=white)](build.gradle)

> **Fork of** [WebApp Hardware Bridge](https://github.com/imTigger/webapp-hardware-bridge) by imTigger — MIT licensed.

**Local Hardware Bridge (LHB)** exposes local printers and serial ports to HTTPS web applications (ERP, WMS, POS, IoT dashboards) running in a user's browser on the same machine — with zero browser extensions, strict CORS & Chromium Private Network Access (PNA) support, token authentication, and a built-in simulation/mock mode.

![Web UI walkthrough](docs/assets/web-ui.gif)

---

## Architecture

```mermaid
flowchart LR
    ERP["ERP / WMS / POS\n(HTTPS Browser App)"]
    LHB["Local Hardware Bridge\n127.0.0.1:57212\nHTTP REST + WebSocket\n(Strict CORS + PNA + X-Bridge-Token)"]
    WebUI["Built-in Web Admin UI\nhttp://127.0.0.1:57212"]
    TUI["Go TUI Admin Client\nlhb-tui"]
    Spooler["OS Spooler / CUPS\n(PDF, Images, ESC/POS, ZPL)"]
    Serial["OS Serial Ports\n(Scales, Scanners, COM/ttyUSB)"]
    Mock["Mock / Dry-Run Engine\n(Virtual Printers + 100-Job Ring Buffer)"]

    ERP -- "HTTPS -> 127.0.0.1\nOPTIONS (PNA) + POST/WS" --> LHB
    WebUI -- "HTTP / WS" --> LHB
    TUI -- "REST API" --> LHB
    LHB --> Spooler
    LHB --> Serial
    LHB -. "LHB_MOCK=true\nor dry_run=true" .-> Mock
```

---

## Key Features

- **Silent Printing** — PDF, images (PNG/JPEG/GIF), and raw ESC/POS / ZPL with automatic printer-capability fallback, duplex, color, paper tray selection, and text annotations
- **Bidirectional Serial I/O** — Scales, barcode scanners, and RS-232/USB-serial devices over REST and WebSocket (text or binary)
- **Chromium Private Network Access (PNA) & Strict CORS** — Emits `Access-Control-Allow-Private-Network: true` for authorized HTTPS ERP origins and rejects unauthorized origins with `403` across `OPTIONS`, HTTP, and WebSocket upgrades
- **Local Authentication & Secret Hygiene** — Constant-time `X-Bridge-Token`, `Authorization: Bearer`, HTTP Basic Auth, and `?token=` (WS); masked config secrets with `"***"` round-trip preservation and redacted logs
- **Simulation / Mock / Dry-Run Mode** — Virtual printers (`Mock-A4-Laser`, `Mock-Thermal-80mm`, `Mock-ZPL-Label`), bounded 100-job inspection ring buffer, and per-job `"dry_run": true` testing with zero physical hardware
- **Zero-Touch Enterprise Configuration** — Optional environment variable overrides (`LHB_BIND`, `LHB_PORT`, `LHB_TOKEN`, `LHB_ALLOWED_ORIGINS`, `LHB_MOCK`), Microsoft Intune `.intunewin` packaging, Authenticode-signed Windows binaries, Linux `systemd`, and macOS `launchd`
- **Admin Web UI & Go TUI** — Built-in web dashboard plus lightweight terminal admin dashboard (`tui/`)

---

## Prerequisites & Quick Install

Grab the latest release from [GitHub Releases](https://github.com/AugustinLR17/local-hardware-bridge/releases):

| Platform | Artifact | Prerequisites | Notes |
|----------|----------|---------------|-------|
| **Windows** | `Local-Hardware-Bridge-*.exe` | None (bundled JRE) | Authenticode-signed via SSL.com eSigner, windowless, per-user HKCU auto-start |
| **Windows (Intune)** | `Local-Hardware-Bridge-*.intunewin` | Microsoft Intune | Ready-to-deploy Win32 package — see [Intune Deployment Guide](docs/Intune-Deployment.md) |
| **Linux** | `Local-Hardware-Bridge-*.AppImage` | None (bundled JRE) | Self-contained desktop bundle; see [Deployment Guide](docs/DEPLOYMENT.md#3-linux-deployment-systemd--udev) for `systemd` + `udev` |
| **macOS** | `Local-Hardware-Bridge-*.dmg` | None (bundled JRE) | Intel & Apple Silicon; supports `launchd` LaunchAgent |
| **Cross-Platform JAR** | `local-hardware-bridge-*.jar` | JDK 21+ | Works everywhere (GUI or headless server) |
| **Admin TUI** | `lhb-tui-*` | None (static Go binary) | Terminal dashboard for administrators |

### Quick Run

```bash
# GUI / system-tray mode (default: http://127.0.0.1:57212)
java -jar local-hardware-bridge-*.jar

# Headless server mode
java -Dlhb.server=true -jar local-hardware-bridge-*.jar

# Headless simulation / mock mode (no physical printers required)
LHB_MOCK=true java -Dlhb.server=true -jar local-hardware-bridge-*.jar
# or via CLI flag:
java -Dlhb.server=true -jar local-hardware-bridge-*.jar --mock

# Terminal admin dashboard (env var preferred over optional --token flag for process-list hygiene)
LHB_TOKEN="my-secret-token" ./lhb-tui --server http://127.0.0.1:57212
```

---

## Configuration

LHB loads `config.json` from its absolute `AppHome` directory (see [Deployment Guide](docs/DEPLOYMENT.md#1-configuration--data-locations)) and optionally applies in-memory overrides from environment variables or `-Dlhb.*` JVM system properties:

| Env Var | JVM Property | Default | Description |
|---------|--------------|---------|-------------|
| `LHB_BIND` | `-Dlhb.bind` | `127.0.0.1` | Bind interface address |
| `LHB_PORT` | `-Dlhb.port` | `57212` | Listening TCP port (`1`–`65535`) |
| `LHB_TOKEN` | `-Dlhb.token` | *(disabled)* | Enables authentication and sets global token |
| `LHB_ALLOWED_ORIGINS` | `-Dlhb.allowedOrigins` | *(allow all)* | Comma-separated origins; sets `allowAllOrigins=false` |
| `LHB_MOCK` | `-Dlhb.mock` | `false` | `true` / `1` enables global printer mock mode |

Minimal hardened `config.json` excerpt:

```json
{
  "server": {
    "bind": "127.0.0.1",
    "port": 57212,
    "authentication": {
      "enabled": true,
      "token": "replace-with-strong-random-token"
    },
    "cors": {
      "allowAllOrigins": false,
      "allowedOrigins": ["https://erp.example.com"]
    }
  },
  "printer": {
    "enabled": true,
    "fallbackToDefault": false,
    "mockMode": false,
    "mappings": [
      { "type": "INVOICE", "name": "Office-Laser-Printer", "autoRotate": false, "resetImageableArea": true, "forceDPI": 0 }
    ]
  }
}
```

---

## Quick `curl` Examples

```bash
# 1. Health check (always unauthenticated; /health and /system/health are identical)
curl -s http://127.0.0.1:57212/health

# 2. Chromium Private Network Access (PNA) preflight check
curl -i -X OPTIONS \
  -H "Origin: https://erp.example.com" \
  -H "Access-Control-Request-Method: POST" \
  -H "Access-Control-Request-Headers: content-type, x-bridge-token" \
  -H "Access-Control-Request-Private-Network: true" \
  http://127.0.0.1:57212/printer

# 3. List printers (virtual printers when LHB_MOCK=true)
curl -s -H "X-Bridge-Token: $LHB_TOKEN" \
  http://127.0.0.1:57212/system/printers.json

# 4. Submit a PDF print job with X-Bridge-Token
curl -s -X POST http://127.0.0.1:57212/printer \
  -H "Content-Type: application/json" \
  -H "X-Bridge-Token: $LHB_TOKEN" \
  -d '{"type":"INVOICE","url":"https://erp.example.com/invoice.pdf","qty":1,"duplex":true,"paper_tray":"MAIN"}'

# 5. Submit a raw ESC/POS or ZPL job in mock / dry-run mode
curl -s -X POST http://127.0.0.1:57212/printer \
  -H "Content-Type: application/json" \
  -H "X-Bridge-Token: $LHB_TOKEN" \
  -d '{"type":"Mock-Thermal-80mm","raw_content":"SGVsbG8gV29ybGQK","id":"test-1","dry_run":true}'

# 6. Inspect and clear recorded mock jobs (only available when global mockMode is enabled)
curl -s -H "X-Bridge-Token: $LHB_TOKEN" http://127.0.0.1:57212/printer/mock/jobs
curl -s -X DELETE -H "X-Bridge-Token: $LHB_TOKEN" http://127.0.0.1:57212/printer/mock/jobs
```

### Browser Integration Helpers

Zero-dependency JavaScript clients and runnable HTML demos live in [`demo/`](demo):
- [`demo/websocket-printer.js`](demo/websocket-printer.js) (`WebSocketPrinter`)
- [`demo/websocket-serial.js`](demo/websocket-serial.js) (`WebSocketSerial`)
- [`demo/websocket-weigh.js`](demo/websocket-weigh.js) (`WebSocketWeigh`)

### TUI Admin Dashboard

![TUI admin demo](docs/assets/tui-demo.gif)

---

## Documentation

| Document | Audience | Contents |
|----------|----------|----------|
| [`docs/API.md`](docs/API.md) | ERP / Frontend Developers | Complete HTTP REST & WebSocket reference, JSON schemas, formats, mock mode, error codes |
| [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md) | IT / Sysadmins | Windows (NSIS/GPO/Intune), Linux (`systemd` + `udev`), macOS (`launchd`), troubleshooting, `deploy/enterprise/` convention |
| [`docs/Intune-Deployment.md`](docs/Intune-Deployment.md) | Windows Fleet Admins | Step-by-step Microsoft Intune Win32 deployment, Defender exclusions, live config updates |
| [`SECURITY.md`](SECURITY.md) | Security & IT Teams | `127.0.0.1` model, Chromium PNA, strict CORS, `X-Bridge-Token`, secret redaction, vulnerability reporting |
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | Contributors & Maintainers | Local build, JUnit + Go tests, mock mode dev workflow, automated upstream -> enterprise fork sync |
| [`CHANGELOG.md`](CHANGELOG.md) | All Users | Release history and unreleased changes |
| [`docs/CODE-SIGNING-POLICY.md`](docs/CODE-SIGNING-POLICY.md) | Enterprise Security | Windows Authenticode code signing policy |
| [`PRIVACY.md`](PRIVACY.md) | Compliance | Data & privacy statement |

---

## License

MIT License — see [LICENSE](LICENSE).

- Original work: Copyright (c) 2017 imTigger
- Modified work: Copyright (c) 2026 Augustin Roux (AugustinLR17)
