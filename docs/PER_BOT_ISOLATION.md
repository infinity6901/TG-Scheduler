# Per-bot isolation

This document analyses how far TG-Scheduler can isolate hosted bots from one another, what Android
actually enforces, and which design to adopt. It is a research and design note; it does not describe
shipped behaviour. The authoritative description of the current runtime is
[ISOLATED_PYTHON_RUNTIME.md](ISOLATED_PYTHON_RUNTIME.md).

Terminology used below:

- **Fault isolation** — one bot crashing, hanging or exhausting memory does not take down the others.
- **Security isolation** — a hostile bot cannot read or affect another bot's data, credentials or
  lifecycle, even if it tries. This requires a kernel-enforced principal boundary (UID, VM, or
  container), not a process boundary inside one UID.

## Current architecture

Bots are hosted in two Android packages with different UIDs:

```
com.infinity.dailygroupmessenger            (UID A, scheduler app)
  BotManager, BotHostService (foreground service)
  TDLib sessions, messenger_config.json, db.key.enc
  HostBridge -> brokered HTTPS

        Binder, guarded by permission BOT_RUNTIME (protectionLevel=signature)

com.infinity.dailygroupmessenger.botruntime (UID B, companion APK)
  no Android permissions, no INTERNET, allowBackup=false, no cleartext
  one CPython 3.13 interpreter (Chaquopy)
  bot A thread | bot B thread | bot C thread
  shared sys.modules, thread-local os.environ overlay
  filesDir/bots/<botId>/  (visible to every bot in this UID)
```

Evidence: `app/src/main/AndroidManifest.xml` (permission, package queries),
`bot-hosting-runtime/bot-runtime/src/main/AndroidManifest.xml` (no permissions, exported service
behind the signature permission), and
`bot-hosting-runtime/bot-runtime/src/main/java/com/infinity/dailygroupmessenger/runtime/PythonRuntimeService.kt`
(class comment). The CI job `.github/workflows/qa-build-test.yml` fails the build if the companion
gains a permission or the service stops being protected by the signature permission.

### What is already isolated

| Boundary | Enforced by | Status |
| --- | --- | --- |
| Scheduler secrets and TDLib sessions vs. bot code | Linux UID + app sandbox | Isolated |
| Bot code vs. Android permissions | Companion declares none | Isolated |
| Network egress | No `INTERNET` in the companion; HTTPS-only broker with size and timeout caps | Brokered |
| Bot workspace archive transport | Zip validation, symlink and path-escape rejection, size caps | Hardened |
| Bot ↔ bot memory, files, lifecycle | Nothing | **Not isolated** |

### What a hostile script can do today

A downloaded Python bot runs with the companion UID and can therefore:

1. Enumerate `filesDir/bots/` and read every other bot's `data/`, `extra/` and `script.py`.
2. Read other bots' configured tokens. `BOT_TOKEN` is materialised into the environment at
   `app/src/main/java/com/infinity/dailygroupmessenger/bot/pythonengine/PythonBotRunner.kt` (env
   construction) and is also present in each bot's workspace.
3. Exfiltrate any token: `HostBridge.httpRequest` enforces HTTPS, method, size and timeout limits but
   has no destination allowlist, so any host is reachable
   (`PythonBotRunner.kt`, `HostBridge` inner class).
4. Stop or disrupt other bots: `bot_host.stop_bot(other_id)` is importable, and force-stop injects
   `SystemExit` into the target bot's threads (`bot-hosting-runtime/bot-runtime/src/main/python/bot_host.py`).
5. Escape the environment overlay. The `os.environ` proxy is thread-local and cooperative; the real
   process environment, `os.putenv`, `ctypes` and other threads' `_bot_env` remain reachable.
6. Exhaust memory, disk or the single interpreter and take down every Python bot at once.

The shared interpreter and workspace are documented as a deliberate limitation in
`ISOLATED_PYTHON_RUNTIME.md` and in the companion `README.md`. The remainder of this document is
about closing that gap.

## Why threads and `android:process` are not a security boundary

