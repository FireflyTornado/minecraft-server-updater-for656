# Minecraft Auto Update Service

> Keep Minecraft client resources in sync across machines — via a self-hosted HTTP API and a Java agent.

- [中文说明](README_CN.md)
- [GUI Adapter API](GUI_ADAPTER_API.md) — build a custom GUI preset.
- [GUI Adapter API（中文）](GUI_ADAPTER_API_CN.md)

## HMCL-BF656 integration

- **Standalone updater.** When enabled for an instance, BF656 selects and caches the core using the signed `/api/v3/manifest`, then runs `UpdateAgent_core.jar` with `--config` and `--game-dir` before starting Minecraft. [HMCL-BF656](https://github.com/FireflyTornado/HMCL-BF656)
- **Startup and fallback.** The core emits `BF656_UPDATER_READY` after initializing its update window. BF656 can try a previous core if the candidate exits before that signal. Exit codes `0` (synchronized) and `2` (verified skip) let the launcher continue.
- **Optional GUI presets.** The core keeps the existing `server-gui` selection rules. `/api/v3/gui-preset` can advertise an optional `shared_runtime` archive. Its helper uses JavaFX supplied by BF656 through `-Dbf656.updater.javafx` when compatible. If the lightweight archive is unusable, the core tries the complete platform archive from the same publication, then Swing.

## Documentation map

| File | Audience | Purpose |
|------|----------|---------|
| `README.md` / `README_CN.md` | Operators and maintainers | Build, deployment, configuration and platform preset publication. |
| `GUI_ADAPTER_API.md` / `GUI_ADAPTER_API_CN.md` | GUI developers | Public GUI contract, preset protocol and metadata, and V1/V2 adapter development. |

## Overview

| Component | Role |
|-----------|------|
| **Server** (Python/Flask, Docker) | Hosts file manifests & resource downloads via a REST API. |
| **Agent** (Java, `-javaagent`) | Loaded at Minecraft startup — checks for updates, shows GUI progress, syncs files, then lets the game launch. |

### Two-JAR design (safe self-update)

| JAR | Role |
|-----|------|
| `UpdateAgent.jar` (Launcher) | Thin wrapper loaded by `-javaagent`. Replaces the core JAR at startup if a `.jar.new` exists, then delegates to it. **Never updated**, which avoids file-lock issues on Windows. |
| `UpdateAgent_core.jar` (Core) | The actual update logic: HTTP sync, GUI, file cleanup. **Can be self-updated** — a new version is downloaded as `.jar.new` and swapped in on the next launch. |

### Startup flow

```mermaid
sequenceDiagram
    participant MC as Minecraft
    participant L as Launcher.jar
    participant A as Core agent
    participant S as Update server
    MC->>L: -javaagent premain
    L->>L: swap core JAR if .new exists
    L->>A: load UpdateAgent_core.jar + delegate
    A->>A: resolve config, pick GUI adapter
    A->>S: GET /api/v3/manifest (signed)
    A->>A: agent self-update check
    loop each managed file
        A->>A: SHA-256 compare
        alt missing or mismatch
            A->>S: GET /api/files/<path>
            A->>A: verify hash + atomic replace
        end
    end
    A->>A: clean stale files
    A-->>MC: release launch latch → game starts
```

### Agent source layout

The core agent is composed of small layers (all under `com.zack88604.autoupdater`):

| Package | Responsibility |
|---------|----------------|
| `application` | `UpdateController` (lifecycle), `UpdateService` (business flow), events, state reduction, and rate-limited state rendering. |
| `domain` | `Manifest`, `FileEntry`, `UpdateResult`, `AgentArtifact`. |
| `infrastructure` | `FileManager`, `ServerClient`, JSON parsing. |
| `gui.api` | Toolkit-neutral GUI contracts and Java-helper protocol APIs. |
| `gui.swing` | Built-in Swing adapter and trusted preset chooser. |
| `gui.preset` | V1 in-process and V2 isolated helper preset discovery, validation, and loading. |
| `bootstrap` / `config` | Agent entry point composition and configuration resolution. |

## Quick Start

### Server

```bash
# From this repository root: build the agent first
bash agent/build.sh

# Create persistent server data and publish the current core JAR
mkdir -p /srv/mc-update/files /srv/mc-update/agent /srv/mc-update/gui-presets
cp agent/UpdateAgent_core.jar /srv/mc-update/agent/

# Build and run the server from this repository root
docker build -t mc-update-service .
docker run -d -p 25565:25565 \
  -v /srv/mc-update:/data \
  --name mc-update mc-update-service

# After changing files or update-config.json, regenerate the manifest
docker exec mc-update python3 /app/generate_manifest.py \
  --dir /data/files --out /data --agent-jar /data/agent/UpdateAgent_core.jar
```

### Agent

```bash
# Linux/macOS (requires JDK 17 or later)
bash agent/build.sh
bash agent/setup-agent.sh ~/.minecraft/versions/1.20.1 http://your-server:25565 BASE64_X509_ED25519_PUBLIC_KEY

# Windows
agent\build.bat
agent\setup-agent.bat C:\path\to\instance http://your-server:25565 BASE64_X509_ED25519_PUBLIC_KEY
```

The setup script writes server configuration to `mc-update.properties` in the game directory and appends `-javaagent:<path>/UpdateAgent.jar` to the launcher's JVM arguments.

Runtime files owned by the updater:

```text
<game-dir>/
├── mc-update.properties                 # persistent server/debug/adapter settings
└── .mc-update/
    ├── gui-selection.properties          # optional remembered GUI choice
    ├── gui-server-trust.properties       # approved server URL + preset identity
    ├── gui-presets/                      # local and server-downloaded preset JARs
    └── gui-runtimes/                     # verified V2 helper runtime extraction
```

### Run instance synchronization in a separate process

```text
java -jar UpdateAgent_core.jar --config "<game directory>/mc-update.properties" --game-dir "<game directory>"
```

Use Java 17 or later. BF656 reads the configuration from the game run directory. The file is required and must specify `server`. The standalone entry point uses the built-in Swing interface and lets the caller manage core versions. Exit code `0` means synchronization succeeded. Stopping the update rolls back the current changes and returns `2` if the signed cache and local files pass verification. Exit code `1` means failure, and BF656 also recognizes the cancellation code `3` from older cores. The caller starts the game only after receiving `0` or `2`.

The build scripts package the core with `BF656-Updater-Protocol: 1` in its JAR manifest. A core with this attribute writes `BF656_UPDATER_READY` to stdout after initializing the standalone window and before starting resource synchronization. BF656 can use this marker to switch to a new core and can try its previous core if the candidate exits before the marker. Publish the JAR through the existing `/api/agent` route and regenerate the signed `/api/v3/manifest` so its `agent` entry describes the new file.

## Signed-manifest setup

The server generates its persistent Ed25519 signing key under `/data/manifest-keys/` the first time it signs a manifest. Its private key is never exposed. Copy `/data/manifest-keys/manifest-signing-public.der.base64` to each client through an authenticated administrator channel and pin it in `mc-update.properties`:

```properties
server=http://your-server:25565
manifest-public-key=BASE64_X509_ED25519_PUBLIC_KEY
# Optional: manifest-key-id=ed25519-0123456789abcdef
```

When no public key is configured, the client shows a one-time confirmation with the server URL, key ID, and SHA-256 fingerprint; approval pins the key locally. A pinned key is never replaced automatically. The client fetches `/api/v3/manifest` and verifies the Ed25519 signature, expiry, and embedded manifest hash before touching files. The current core and build scripts require Java 17 or later. `/api/v3/manifest-public-key` is for administrator inspection only; clients never trust it automatically. `/api/v2/manifest` remains available for legacy clients.

## Safe skip update

Downloads emit network-wait feedback after about five seconds without new data.
By default, one source permits three consecutive failures without meaningful progress; with
multiple sources this budget covers at least every configured source. Advancing
the current file's real byte count by at least the configured percentage (default one percent) beyond the high-water
mark at the start of that attempt resets the budget. Replayed bytes and integrity
failures do not.
Sources are visited in order. Retries first request the
temporary file's current byte offset, validate `Content-Range`, and send `If-Range`
when a strong ETag is available. Full responses reset progress and overwrite the
temporary file; size or SHA-256 failures restart with fresh bytes. Exhausted retries
stop the update immediately, preserving the failed file's progress and preventing
later downloads, stale-file cleanup, or trusted-cache writes. Connect, manifest-read,
and file-read timeouts default to 10, 30, and 60 seconds and can be configured in
`mc-update.properties`. Resume currently applies within one run, not across restarts.

Failed updates offer “Use trusted version”, “Retry update”, and “Exit”. Manual retry
fetches a fresh manifest, keeps installed changes, and skips files that still match
their checksums. All attempts retain the original rollback backups until success,
recovery, or exit.

After a complete update, the agent verifies every manifest resource locally and atomically caches the already Ed25519-signed v3 envelope in `.mc-update/signed-manifest-cache.properties`. When the user confirms skipping an in-progress update, the agent first rolls back that run, then re-verifies the cached Ed25519 signature, expiry, server identity, manifest hash, and SHA-256/size of every listed local resource. Any missing, changed, expired, or manually modified cache entry blocks Minecraft startup.

## Server Maintenance Mode

Add a `maintenance` object to `/data/update-config.json`, keeping existing fields:

```json
"maintenance": {
  "enabled": true,
  "message": "The server is under maintenance.\nPlease try again later."
}
```

Maintenance is disabled by default. Configuration is read on each manifest request;
turning it off needs neither a restart nor manifest regeneration. `enabled` must be
a boolean. `message` supports Unicode, newlines and quotes (up to 4096 characters);
missing or blank text uses a default. Replace the complete configuration atomically
to avoid exposing partially written JSON.

Only `/api/v2/manifest` and `/api/v3/manifest` are gated, returning HTTP 503 with
`{"code":"MAINTENANCE","message":"…"}` and `Cache-Control: no-store`.
Resource, core-agent and GUI-preset downloads and health checks remain available.
Admission is checked on initial update and manual retry. An admitted round,
including remaining files, automatic retries, range recovery and automatic mirror
failover, can finish without checking maintenance again.

Clients skip maintenance servers and try other configured sources. The maintenance
dialog appears only when every configured source explicitly reports maintenance,
using the first configured server's message, regardless of the currently selected
mirror. Mixed maintenance and network/ordinary HTTP failures remain ordinary failures.

The dialog offers only trusted-version launch and exit. Trusted launch rolls back
this update's changes and verifies the cached signature, expiry, server identity
and local resources before allowing Minecraft to start; missing or invalid cache
prevents launch. Exit keeps installed changes without rollback or Minecraft launch,
reusing the normal failed-update exit flow.
Publish the updated core and preset before enabling maintenance; older clients
can be blocked at the manifest endpoint but lack the dedicated dialog.

## API

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/api/v2/manifest` | GET | Full file manifest (paths, SHA-256, sizes) |
| `/api/v3/manifest` | GET | Ed25519-signed manifest envelope for pinned-key clients |
| `/api/v3/manifest-public-key` | GET | Public-key descriptor for administrator pinning |
| `/api/files/<path>` | GET | Download a resource file |
| `/api/agent` | GET | Download the latest `UpdateAgent_core.jar` |
| `/api/v2/gui-preset` | GET | Optional legacy single-archive GUI-preset descriptor |
| `/api/v3/gui-preset` | GET | Platform catalog selected by the client's JVM environment |
| `/api/v2/gui-presets/<archive>.jar` | GET | Archive named by a GUI-preset descriptor |
| `/api/config` | GET | Managed paths & excluded paths configuration |
| `/api/generate` | POST | Generate configured server targets (token-protected) |
| `/api/health` | GET | Health check |

## GUI Adapter Development

The updater renders through a toolkit-neutral GUI boundary. The built-in Swing
adapter is the default; custom toolkits can plug in **without touching update
logic or lifecycle control** in two ways:

| Way | How | When to use |
|-----|-----|-------------|
| **Compile-in + property** | Compile your factory into the core JAR, set `mc-update.gui-adapter=<class>` | You own/rebuild the agent. |
| **External preset** | Drop a V1 adapter JAR or V2 Java-helper JAR into `.mc-update/gui-presets/`, then choose it on first launch | Distributing a GUI independently, no agent rebuild. |

See [GUI Adapter API](GUI_ADAPTER_API.md) for the full tutorial and API reference.

## Configuration

### Server (env vars)

| Variable | Default | Description |
|----------|---------|-------------|
| `PORT` | `25565` | HTTP port |
| `GENERATE_TOKEN` | *(empty)* | Protects `/api/generate` |
| `MANIFEST_SIGNATURE_TTL_SECONDS` | `604800` | Signed-manifest lifetime (1 second–31 days) |
| `DEBUG` | `false` | Flask debug mode |

### Agent (JVM properties)

Configuration is resolved in this order (normal mode):

1. `mc-update.properties` in the game directory *(written by setup script)*
2. Inline `-javaagent` arguments
3. `-D` system properties
4. Built-in defaults

(`admin=true` in the inline arguments reverses to: arguments → system properties → file.)

| Property | Default | Description |
|----------|---------|-------------|
| `mc-update.server` | `http://localhost:25565` | Server URL(s) — comma-separated for **multi-source fallback** |
| `mc-update.game-dir` | `.` | Minecraft directory |
| `mc-update.debug` | `false` | Keep GUI open after sync |
| `mc-update.gui-adapter` | *(built-in Swing)* | Fully qualified `GuiAdapterFactory` class |
| `mc-update.server-gui` | `disabled` | `disabled`, `recommended`, or `required` server-preset policy |
| `mc-update.manifest-public-key` | *(required)* | Base64 X.509 Ed25519 public key pinned by the administrator |
| `mc-update.manifest-key-id` | *(optional)* | Expected `ed25519-…` key identifier |
| `mc-update.max-no-progress-failures` | `3` | Consecutive no-progress failures allowed per file; effective budget also covers every server (1–1000) |
| `mc-update.connect-timeout-seconds` | `10` | Main update connection timeout in seconds (1–3600) |
| `mc-update.manifest-read-timeout-seconds` | `30` | Manifest read inactivity timeout in seconds (1–3600) |
| `mc-update.download-read-timeout-seconds` | `60` | File read inactivity timeout in seconds (1–3600) |
| `mc-update.progress-reset-threshold-percent` | `1` | New bytes beyond the previous high-water mark needed in one attempt to reset the failure count (1–100) |

**Recommended: `mc-update.properties`** (written by setup script):
```properties
server=http://cdn1.example.com:25565,http://cdn2.example.com:8443
max-no-progress-failures=3
connect-timeout-seconds=10
manifest-read-timeout-seconds=30
download-read-timeout-seconds=60
progress-reset-threshold-percent=1
```

**Inline agent args**:
```
-javaagent:UpdateAgent.jar=server=http://1.2.3.4:25565,game-dir=C:\mc,debug=true
```

**Multi-server fallback** (automatically tries the next server on failure):
```
-javaagent:UpdateAgent.jar=server=http://cdn1.example.com:25565,http://cdn2.example.com:8443
```

**Admin mode** (`admin=true`) — useful for one-off overrides; the inline value wins:
```
-javaagent:UpdateAgent.jar=admin=true,server=http://override:25565
```

### Server-published GUI presets

A server can publish an optional GUI preset outside the game-file manifest,
with separate archives for different platforms. The client selects a compatible
archive using the OS, architecture and Java version of the JVM that launches
Minecraft. The core requires Java 17+ and must also meet the selected preset's
minimum Java version.

#### Platforms and publication configuration

| Platform identifier | JVM environment | Example filename suffix |
|---------------------|-----------------|-------------------------|
| `windows-x64` | Windows x64 | `win.jar` |
| `linux-x64` | Linux x64 | `linux.jar` |
| `macos-x64` | macOS x64 | `mac.jar` |
| `macos-arm64` | macOS ARM64 | `mac-aarch64.jar` |

`amd64` / `x86_64` / `x64` normalize to x64; `aarch64` / `arm64` normalize to
ARM64. Apple Silicon running x64 Java selects the macOS x64 archive. Unknown
systems, 32-bit JVMs and environments without a compatible variant use Swing;
the normal resource-update flow continues.

Upload the required JARs to `/srv/mc-update/gui-presets/`, then merge the
`generation` block into the existing `/srv/mc-update/update-config.json`,
preserving other sync and maintenance settings:

```json
{
  "managed_paths": ["mods/", "config/", "resourcepacks/"],
  "excluded_paths": ["config/secret.cfg"],
  "generation": {
    "targets": ["manifest", "gui-preset"],
    "gui_preset": {
      "id": "example-javafx",
      "version": "1.0.0",
      "file": "example-javafx-1.0.0-win.jar",
      "variants": {
        "windows-x64": "example-javafx-1.0.0-win.jar",
        "linux-x64": "example-javafx-1.0.0-linux.jar",
        "macos-x64": "example-javafx-1.0.0-mac.jar",
        "macos-arm64": "example-javafx-1.0.0-mac-aarch64.jar"
      }
    }
  }
}
```

- `variants` maps platform identifiers to filenames. A Windows-only mapping is
  valid and requires only the Windows archive. Every declared file must exist;
  an empty or `null` mapping is invalid.
- `file` is an optional single-archive entry for legacy clients. Omit it if
  legacy support is unnecessary; configuring only `file` preserves single-archive
  publication. An unmatched v3 catalog does not trigger a v2 download from the
  same server.
- Each variant must declare the configured platform and version in its metadata.
  The minimum Java version is read from its runtime manifest. See
  [GUI API: archive metadata](GUI_ADAPTER_API.md#71-archive-metadata).
- The filenames above are generic examples. For a concrete preset such as
  [FireflyTornado JavaFX UI Preset](https://github.com/FireflyTornado/UI-preset-for-Zack88604-Minecraft-server-updater),
  follow its README to build and use its actual filenames and version.

#### Generate and verify

When `GENERATE_TOKEN` is configured, include the existing token in the request:

```bash
curl -fsS -X POST https://update.example.com/api/generate \
  -H "X-Generate-Token: $GENERATE_TOKEN"
```

`/api/generate` reads server-side configuration and does not upload code. After
validating all declared files, it computes SHA-256 hashes and sizes and atomically
replaces `/srv/mc-update/gui-preset.json`. An invalid declaration or missing file
rejects preset publication and leaves the previous preset descriptor unchanged.
Without a `generation` block, the default target is `["manifest"]`.
`/api/config` exposes only `managed_paths` and `excluded_paths`, never `generation`.

Check the platform catalog after publication; the legacy endpoint is also
available when `file` is configured:

```bash
curl -fsS https://update.example.com/api/v3/gui-preset
curl -fsS https://update.example.com/api/v2/gui-preset
```

The descriptor format is documented in
[GUI API: server-published presets](GUI_ADAPTER_API.md#server-published-presets).

#### Client policy and compatibility

Enable the feature in the game directory's `mc-update.properties`:

```properties
server-gui=recommended
```

`disabled` (default) does not query server offers. `recommended` respects a
remembered local choice and refreshes a selected server preset. `required`
prefers the server preset. An explicit `gui-adapter` always takes precedence.
First use of each `server URL + preset id` identity requires user approval;
version or platform changes retain that identity. An incompatible archive,
failed download/verification or helper startup failure falls back to Swing.
Automatic fallback is not remembered as a user preference.

| Client / server capability | Behavior |
|----------------------------|----------|
| v3-capable client / platform publication | Selects an exact compatible variant; otherwise Swing |
| v3-capable client / old server or only `file` configured | Tries v2 only after v3 returns 404/405 |
| v2-only client / server offering `file` | Uses that single archive without platform selection |
| Invalid v3, HTTP 503 or failed download | No v2 downgrade on the same server; other configured mirrors may be tried |

The client uses `.mc-update/gui-presets/server-<id>.jar`, verifying and atomically
replacing the same file when the version or JVM platform changes. Runtime-cache
behavior is described in [GUI API: runtime manifest](GUI_ADAPTER_API.md#72-runtime-manifest).

#### Version publication and CDN

Use a new version and filename when preset content changes, retaining the same
`id`. Upload the required platform archives, then update the configuration and
generate the descriptors. For initial platform support, prepare the preset
archives first, deploy the server supporting both APIs, then distribute the
v3-capable core. Existing clients install a downloaded core update on their next
launch.

Prewarm the `/api/v2/gui-presets/<archive>.jar` file URLs named by the catalog's
`path` fields. `/api/v3/gui-preset` and `/api/v2/gui-preset` are dynamic descriptors
and must bypass CDN caching. When replacing an already cached filename, purge
that file's CDN cache before prewarming and verify the CDN's actual size and
hash; inconsistent archives are rejected and cause Swing fallback.

Use HTTPS in production. `GENERATE_TOKEN` protects publication, not client
downloads, and should not be distributed in client configuration. Test each
platform's window behavior on the corresponding OS and JVM.

### Selective Sync (`update-config.json`)

Place this file in the mounted server data root (for the example above,
`/srv/mc-update/update-config.json`).

```json
{
  "managed_paths": ["mods/", "config/", "resourcepacks/", "options.txt"],
  "excluded_paths": ["config/secret.cfg", "mods/skip_this/"]
}
```

| Pattern | Matches |
|---------|---------|
| `path/` (trailing slash) | Everything under that directory, recursively |
| `file.txt` (bare name) | That exact file only |
| `*` | Everything (only valid as a whole `managed_paths` entry) |

`excluded_paths` override `managed_paths` — excluded files are neither synced nor
cleaned up. Defaults: `managed_paths: ["*"]`, `excluded_paths: []`.

## Project Structure

```text
├── README.md / README_CN.md              # operator and maintainer guides
├── GUI_ADAPTER_API.md / GUI_ADAPTER_API_CN.md  # public GUI extension contract
├── LICENSE                               # MIT license
├── Dockerfile                            # server image, built from this root
├── server/
│   ├── app.py                            # Flask API
│   ├── entrypoint.sh                     # container entrypoint
│   ├── generate_manifest.py              # manifest generator
│   ├── gui_presets.py                    # single-archive and platform preset publication validation
│   └── requirements.txt
└── agent/
    ├── META-INF/MANIFEST.MF              # java-agent launcher manifest
    ├── build.sh / build.bat              # builds the two JARs
    ├── setup-agent.sh / setup-agent.bat  # writes game-directory setup
    └── src/
        ├── Launcher.java                 # stable launcher, never self-updated
        ├── UpdateAgent.java              # compatibility facade
        └── com/zack88604/autoupdater/
            ├── bootstrap/                # composition root
            ├── config/                   # configuration precedence
            ├── application/              # update flow, cancellation, UI state pump
            ├── domain/                   # manifest value objects
            ├── infrastructure/           # files, HTTP, JSON
            └── gui/
                ├── api/                  # public GUI and helper contracts
                ├── swing/                # built-in fallback GUI
                └── preset/               # V1/V2 external preset runtime
```

Build output:
- `agent/UpdateAgent.jar` — launcher JAR loaded by `-javaagent`
- `agent/UpdateAgent_core.jar` — self-updatable core JAR

## License

MIT
