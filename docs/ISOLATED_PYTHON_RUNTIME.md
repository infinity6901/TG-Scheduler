# Isolated Python runtime

Imported scripts run in the [TG-bot-hosting companion project](https://github.com/infinity6901/TG-bot-hosting),
included as the `bot-hosting-runtime` submodule and built as `:bot-runtime`. It is a separate Android
package with its own UID and no declared permissions. The scheduler app keeps Telegram sessions, scheduler settings, other account data, and
bot configuration in its own package. A script receives only its own source, environment (including
its configured bot token), `data/` and `extra/` workspace, plus a narrow Binder callback for logging
and HTTP requests.

The companion package does not have `INTERNET`. Python scripts must use
`bot_runtime.http_request(method, url, headers=None, body=None, timeout=15.0)` for HTTPS, or
`bot_runtime.telegram(method, **params)` to call the Telegram Bot API. Requests are sent by the
scheduler app, limited to 512 KiB per request/response, use a timeout of at most 60 seconds, and do
not follow redirects automatically. `http_request` is destination-allowlisted (default:
`api.telegram.org`); `telegram` is the recommended path for Bot API calls because the host resolves
the bot token, so **the token never travels into the companion process**. Raw sockets and direct
`urllib`/`requests` networking in the companion will fail.

The HTTP bridge is per-bot and revocable: stopping or deleting a bot revokes its capability. Raw
file access (`open()`) is not confined to `data/`/`extra/` — only the `bot_runtime` helpers enforce
the per-bot path guard — and scripts share the companion UID, so they can still read one another's
workspaces. Run only scripts you trust together.

`BOT_DATA_DIR` and `BOT_EXTRA_DIR` are paths in the companion package's private workspace. Existing
file and SQLite code can keep using those paths. On the first successful start, the companion imports
the bot's legacy data files and helper modules. After that, the companion copy is authoritative. The
old host-side data copy is removed after startup. Deleting a bot removes its companion workspace.
Uninstalling the companion app also removes those workspaces.

Scripts run one per CPython process in a fixed process pool (`:bot0` .. `:bot3`) inside the
companion, so each bot has its own interpreter, `sys.modules`, threads and memory space. They still
share the companion app's UID, so this is fault isolation, not a security boundary: a script can
read other bots' companion workspaces and configured tokens. The bot token is no longer injected
into the runtime environment — use `bot_runtime.telegram()` instead — so a compromised bot cannot
read another bot's token from `os.environ`. Do not run mutually untrusted scripts together.
[PER_BOT_ISOLATION.md](PER_BOT_ISOLATION.md) analyses the options for closing that gap and the
recommended phased plan.

## Build and install

Build both APKs:

```powershell
.\gradlew :app:assembleDebug :bot-runtime:assembleDebug
```

Install the runtime companion and the scheduler app with the same signing key:

```powershell
adb install -r bot-hosting-runtime/bot-runtime/build/outputs/apk/debug/bot-runtime-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Release builds use the same `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and
`RELEASE_KEY_PASSWORD` settings for both APKs. Install/update both together. The scheduler reports a
clear start error if the companion is missing or signed with a different key.

## Script APIs

```python
import os
import sqlite3
import bot_runtime

db = sqlite3.connect(os.path.join(os.environ["BOT_DATA_DIR"], "state.sqlite3"))
db.execute("CREATE TABLE IF NOT EXISTS state (value TEXT)")
db.commit()
db.close()

response = bot_runtime.http_request(
    "POST",
    "https://example.com/api",
    headers={"Content-Type": "application/json"},
    body='{"ok": true}',
)
print(response["status"], response["body"])
```

`bot_runtime.should_stop()` remains the cooperative stop signal. Normal `print()` and logging output
continues to appear in the app's bot log.
