# Todoist (Light Phone III tool)

A barebones Todoist tool for the Light Phone III. It does two things:

1. **Add a task** using Todoist's natural-language quick-add ("Buy milk tomorrow 5pm").
2. **Upcoming view** — a forward-looking, date-grouped list of what's due, with
   overdue tasks surfaced first. This is the tool's home screen.

## What "reminders" means here (important limitation)

The Light SDK currently has **no API to post a timed notification or alert**
(`NotificationManager`/`AlarmManager` require `getSystemService()` + `android.app.*`,
which the build plugin blocks; there is no LightOS "post notification" service
method, and push is unfinished). So this tool cannot buzz you at a task's due
time.

Instead, the **Upcoming view is the reminder surface**: open the tool and you
see everything scheduled, grouped by day. When the SDK later exposes notification
support (`POST_NOTIFICATIONS` is already an allow-listed permission, just unused),
a periodic `LightWork` job could push due tasks to the notification shade.

## How it works

- **Networking** — the bundled Ktor + OkHttp stack (see `TodoistApi.kt`), the same
  pattern as the `weather` example. Auth is `Authorization: Bearer <token>`.
- **Persistence** — the API token and a JSON cache of the last Upcoming fetch are
  stored in the SDK's `DataStore<Preferences>` (`TodoistPreferences.kt`), so the
  list renders offline.
- **Grouping** — `TodoistUpcoming.kt` is pure, Android-free logic (unit-tested in
  `src/test/`) that buckets tasks into Overdue + per-day sections.

### Todoist API notes (verified live)

Todoist's `/rest/v2` API is deprecated (HTTP 410); this tool targets the unified
**`https://api.todoist.com/api/v1`**:

- **Upcoming**: `GET /tasks/filter?query=overdue | 30 days`. The `filter`/`query`
  param is **ignored** on the plain `/tasks` list endpoint — the dedicated
  `/tasks/filter` endpoint is required. Responses are paginated
  (`{ results, next_cursor }`); the client follows the cursor.
- **Add**: `POST /tasks/quick` with `{ "text": "..." }` — natural-language parsing.
- **`due.date`** is `yyyy-MM-dd` (all-day) or `yyyy-MM-ddTHH:mm:ss[Z|±offset]`
  (timed). There is no separate `datetime` field. Zoned values are converted to
  the device zone for display.

## Setup

1. Get a Todoist API token: Todoist → Settings → Integrations → Developer.
2. Build/install (see the repo README for the LightOS emulator and GitHub Packages
   token needed to resolve SDK artifacts):

   ```bash
   ./gradlew :tool:installDebug
   adb shell am start -n com.thelightphone.todoist/com.thelightphone.sdk.LightActivity
   ```

3. On first launch, paste your token. It persists across restarts.

For running on real hardware, set `serverPackage = "com.lightos"` in
[`lighttool.toml`](lighttool.toml).

## Tests

```bash
./gradlew :tool:testDebugUnitTest
```

Covers JSON deserialization of the v1 task shape and the Upcoming grouping/ordering
logic (overdue-first, per-day buckets, all-day-before-timed sort, timezone
conversion, no-date exclusion).