Android's only app-level security boundary is the UID. Every component of one package runs under the
same UID regardless of how many processes it is spread across, so `android:process` changes memory
layout and crash domains but not file access, signalling or capability scope. A second process in the
same package can still open the first process's files and send it signals.

`android:isolatedProcess="true"` does create a separate, permission-less UID (`isolated_app` domain),
but it also:

- grants no permissions and no `INTERNET`, and permits only sockets received over IPC;
- provides no writable app data directory, which Chaquopy needs to extract its standard library and
  native runtime.

Chaquopy itself runs one interpreter inside the process that starts it and does not support
`multiprocessing`, so an isolated process cannot host a normal Chaquopy bot without replacing the
runtime. Using it would mean a pure capability worker that only speaks Binder and uses host-provided
file descriptors, which is a rewrite, not a configuration change.

## Options

| Option | Real security boundary | Runs Chaquopy as-is | Available to a sideloaded app | Assessment |
| --- | --- | --- | --- | --- |
| Host-side capability broker (no token in runtime) | No, but removes the dominant attack | Yes | Yes | **Do first**; highest risk reduction per change |
| Process pool via `android:process` | No (same UID, same files, same signals) | Yes, one interpreter per process | Yes | **Best next step**; fault isolation only |
| `android:isolatedProcess="true"` | Yes | No (no permissions, no data dir) | Yes | Rejected: incompatible with Chaquopy |
| One worker APK per bot (distinct `applicationId`) | Yes (own UID and data dir) | Yes | Yes, with install friction | Viable for a small, fixed number of bots |
| Secondary Android user per bot (device owner) | Yes (own UID space and `/data`) | Yes | Only after device-owner provisioning | Heavy; suited to a dedicated device |
| AVF / pKVM Microdroid VM | Yes (hardware VM) | No | No: `VirtualMachineManager` is a system API | Unavailable |
| Root with namespaces and chroot | Yes (kernel namespaces) | No (run real CPython) | Only on rooted devices | Strongest, but requires root |
| proot / Termux without root | No (ptrace path rewriting) | No | Yes | Cosmetic; not a boundary |
| WASM Python in a WebView renderer | Likely yes (sandboxed renderer process, IPC-only bridge) | No (different runtime) | Yes | **Most promising unexplored option** for untrusted bots |
| SDK Sandbox | Used to be UID-isolated | No | No: deprecated in API 37, foreground-only | Dead end |
| Per-bot encryption of workspaces | No (same UID can use the same Keystore aliases) | Yes | Yes | Protects backups and other apps, not bots from each other |

Notes on the less obvious rows:

- **Worker APKs.** Android has no unprivileged API to mint new UIDs dynamically, so a worker APK must
  be prebuilt with its own `applicationId` and installed ahead of time. Installing another APK from
  the host requires `REQUEST_INSTALL_PACKAGES` and a user confirmation per package (or device-owner
  silent install). This is a real boundary, but the install flow makes it unsuitable for arbitrary
  many bots.
- **Secondary users.** `DevicePolicyManager.createAndManageUser` with `SKIP_SETUP_WIZARD` gives each
  bot its own UID space and `/data`, and `installExistingPackage` installs the worker into it. It
  requires the scheduler to be device owner (`adb shell dpm set-device-owner` on a dedicated device).
  Non-current users are awkward to keep running as 24/7 foreground services, and ephemeral users do
  not survive reboot.
- **WASM in a WebView.** Android's WebView renderer is a separate, sandboxed process, and
  `postMessage` is a genuine IPC boundary. A CPython-to-WASM build (Pyodide or equivalent) would give
  a bot no filesystem and no sockets, with capabilities exposed only through a JsBridge. Costs are a
  second runtime path, no C extensions, no thread/`asyncio` parity, extra size and lower throughput.
  It should be evaluated with a spike before being promised.
- **AVF.** Android Virtualization Framework exists, but `VirtualMachineManager` and
  `VirtualizationService` are system APIs behind `MANAGE_VIRTUAL_MACHINE`; a normal app cannot use
  them.

## Recommended plan

