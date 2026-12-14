# Enterprise & Multi-Platform Deployment Guide

This guide covers installing, securing, operating, and troubleshooting **Local Hardware Bridge (LHB)** across Windows, Linux, and macOS fleets, as well as maintaining a conflict-free enterprise fork.

---

## 1. Configuration & Data Locations

LHB resolves all mutable state (`config.json`, `log/`, `tls/`, `downloads/`, `updates/`) against an absolute, working-directory-independent base directory (`AppHome.dir()`):

| Platform / Install Mode | Default `AppHome` Directory | Config File | Log File |
|-------------------------|-----------------------------|-------------|----------|
| **Windows (per-user NSIS `.exe` / Intune)** | `%LOCALAPPDATA%\Local Hardware Bridge` | `%LOCALAPPDATA%\Local Hardware Bridge\config.json` | `%LOCALAPPDATA%\Local Hardware Bridge\log\client.log` |
| **Windows (per-machine `Program Files`, read-only dir)** | `%APPDATA%\local-hardware-bridge` | `%APPDATA%\local-hardware-bridge\config.json` | `%APPDATA%\local-hardware-bridge\log\client.log` |
| **Linux (`systemd` JAR install)** | `/opt/local-hardware-bridge` | `/opt/local-hardware-bridge/config.json` | `/opt/local-hardware-bridge/log/client.log` (plus `journalctl`) |
| **Linux (AppImage, read-only mount)** | `${XDG_DATA_HOME:-~/.local/share}/local-hardware-bridge` | `.../local-hardware-bridge/config.json` | `.../local-hardware-bridge/log/client.log` |
| **macOS (`launchd` / `.dmg`)** | `~/Library/Application Support/local-hardware-bridge` (or writable install dir) | `.../config.json` | `.../log/client.log` |
| **Explicit Override (any OS)** | `-Dlhb.home=/custom/path` | `/custom/path/config.json` | `/custom/path/log/client.log` |

### Environment Variable Overrides (Zero-Touch Configuration)

Optional environment variables (or `-Dlhb.*` JVM system properties, which take precedence) override `config.json` **in memory** at startup without writing secrets to disk:

| Environment Variable | JVM Property | Example | Effect |
|----------------------|--------------|---------|--------|
| `LHB_BIND` | `-Dlhb.bind` | `127.0.0.1` | Bind interface address |
| `LHB_PORT` | `-Dlhb.port` | `57212` | Listening TCP port (`1`–`65535`) |
| `LHB_TOKEN` | `-Dlhb.token` | `<secret>` | Enables global auth and sets token (never logged) |
| `LHB_ALLOWED_ORIGINS` | `-Dlhb.allowedOrigins` | `https://erp.example.com,https://pos.example.com` | Sets `allowAllOrigins=false` and restricts CORS/PNA/WS origins |
| `LHB_MOCK` | `-Dlhb.mock` | `true` or `1` | Enables printer mock/dry-run mode (virtual printers, no physical spooling) |

CLI flags: `--mock` / `--dry-run` (sets `-Dlhb.mock=true`), `--server` / `-Dlhb.server=true` (headless server mode), `-Dlhb.no-update=true` (emergency bypass for pending auto-updates).

---

## 2. Windows Deployment

### Option A: Microsoft Intune (Recommended for Managed Fleets)

See the dedicated [Intune Deployment Guide](Intune-Deployment.md) for the complete Win32 `.intunewin` workflow, version-specific Registry detection rules, supersedence handling, Microsoft Defender exclusions (`%LOCALAPPDATA%\Local Hardware Bridge` and IME `Content`), and live config-update scripts (`packaging/intune/`).

### Option B: NSIS Installer & Silent GPO Deployment

The Windows `.exe` installer bundles its own JRE (no JDK required), launches windowless via jpackage, and registers auto-start directly at `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` pointing to `Local Hardware Bridge.exe` (no VBS wrapper, avoiding Defender ASR blocks).

```powershell
# Silent per-user installation
.\Local-Hardware-Bridge-2.4.0.exe /S

# Build an installer without a desktop shortcut (enterprise builds)
makensis /DPRODUCT_VERSION=2.4.0 /DNO_DESKTOP_ICON=1 install.nsi

# Per-machine installation (C:\Program Files\Local Hardware Bridge — requires elevation)
makensis /DPRODUCT_VERSION=2.4.0 /DPER_MACHINE=1 install.nsi
```

For Active Directory **GPO logon scripts**, invoke `packaging/intune/install.ps1` in User Context with your customized `config-template.json` alongside the signed `.exe`, and configure a Microsoft Defender Antivirus exclusion policy for `%LOCALAPPDATA%\Local Hardware Bridge`.

### Option C: Windows Service (Headless Kiosk / Print Server)

