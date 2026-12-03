# Usage Analytics

Release builds of Mobilerun Portal send usage and crash events to Mobilerun's PostHog project (EU). Builds without a PostHog key — debug builds, forks, and builds from source — send nothing.

Analytics are on by default. Turn them off in **Settings → Usage analytics**, or over ADB:

```bash
adb shell content insert --uri content://com.mobilerun.portal/telemetry --bind enabled:b:false
adb shell content query --uri content://com.mobilerun.portal/telemetry
```

Turning analytics off drops any queued events. The query returns `enabled`, `compiledIn`, `internal`, and `installId`.

## Identity

- Events use a random per-install ID (`mrp-install-<uuid>`). Reinstalling Portal creates a new one.
- When Portal is signed in to Mobilerun Cloud, events also carry the Portal device ID and the account's user and organization IDs, so they can be joined with cloud usage.
- No person profiles are created, and GeoIP lookup is disabled.

## Events

All event names start with `mobilerun_portal_`.

| Event | When |
| --- | --- |
| `app_started` | Process start. Includes `start_kind` (`first_seen`, `updated`, `normal`), the previous version, whether the in-app updater installed this version, and the previous exit reason (Android 11+). |
| `heartbeat` | At most once a day. Settings state: accessibility, local servers, cloud connection, keep awake, device audio, SMS switches, location sharing, stream session limit, auto-accept switches, notification permission. |
| `accessibility_connected` | The accessibility service connects. |
| `local_server_started` | The local HTTP or WebSocket server starts, or fails to bind. |
| `cloud_connect_requested` | A cloud connection is started (user, reconnect after restart, or service restart). |
| `cloud_connected` | The cloud WebSocket opens. |
| `cloud_stopped` | The cloud connection stops for good, with a reason such as `user_disconnect`, `unauthorized`, `payment_required`, or `retry_budget_exhausted`. |
| `sign_in_started`, `sign_in_finished` | Device-code sign-in, with its outcome. |
| `signed_out` | Sign-out from the app or a settings reset. |
| `stream_connected` | A screen stream connects: primary or secondary session, concurrent sessions, device audio. |
| `stream_rejected` | A stream is refused because the session limit is reached. |
| `$exception` | An uncaught crash, sent on the next start. |

Every event also carries the app version, Android version, device manufacturer and model, and whether it runs on an emulator. Cloud events and the heartbeat include the cloud URL without its query or credentials.

## Not sent

- Screen content, accessibility trees, screenshots, or stream media.
- SMS or notification text, phone numbers, contacts, or location.
- API keys, session tokens, or passwords. Error messages are scrubbed of tokens, keys, and URL credentials before they leave the device.

Events are batched, rate-limited (300 events and 50 errors an hour), and dropped after a few failed sends.