The plan is ordered by value per unit of risk. Phases 0 and 1 preserve the existing two-APK
architecture and the green build; Phase 2 is a product decision.

Implementation status (as of this change): Phase 0 and Phase 1 are implemented in this repository.
Phase 2 remains a product decision and is not implemented here.

### Phase 0 — Capability brokering (removes the dominant attack)

Goal: a bot can act only as itself, and a stolen token is no longer possible.

1. Stop materialising `BOT_TOKEN` into the runtime environment in `PythonBotRunner.buildEnv`. The
   token is kept in the host process only (passed to `HostBridge` at start time).
2. Added `telegramCall(String method, String paramsJson)` to the Bridge AIDL
   (`bot-hosting-runtime/bot-runtime-api/src/main/aidl/.../IBotHostBridge.aidl`), implemented by the
   host `HostBridge`. The host resolves the token from the bot's configuration, validates the method
   (`^[A-Za-z0-9_]+$`), caps the payload, and returns JSON. Implemented the Python side in
   `bot-hosting-runtime/bot-runtime/src/main/python/bot_runtime.py` as `telegram(method, **params)`.
3. Added a destination allowlist to `HostBridge.httpRequest`, defaulting to `api.telegram.org`, so a
   compromised bot cannot ship data to an arbitrary endpoint.
4. Added a best-effort accounting limit (not a hard quota) in `bot_runtime.write_data`/`delete_data`
   (`_MAX_BOT_DISK_BYTES`, 32 MiB), tracked per data-directory. Note: this is defense in depth — raw
   `open()` calls bypass it, and true per-app quotas are unavailable to a normal Android app. The
   companion workspace archive is additionally capped at 32 MiB on import.
5. Updated the Bots UI (`BotEditorFields.kt`) and `ISOLATED_PYTHON_RUNTIME.md` to state the trust
   model and the `bot_runtime.telegram()` migration path in user-facing terms.

Impact: cross-bot credential theft, arbitrary exfiltration and unbounded disk growth are removed.
Cross-bot file reads and sabotage remain until Phase 2.

Compatibility: `bot-hosting-runtime/**` is the TG-bot-hosting submodule, so AIDL and Python changes
land upstream first and then the submodule pointer is bumped here. Both APKs are already required to
be built and installed together, so the AIDL change does not add an install constraint.

### Phase 1 — Process pool per bot (fault isolation)

Goal: one process and one CPython interpreter per bot, so a crash, hang or memory blow-up is
contained.

Chaquopy runs one interpreter per process, and `multiprocessing` is unsupported, so the only way to
get a separate interpreter is a separate Android process. `android:process` values are static, so a
fixed pool is used rather than dynamic names.

1. Declared a fixed pool in `bot-hosting-runtime/bot-runtime/src/main/AndroidManifest.xml`:
   `PythonRuntimeService0..3` with `android:process=":bot0"` … `":bot3"`. Each component keeps
   `android:exported="true"` and the existing `com.infinity.dailygroupmessenger.permission.BOT_RUNTIME`
   signature permission. Each slot is a thin subclass of `PythonRuntimeService` so the host can bind
   to a specific process.
2. The companion enforces one bot per process: `startBot` rejects a second bot when the slot's run
   map is non-empty (`PythonRuntimeService.kt`), so a stale or spoofed call cannot attach to an
   occupied slot.
3. Not implemented: `Binder.getCallingUid()` caller pinning. The signature permission already
   restricts binding to the host app (same signing key), so this is redundant in practice.
4. `PythonBotRunner.start` leases a slot from `SlotPool`: the slot the bot id hashes to
   (`Math.floorMod(botId.hashCode(), poolSize)`) when free, otherwise the first free slot. The lease
   is held while the bot runs and released on stop, failure or runtime disconnect. Two bots whose ids
   collide therefore get different slots instead of failing.
5. Not implemented: hard reset (`exitProcess(0)` after threads fail to wind down). A stuck slot
   currently holds until the bot's threads exit naturally; this can be added later using
   `bot_host.live_thread_count(bot_id)`.