For unattended servers without an interactive desktop session, wrap the fat JAR with [WinSW](https://github.com/winsw/winsw) or NSSM running headless:

```powershell
java -Dlhb.server=true -Dlhb.home="C:\ProgramData\LocalHardwareBridge" -jar "C:\Program Files\Local Hardware Bridge\local-hardware-bridge.jar"
```

---

## 3. Linux Deployment (`systemd` + `udev`)

### Step 1: Install Binary & Dedicated Unprivileged User

```bash
sudo useradd --system --home-dir /opt/local-hardware-bridge --shell /usr/sbin/nologin lhb
sudo usermod -aG lp,dialout lhb

sudo mkdir -p /opt/local-hardware-bridge
sudo cp local-hardware-bridge-*.jar /opt/local-hardware-bridge/local-hardware-bridge.jar
sudo chown -R lhb:lhb /opt/local-hardware-bridge
```

> **Group memberships:**
> - `lp` (and `lpadmin` if managing CUPS queues): required for printing via CUPS/IPP.
> - `dialout` (Debian/Ubuntu/Fedora) or `uucp` (Arch): required for read/write access to `/dev/ttyUSB*` and `/dev/ttyACM*` serial devices.

### Step 2: Install `systemd` Service with Environment Drop-In

Copy [`scripts/linux/local-hardware-bridge.service`](../scripts/linux/local-hardware-bridge.service) to `/etc/systemd/system/local-hardware-bridge.service`, then create a hardened override (`sudo systemctl edit local-hardware-bridge.service`):

```ini
[Service]
User=lhb
Group=lhb
SupplementaryGroups=lp dialout
Environment="LHB_BIND=127.0.0.1"
Environment="LHB_PORT=57212"
Environment="LHB_ALLOWED_ORIGINS=https://erp.example.com"
EnvironmentFile=-/etc/local-hardware-bridge/secrets.env
NoNewPrivileges=true
PrivateTmp=true
```

Store `LHB_TOKEN=...` in `/etc/local-hardware-bridge/secrets.env` (`chmod 600`, owned by `root:lhb`), then enable and verify:

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now local-hardware-bridge.service
sudo systemctl status local-hardware-bridge.service
curl -s http://127.0.0.1:57212/health
```

### Step 3: Persistent Serial Device Names (`udev` Rules)

USB-to-serial adapters can change between `/dev/ttyUSB0` and `/dev/ttyUSB1` across reboots. Pin stable symlinks in `/etc/udev/rules.d/99-local-hardware-bridge.rules`:

```udev
# Example: FTDI USB-to-Serial scale adapter -> /dev/lhb-scale
SUBSYSTEM=="tty", ATTRS{idVendor}=="0403", ATTRS{idProduct}=="6001", ATTRS{serial}=="A1001234", SYMLINK+="lhb-scale", GROUP="dialout", MODE="0660"

# Example: USB barcode scanner -> /dev/lhb-scanner
SUBSYSTEM=="tty", ATTRS{idVendor}=="05e0", ATTRS{idProduct}=="1701", SYMLINK+="lhb-scanner", GROUP="dialout", MODE="0660"
```

Reload `udev` rules:

```bash
sudo udevadm control --reload-rules
sudo udevadm trigger
ls -la /dev/lhb-*
```

Then map `SCALE -> /dev/lhb-scale` in `config.json`.

---

## 4. macOS Deployment (`launchd`)

1. Install from the `.dmg` release or place the fat JAR in `/usr/local/opt/local-hardware-bridge/local-hardware-bridge.jar`.
2. Copy [`scripts/macos/io.github.augustinlr17.localhardwarebridge.plist`](../scripts/macos/io.github.augustinlr17.localhardwarebridge.plist) to `~/Library/LaunchAgents/`.
3. Optionally add `<key>EnvironmentVariables</key>` inside `<dict>` for `LHB_TOKEN` and `LHB_ALLOWED_ORIGINS`:
   ```xml
   <key>EnvironmentVariables</key>
   <dict>
       <key>LHB_ALLOWED_ORIGINS</key>
       <string>https://erp.example.com</string>
       <key>LHB_TOKEN</key>
       <string>replace-with-strong-token</string>
   </dict>
   ```
4. Load the LaunchAgent:
   ```bash
   launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/io.github.augustinlr17.localhardwarebridge.plist
   curl -s http://127.0.0.1:57212/health
   ```

---

## 5. Troubleshooting Runbook

| Symptom | Likely Cause | Diagnostic & Fix |
|---------|--------------|------------------|
| Browser DevTools shows `blocked by CORS policy: Permission was denied for this request to access the unknown/local address space` | Chromium Private Network Access (PNA) blocked the origin or preflight | Verify `server.cors.allowedOrigins` (or `LHB_ALLOWED_ORIGINS`) includes the exact ERP `https://...` origin. Test with `curl -i -X OPTIONS -H "Origin: https://erp.example.com" -H "Access-Control-Request-Private-Network: true" http://127.0.0.1:57212/printer` and confirm `200` + `Access-Control-Allow-Private-Network: true`. |
| `403 Origin not allowed` | `allowAllOrigins` is `false` and request `Origin` is not in `allowedOrigins` | Check exact scheme, host, and port (no trailing path). |
| `401 Token mismatch` | Global auth or per-endpoint password enabled | Send `X-Bridge-Token: <token>` or `Authorization: Bearer <token>`. Note `/health` and `/system/health` never require auth. |
| `Unable to bind port 57212` | Another LHB instance or local process already holds the port | Check `curl http://127.0.0.1:57212/health` or `ss -tlnp \| grep 57212` (Linux) / `netstat -ano \| findstr 57212` (Windows). |
| `No printer mapping found for type: ...` | Logical `type` is not mapped and `fallbackToDefault` is `false` | Add a mapping via Web UI or `POST /printer/mappings`, or set `printer.fallbackToDefault: true`. |
| Serial port fails to open on Linux | User lacks serial device permissions | Add service user to `dialout` (`sudo usermod -aG dialout lhb`) and restart the service. |
| Bad auto-update prevents startup | Incompatible or corrupted staged JAR | Start with `-Dlhb.no-update=true` or call `POST /system/update/rollback?confirm=true`. Startup auto-rollback also triggers automatically after repeated bind failures. |
| Need to validate ERP integration without printers | No physical printer attached | Launch with `LHB_MOCK=true` (or `--mock`), inspect `GET /system/printers.json`, submit jobs, and verify captured payloads via `GET /printer/mock/jobs`. |

### Quick Diagnostic Commands

```bash
# 1. Health & mode check (unauthenticated)
curl -s http://127.0.0.1:57212/health | jq .

# 2. Verify PNA preflight for an HTTPS ERP origin
curl -i -X OPTIONS \
  -H "Origin: https://erp.example.com" \
  -H "Access-Control-Request-Method: POST" \
  -H "Access-Control-Request-Headers: content-type, x-bridge-token" \
  -H "Access-Control-Request-Private-Network: true" \
  http://127.0.0.1:57212/printer

# 3. List printers (authenticated)
curl -s -H "X-Bridge-Token: $LHB_TOKEN" http://127.0.0.1:57212/system/printers.json | jq .

# 4. Inspect logs
# Linux systemd:
journalctl -u local-hardware-bridge -n 100 --no-pager
# Windows PowerShell:
Get-Content "$env:LOCALAPPDATA\Local Hardware Bridge\log\client.log" -Tail 100
```

---

## 6. Enterprise Fork Isolation Convention (`deploy/enterprise/`)

Organizations maintaining a downstream enterprise fork of `AugustinLR17/local-hardware-bridge` (synced automatically via `.github/workflows/sync-downstream.yml`) **must isolate all company-specific deployment artifacts under `deploy/enterprise/`**:

```text
deploy/
└── enterprise/
    ├── config-template.json        # Company CORS origins, default mappings, update policy
    ├── intune/                     # Custom Intune scripts, group assignments, detection overrides
    ├── gpo/                        # Active Directory GPO deployment wrappers
    ├── systemd/                    # Site-specific systemd drop-ins & udev rules
    └── README.md                   # Internal IT runbook & site-specific notes
```

### Why This Convention Matters

- Upstream (`AugustinLR17/local-hardware-bridge`) **never creates or modifies files inside `deploy/enterprise/`**.
- Keeping company-specific printer profiles, internal ERP URLs, certificates, and Intune policies strictly inside `deploy/enterprise/` guarantees that automated upstream merges (`upstream/master -> downstream/develop`) stay **100% conflict-free**.
- See [`CONTRIBUTING.md`](../CONTRIBUTING.md#automatic-upstream--enterprise-fork-sync) for the complete downstream synchronization workflow and mandatory merge strategy rules.

### Private Enterprise Mirrors & Auto-Update Strategy

When distributing LHB from a **private** enterprise mirror repository:

- **Authenticode signatures stay intact:** Signed Windows installers (`.exe` / `.intunewin`) mirrored from upstream retain their valid Authenticode signatures and `SHA256SUMS` without placing signing credentials in the enterprise repository.
- **Auto-update (`update.enabled`)**: Built-in GitHub Releases auto-update performs unauthenticated requests to the GitHub API and therefore cannot pull directly from a **private** GitHub repository:
  - **Intune / GPO managed fleets (recommended):** Set `"update": { "enabled": false }` in `config.json` and roll out new signed `.intunewin` / `.exe` packages centrally from the private repository's GitHub Releases.
  - **Self-updating standalone workstations:** Keep `"update": { "enabled": true, "repository": "AugustinLR17/local-hardware-bridge" }` so workstations fetch updates directly from public upstream releases.
