# Tasks (Light Phone III tool)

A minimal Todoist client for the Light Phone III. Tool id `com.zachmueller.tasks`.

## Scope (v1)

1. **Upcoming view** (home screen): overdue tasks first, then everything due in the next
   30 days, grouped by day ("Today", "Tomorrow", "Fri, Jul 10", …). Within a day, all-day
   tasks come before timed ones, timed ones sort by time. Tasks without a due date aren't
   shown.
2. **Add a task** with Todoist's natural-language quick add ("Buy milk tomorrow 5pm"),
   from the **+** in the bottom bar.

Out of scope for v1: completing/editing tasks, projects, labels, tasks without a due date.

## Next: due-time reminders

The July prototype treated the Upcoming view as the only "reminder" because the SDK had
no way to alert at a time. That has changed: the SDK now has `lightContext.notifications`
and an `alerts` capability (see [`sdk/client/README.md`](../sdk/client/README.md#notifications)).
Plan for v2:

- Add `capabilities = ["alerts"]` to `lighttool.toml`.
- After each successful fetch, `schedule` an alert per timed task due in the future
  (id = Todoist task id), and `cancel` alerts for tasks that disappeared.
- Handle `onAlert` in `ToolEntryPoint`; the user dismisses it from the tool.
- Open questions: refreshing while the tool is closed (`LightWork` background job?), and
  whether all-day tasks get a morning alert.

## How it works

| File | Role |
| --- | --- |
| `HomeScreen.kt` | Compose UI. Opens text entry with `editText` (the phone's keyboard app) when the view model asks. |
| `TasksViewModel.kt` | State machine: token prompt → loading → Upcoming; cache-first, refresh on show; error modals. |
| `TodoistApi.kt` | Ktor + OkHttp client for Todoist's `api/v1` (bundled by `:sdk:client`). |
| `TodoistModels.kt` | The few task fields the tool uses; unknown fields are ignored. |
| `TodoistUpcoming.kt` | Pure, Android-free grouping/sorting logic (unit-tested). |
| `TodoistPreferences.kt` | DataStore keys: the API token and a JSON cache of the last fetch (so the list renders offline). |

Behavior worth knowing:

- **Token**: entered once on first launch (password field). A 401/403 clears it and re-prompts.
- **Failed add**: on a network error the typed text is kept and the editor reopens with it
  after the error is dismissed, so nothing has to be retyped.
- **Refresh**: on every return to the screen (not when coming back from the editor).
  The title shows "Upcoming…" while a refresh is running.

### Todoist API notes (verified July 2026)

`/rest/v2` is deprecated (HTTP 410); the tool targets `https://api.todoist.com/api/v1`:

- **Upcoming**: `GET /tasks/filter?query=overdue | 30 days`. The `query` param is ignored on
  plain `/tasks`, so the dedicated `/tasks/filter` endpoint is required. Responses are
  paginated (`{ results, next_cursor }`); the client follows the cursor.
- **Add**: `POST /tasks/quick` with `{ "text": "..." }` (natural-language parsing).
- **`due.date`** is `yyyy-MM-dd` (all-day) or `yyyy-MM-ddTHH:mm:ss[Z|±offset]` (timed);
  there is no separate `datetime` field. Zoned values are converted to the device zone.

## Setup

1. Get a Todoist API token: Todoist → Settings → Integrations → Developer.
2. Install on the phone. On LightOS 592 the working path is the Tool Manager's
   `uploadTool` task (see [`docs/sideloading`](../docs/sideloading/README.md)), then launch
   with adb, because sideloaded tools don't show up in the LightOS tool list:

   ```bash
   adb shell am start -n com.zachmueller.tasks/com.thelightphone.sdk.LightActivity
   ```

3. On first launch, enter the token. It persists across restarts.

## Tests

```bash
./gradlew :tool:testDebugUnitTest
```

Covers JSON decoding of the v1 task shape and the Upcoming grouping (overdue first,
per-day buckets, all-day before timed, timezone conversion, undated tasks excluded).

## History

Ported from the `feat/todoist-tool` branch (July 2026, SDK of 2026-07-06) to SDK 0.4.2:
moved to `com.zachmueller.tasks`, and replaced the embedded `LightTextInputEditor` screens
with `editText`.
