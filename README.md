# Daily Group Messenger (Android)

Standalone Kotlin + Jetpack Compose (Material 3) + TDLib Android app that sends a configured message once per day to multiple Telegram groups across multiple accounts, with independent randomized send times inside your daily window.

## Features
- **Multi-account TDLib** with in-app Phone / OTP / 2FA login. Every account has its own session directory and its own database key, which is wrapped by the Android Keystore (`db.key.enc`).
- **Per-account overrides**: API ID/Hash, timeframe (`HH:MM`, `24:00` = end of day, overnight windows such as `22:00`-`02:00` supported), message, groups and group-order shuffling.
- **Reliable background execution**: `AlarmManager.setExactAndAllowWhileIdle()` (alarm-clock fallback when the exact-alarm permission is missing) + short-lived `SendWorkerService` foreground runner + `BootReceiver` (reboot, time/zone change, app update, exact-alarm permission change).
- **Delivery tracking**: a day counts as sent when Telegram confirms at least one message (`UpdateMessageSendSucceeded`) or when messages were handed to Telegram but not confirmed before the timeout ("unconfirmed"). Unconfirmed runs are not retried, to avoid duplicate posts, so a missed send is possible in that case. A run where nothing was delivered or handed over is retried up to 3 times, 15 minutes apart.
- **Safe session handling**: re-login and account deletion log the session out of Telegram; one lock per account prevents two TDLib clients on the same directory.
- **Master Pause/Resume**, `{date}` / `{day}` message template variables, redacted JSON config export / import (login state is never imported), delete confirmation, and filterable monospace logs.
- **Isolated Python bot runner**: imported scripts run in a separate, permission-minimal companion APK. See [the runtime setup and script API](docs/ISOLATED_PYTHON_RUNTIME.md).
- The companion source and standalone build live in [TG-bot-hosting](https://github.com/infinity6901/TG-bot-hosting), included here as the `bot-hosting-runtime` Git submodule.

## Notes
- Sending the same text to many groups from user accounts can trigger Telegram's spam limits. Keep group counts modest and delays non-zero.
- `com.github.tdlibx:td` is a third-party prebuilt native library served by JitPack (restricted to that group in `settings.gradle.kts`). Consider building TDLib yourself and adding Gradle dependency verification before distributing builds.
- Config export redacts API hashes; the Telegram sessions themselves are never exported.

## CI, Emulator QA, Signing & Releases (`.github/workflows/qa-build-test.yml`)
Add these repository secrets in GitHub (**Settings -> Secrets and variables -> Actions**) for signed release APKs and GitHub Releases:
- `SIGNING_KEY` (or `SIGN_KEY`): base64-encoded `.keystore`/`.jks` file (`base64 -w0 release.keystore`)
- `ALIAS`: keystore key alias
- `KEY_PASSWORD`: key password
- `KEY_STORE_PASSWORD`: keystore password

Without these secrets the release APK is signed with the debug key and is named `...-DEBUGKEY-...`; it cannot be updated over a properly signed release (and vice versa), so never distribute it. `versionCode` follows `GITHUB_RUN_NUMBER`.

The workflow (Gradle wrapper is validated and used) runs Gate 1 (compile, manifest validation, unit tests, lint, debug APK verify), the signed R8 release APK build, Stage 2 Android 14 emulator checks (install, cold launch, background/rotate/lock cycles, process restart, **TDLib native smoke check**, app crash/ANR scan, screenshot + logcat), QA report generation, and optional GitHub Release publishing (`workflow_dispatch` -> `publish_release=true`, release APK only).

## Multiple Bots (fully configurable, separate env per bot)

Non-secret defaults can be supplied through the `DAILY_BOT_*` Gradle build environment. Enter the Bot API token in the Schedule tab after installing the app; the token is stored in the device config, encrypted at rest with an Android Keystore key, and is not compiled into the APK. (Exports redact tokens and API hashes. If the Keystore key is lost, for example after a factory reset restore, the encrypted config cannot be read and you re-enter your settings.):

| Env var | Meaning | Default (env unset) |
|---|---|---|
| `DAILY_BOT_PAUSED` | Master pause switch for this bot | `false` |
| `DAILY_BOT_ENABLED` | Master enable switch for this bot | `true` |
| `DAILY_BOT_API_ID` | Telegram API ID | `0` |
| `DAILY_BOT_API_HASH` | Telegram API hash | `` |
| `DAILY_BOT_WINDOW_START` | Daily send window start (`HH:MM`, `24:00`) | `09:00` |
| `DAILY_BOT_WINDOW_END` | Daily send window end (`HH:MM`, `24:00`) | `21:00` |
| `DAILY_BOT_MESSAGE` | Message template (`{date}`, `{day}`) | `` |
| `DAILY_BOT_GROUPS` | Comma-separated chat IDs / group IDs to send to | `` |
| `DAILY_BOT_SHUFFLE_GROUPS` | Randomize group send order | `false` |
| `DAILY_BOT_MIN_DELAY_BETWEEN_GROUPS_SEC` | Min delay between group sends | `3` |
| `DAILY_BOT_MAX_DELAY_BETWEEN_GROUPS_SEC` | Max delay between group sends | `8` |

A fresh install (no saved `messenger_config.json`) uses non-secret defaults from the current build environment. Enter the Bot API token in the Schedule tab and save; existing saved configs keep working unchanged.

For a scheduled Bot API sender, install the app, enter the bot token in the Schedule tab, configure the message and groups, then save. You can still use build-time environment variables for non-secret defaults, for example:

```bash
DAILY_BOT_GROUPS="111222333,444555666" \
DAILY_BOT_MESSAGE="Daily motivation {date}" \
DAILY_BOT_WINDOW_START="08:00" \
DAILY_BOT_WINDOW_END="20:00" \
./gradlew :app:assembleDebug
```

or via CI:

```yaml
env:
  DAILY_BOT_MESSAGE: "Daily motivation {date}"
  DAILY_BOT_GROUPS: "111222333"
```

Multiple bots can also run side-by-side on one device through the built-in multi-account flow (each account = one independent bot with its own credentials, session, message, groups and schedule via per-account overrides).