6. The pool is fixed at 4 slots, so at most four Python bots run at once. A fifth start fails with
   "All 4 Python runtime slots are in use"; extra bots never silently share a slot.

What this fixes: shared `sys.modules`, `sys.stdout`, `builtins` and `os.environ`; cross-bot
`stop_bot`; one bot's uncaught crash or native abort killing the others; LMK reclaiming one bot
instead of all of them.

What it does not fix, and must stay documented: same UID means bots can still read each other's
`filesDir/bots/<id>/` and can still signal each other's processes. The process pool is fault
isolation, not a sandbox.

Risks to verify before shipping:

- Chaquopy extracts its standard library on first start. Confirm N processes extracting into the same
  `filesDir` concurrently is safe, or serialise the first start.
- Budget roughly 25–40 MB of RSS per process and check the low-memory behaviour on a real device.
- Log routing must stay per bot; the thread-tagged proxies in `bot_host.py` assume a shared
  interpreter, so the per-process case needs re-checking.

### Phase 2 — Security isolation (only if bots are untrusted)

Choose one, based on device posture and expected number of bots:

| Situation | Choice | Provisioning |
| --- | --- | --- |
| Dedicated device, many bots, strong guarantee | One managed user per bot via device owner | `adb shell dpm set-device-owner`; accept non-current-user and reboot caveats |
| Rooted device | Per-bot namespaces and chroot with real CPython | Root |
| A few fixed, trusted bots | Prebuilt worker APKs with distinct `applicationId`s | User installs each worker once |
| Untrusted bots from third parties | Move execution off-device (container/VM); keep the phone as control plane | Server or desktop host |
| Untrusted bots, must stay on-device | WASM Python in a WebView sandbox, after a spike | None |

If bots are your own or mutually trusted, Phase 0 plus Phase 1 is the correct stopping point. Do not
label it a sandbox; label it fault isolation.

## Limits that no in-app design removes

- There is no unprivileged per-app cgroup, `rlimit` or network-namespace API. CPU, memory and
  bandwidth caps can only be approximated with process count, watchdogs and quotas.
- Telegram Bot API `409 Conflict` means a token is polled by more than one client. It is a token
  lifecycle problem and is unrelated to process or UID isolation.
- Backups, `adb backup` and other apps are already covered by `allowBackup=false` and the app sandbox;
  they are not the threat this document addresses.
- A malicious update to the companion APK defeats every in-app measure, because the companion is
  trusted code. Distribution integrity is a release-process concern.

## Verification checklist

Use this when implementing any phase:

- CI manifest assertions still pass: companion has zero permissions; runtime service is exported only
  behind the signature permission (`.github/workflows/qa-build-test.yml`).
- A second bot cannot start in an occupied slot, and a stale bot id cannot continue running in it.
- Killing one bot's process leaves the others running, logging and restartable.
- After a hard reset, the slot is reusable and the bot's bridge is revoked.
- A script cannot read another bot's workspace *after Phase 2*, not merely after Phase 1.
- A script cannot obtain another bot's token or reach a non-allowlisted host after Phase 0.
- `bot_runtime.should_stop()`, `stop_bot` timing and crash backoff (5/15/30/60/300 s, five crashes per
  10 minutes) still behave as documented in `BotManager` and `CrashBackoff`.

## References

- Android app sandbox and UID model: <https://developer.android.com/guide/topics/manifest/manifest-intro>
- `android:process` and `android:isolatedProcess`:
  <https://developer.android.com/guide/topics/manifest/service-element>
- AOSP SELinux policy for isolated apps (`isolated_app.te`): socket creation is denied; only
  FDs received over IPC are usable.
- Chaquopy FAQ (one interpreter per process; `android:process` for isolation):
  <https://chaquo.com/chaquopy/doc/current/faq.html>
- `DevicePolicyManager.createAndManageUser`:
  <https://developer.android.com/reference/android/app/admin/DevicePolicyManager>
- Android Virtualization Framework: <https://source.android.com/docs/core/virtualization>
- SDK Sandbox deprecation: <https://developer.android.com/reference/android/app/sdksandbox/SdkSandboxManager>
