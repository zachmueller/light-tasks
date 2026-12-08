# Tasks (Light Phone III tool)

A minimal Todoist client for the Light Phone III. Tool id `com.zachmueller.tasks`.

## Scope (v1)

1. **Today / Upcoming** (home screen): Tasks opens on **Today** by default (REMINDERS, NOT
   SYNCED, overdue and today's tasks; see Today view). Tap the title to switch to **Upcoming**:
   overdue tasks first, then everything due in the next
   30 days, grouped by day ("Today", "Tomorrow", "Fri, Jul 10", …). Within a day, all-day
   tasks come before timed ones, timed ones sort by time. A timed row reads `5:00pm: Title`
   (compact lowercase time, then a colon); the detail screen and add form keep "5:00 PM".
   Tasks without a due date aren't shown, and neither are tasks assigned to someone else
   (see Tasks assigned to others).
2. **Add a task** from the **+** in the bottom bar: type the title, then pick project/section,
   due date (time, repeat), priority, assignee, labels and description on a form. Todoist still reads
   the title with quick add ("Buy milk tomorrow 5pm"); picks win. Works offline (see below).
3. **Task detail**: tap a task to see its description (right under the title), due date (and
   repeat pattern), priority, project, labels and comments, with **Reschedule** (calendar) and **Complete** (LightOS's triangle confirm icon)
   in the bottom bar (no Complete for a `* ` task, see below), and a **pencil** (top right) to edit
   everything the add form sets (see Editing tasks). Works offline (comments as of the task's last visit).
4. **Projects** from the folder on the right of the bottom bar: every active project, then all
   of a project's tasks, dated or not, grouped by section (see below).

Undated tasks don't show on Upcoming; they're in their project (Projects).

## Today view (built 2026-12-09)

Goal: open on what needs doing today, with the 30-day Upcoming list a tap away.

### Behavior

- **Two views of one list**: **Today** shows the REMINDERS pins (whatever their tasks' dates),
  NOT SYNCED adds, and the Overdue and Today sections. **Upcoming** is that plus every day up to
  30 days ahead (as before). Rows, marks and everything else behave the same in both.
- **Tap the title** ("Today" / "Upcoming") to switch. The title keeps its status:
  "Today (offline)", "Today · 2 to sync", "Today…".
- **Setting "Default view"** (Today, the default / Upcoming): the view Tasks opens on.
  Changing it switches the list straight away.
- **Each time you open Tasks** it shows the default view again, whichever one you left it on:
  after another tool, the home button or the screen going off. Going into a task, the add form,
  Projects or Settings and coming back keeps the view you picked, and so does coming back
  from the keyboard or a permission page.
- Empty Today: "Nothing due today. Tap Today to see what's coming up."

### How it's built

- `HomeView` and `tasksInView()` in `TodoistUpcoming.kt` (pure, unit-tested in HomeViewTest):
  Today keeps tasks due on or before today in the phone's zone. The REMINDERS and NOT SYNCED
  sections are built apart, so they're never filtered.
- `TasksUiState.view`; `TasksViewModel.toggleView()`. The stored setting
  (`setting_home_view` in `ReminderStore`) is read before the first render, so the other view
  never flashes up.
- "Opening Tasks again" is `TasksOnScreen.reopened` (an `OpenTracker`): Tasks coming back
  on screen after `onAppPause`. LightOS's keyboard is a separate full-screen app, so typing would
  count too: every `editText` and permission launch calls `TasksOnScreen.steppingOut()` first,
  and the next return doesn't count. Call it before any new `editText`.

## Tasks assigned to others (built 2026-12-07)

Goal: like Todoist's own Upcoming, show only the tasks that are the user's (the account whose
API token the tool was set up with).

- **Upcoming hides a task explicitly assigned to someone else**: the Overdue and day sections
  and the pinned REMINDERS section alike. Unassigned tasks (shared projects included) still show.
- **Everywhere else is unchanged**: project lists, Details, Edit task and reminder alerts still
  show and fire for every task.
- **Pins are hidden, not dropped**: a pinned task reassigned to someone else leaves REMINDERS,
  and comes back if it's reassigned to the user (until snoozed, dismissed or completed).
- **Reassigning in Edit task** takes the task off Upcoming as soon as it's saved (offline too).
- **Always on**, with no setting and no "N hidden" note, as in Todoist.
- **Who "the user" is** comes from the `user` in the cached `/sync` lookups. Until those have
  been fetched once, nothing is hidden.
- **How it's built**: `isAssignedToOthers` / `pinsShownInUpcoming` in `TodoistUpcoming.kt`
  (unit-tested in AssignedToOthersTest), applied in `TasksViewModel.render()` after queued
  edits, so the fetch, the cache and the background sync are all unchanged.

## Editing tasks (built 2026-12-07)

Goal: move tasks around and change their details from the phone, with the same pickers as adding.

### Behavior

- **Where**: a **pencil** at the top right of every task's detail screen (from Upcoming, REMINDERS
  or a project). Not on a completion waiting to sync (that has only UNDO).
- **Edit task** form: the New task form's rows, filled in with the task's values: **Title**,
  **Project** (and section), **Due** (date, time, repeat), **Priority**, **Assignee** (shared
  projects only), **Labels**, **Description**. The pickers are the add form's. Project has no
  "Not set" (a task is always in a project) and Priority none either (P1–P4).
- **Title** is saved as typed. Unlike adding, nothing in it is read as a date, #project or
  @label (Todoist's update doesn't parse). Removing a leading `* ` makes the task completable again.
- **SAVE** returns to the task's details, showing the new values at once. Only what changed is
  sent. SAVE with nothing changed just closes.
- **Back** (the top bar's arrow) with unsaved changes asks **Discard changes?** (**Discard** /
  **Keep editing**). With no changes it just closes; in a picker it closes the picker.
  - Known limit: Android's *system* back (a gesture, or `adb shell input keyevent 4`) skips this
    and closes the form, unsaved changes and all. SDK 0.4.2 pops the screen without asking the
    view model, and tools can't use Compose's `BackHandler` (a blocked import). The same was
    already true of the New task form's pickers and the detail screen's calendar.
- **Repeating tasks** keep their own pattern: the Repeat picker lists it first (e.g. "every other
  tue", selected), then the presets.
  - With the pattern kept, a new date or time moves only this occurrence, exactly as Reschedule
    does. The pattern itself (including any time in it, "every mon at 5pm") is unchanged.
  - Picking a preset replaces the pattern, starting on the picked date.
  - **Never** ends the repeat and keeps the date. CLEAR on Due removes the date (and the repeat).
- **Times** are shown and picked in the phone's timezone. A task with a fixed timezone keeps
  it; others get a floating time (the same clock time anywhere, Todoist's default).
- **Reminders**: changing the due date of a pinned task drops its pin, as Reschedule does. Other
  edits keep it.
- **Offline**: queued like everything else. The task shows edited straight away (Upcoming, Projects,
  its details), and the title counts it under "· N to sync". A task moved to another project
  leaves the project it was listed in. An edit Todoist refuses is dropped, and the task shows as
  Todoist has it on the next fetch.
- **Priority** is on the New task form too: "Not set" first (the title, e.g. "p1", or P4
  decides), then P1–P4. A pick wins over the title.
- The detail screen now shows the section after the project ("Personal / Health") and, for an
  assigned task, its **Assignee**.

### How it's built

- `EditTask.kt` (pure, unit-tested): `editDraftOf()` fills the form from the task;
  `taskEditOf()` works out a `TaskEdit` of only the changed fields; `withEdit()` shows it;
  `editCommands()` builds the Sync commands.
- **Sent as one Sync request**, oldest first like the rest of the queue: a `label_add` per new label
  (a refusal is ignored: the label most likely exists already), then `item_move` (`section_id`,
  else `project_id`), then one `item_update` (`content`, `description`, `priority`, `labels`,
  `responsible_uid`, `due`). Each command's uuid comes from the queued action's id and the step, so a
  resend after a lost response is skipped by Todoist.
- **Due**: a kept repeat sends the same `due` object as Reschedule (the date plus the existing
  `string`). A preset repeat, or ending a repeat, sends only an English `string` for Todoist to read
  ("every tue at 17:00 starting on Dec 8 2026", "Dec 8 2026"), so the old pattern can't survive.
  Otherwise the exact `date`. No date sends `due: null`.
- `PendingAction.Edit` holds the `TaskEdit` and the task snapshot. `withPendingChanges()` (was
  `withPendingReschedules`) applies queued reschedules and edits in order.
- `TodoistTask` now reads `responsible_uid` (the assignee). Detail results come back as a
  `TaskDetailOutcome` carrying the task as the screen left it, so a later Reschedule or Complete
  works on the edited task.
- **UI**: `EditTaskScreen` shares `AddTaskScreen.kt`'s form and `AddTaskViewModel` (given the
  starting draft), plus `PriorityPicker` in `AddTaskPickers.kt` and `LightIcons.PENCIL`.

## Uncompletable tasks (built 2026-12-07)

Goal: honour Todoist's rule that a task whose title starts with `* ` can't be completed.

### Behavior

- **Rule**: the title starts with exactly `* ` (asterisk, space). `*bold*`, a leading space or a
  lone `*` don't count. Removing the prefix (in Todoist, or with Edit task) makes it completable again.
- **Titles hide the prefix** wherever a task's title shows: Upcoming (REMINDERS too), project
  lists, the detail screen and reminder alerts. `* Errands` reads "Errands".
- **Markers** at the far left of every task row (Upcoming, REMINDERS, project lists) and in front
  of the detail screen's title: **○** for a task that can be completed, **⊘** for one that can't.
  `⊘ 2:00pm: Weekly review`. NOT SYNCED rows stay as typed, with no marker and the `* ` shown,
  since they aren't tasks yet.
- **No Complete**: the detail screen drops the confirm triangle. Unpinned shows **Reschedule**
  alone (centred). Pinned shows **Snooze / Reschedule / Dismiss**, so the pin still clears. No
  note explains why, as in Todoist.
- **Already queued**: a completion queued before the task got its `* ` elsewhere still sends,
  and its detail keeps UNDO.

### Completing from the list (built 2026-12-07)

- **The ○ is a button**, like Todoist's checkbox: tapping it completes the task without opening
  it. The rest of the row still opens the detail screen. ⊘ isn't a button: it opens the task too.
  Works in Upcoming, REMINDERS and project lists; NOT SYNCED rows have no circle.
- **Undo window**: the row is struck through with a filled **●** at once, but the completion is
  held for **2.5 seconds** before it's sent. Tapping ● takes it back, both in the window and
  later, for as long as the completion is still queued (offline). That is the same as UNDO on
  its detail, which also shows ●.
- **Reminders**: a pinned task keeps its pin through the window, so an undone tap costs nothing.
  The pin goes when the window ends.
- **Closing Tasks in the window**: the background flush job waits out the window, then sends.
- **No flicker**: the row stays struck through with ● until Todoist confirms, then leaves. That's
  true whichever flush sends it: the screen's own, or the background job, which often gets there
  first. The home screen reacts to a completion leaving the queue (not to its own sends), as
  the project view does.
- **On the detail screen too** (added 2026-12-07): the ○ before the title is the same button.
  Tapping it fills it to ●, strikes the title through and lightens it, and shows only UNDO, with
  the same 2.5 s window; the completion is queued at once (so it still goes if Tasks is closed).
  Tapping ● or UNDO in the window takes it back and stays on the task. When the window ends, the
  screen goes back to the list, as a row leaves it. On a task opened already ● (completed from
  its row, not synced yet), ● does what UNDO does: takes it back and goes back to the list. ⊘
  isn't a button here.
- The detail screen's ✓ COMPLETE still sends straight away, with no window (the user's call: the
  quick way when you're sure).

### How it's built

- `TodoistText.kt` (pure, unit-tested): `isCompletable()`, `completionMark()` and `taskTitle()`
  (prefix removed, then `readableText()`). Every place a task title shows uses `taskTitle()`.
- `TaskDetailScreen.kt`: `detailActions()` (pure, unit-tested) decides the bottom bar from
  pending / pinned / completable, and the composable maps each action to its button.
- `TaskListRow.kt`: the row layout shared by Upcoming and projects, with the mark as its own
  click target (its padding widens the target). `markTap()` (pure) says what a tap on the mark
  does, sent as `TaskDetailResult.CompletedFromList` / `UndoComplete` to the home screen's view
  model, like a detail result.
- The detail heading's ○: `detailMarkTap()` (pure, unit-tested) adds where the tap happened
  (in this screen's window, or a completion queued before it opened). `TaskDetailViewModel.tapMark()`
  runs the window and closes the screen when it ends; the screen hands its result to `onMarkTap`
  (the home screen's view model, through the project list's own handler there) at once, without
  closing, so the hold, pin and background flush are exactly a row's.
- `PendingAction.Complete.holdUntilMillis` (null for COMPLETE and for queues from older builds):
  `flushPendingActions()` skips actions held at `now`, so no flush (screen, background, periodic)
  sends early. The view model refreshes when the window ends, and `flush-queue` delays by
  `holdEndsAt()`.

## Rescheduling (built 2026-12-07)

Goal: Todoist's Reschedule on the phone, mainly for a reminder that fires at a bad moment.

### Behavior

- **Where**: a **calendar** icon on every task's detail screen. A task pinned by a reminder shows
  **Snooze / Reschedule / Dismiss / Complete** (alarm / calendar / × / confirm triangle). Other tasks show
  **Reschedule / Complete** (calendar on the left, confirm triangle on the right; it replaces the old
  COMPLETE text). A completion waiting to sync still shows only UNDO.
- **Picker**: the add form's calendar, titled "Reschedule", opened on the task's month with its
  current day selected. Today / Tomorrow / Next week sit above the month grid. One tap on a day
  reschedules and closes the task. **NO DATE** in the bottom bar clears the date (not shown for a
  task with no date). Back returns to the task.
- **Time of day is kept**, as in Todoist: a 5:00 PM task moved to Friday is due Friday at 5:00 PM.
  All-day stays all-day; a task with no date gets an all-day date.
- **Recurring tasks**: only this occurrence moves, and the task keeps repeating. NO DATE removes
  the date and so the repeat, as in Todoist.
- **Reminders**: rescheduling a pinned task drops its pin. Once Todoist has the new date,
  *relative* reminders follow it on the next sync and fire again at the new time. *Absolute*
  reminders keep their own time (Todoist doesn't move them either).
- **Offline**: queued like a completion. The task shows at its new date straight away (in Upcoming
  and Projects), and the title counts it under "· N to sync". A reschedule Todoist refuses (e.g.
  the task was deleted) is dropped, and the task shows where Todoist has it on the next fetch.

### How it's built

- `Reschedule.kt` (pure, unit-tested): `rescheduledDue()` moves the due date and keeps the time,
  repeat phrase, timezone and language. A fixed-timezone time (`…Z`) keeps its local time in
  the task's `due.timezone`, so 5:00 PM stays 5:00 PM across a daylight-saving change.
  `withPendingReschedules()` shows queued reschedules ahead of the sync.
- **Sent as a Sync `item_update`**, not the REST update: `due` carries the new `date` plus, for
  a recurring task, its existing `string` (and `is_recurring`, `timezone`, `lang`). REST
  `due_date` would replace the repeat. This is what Doist's own `reschedule-tasks` tool does
  (github.com/Doist/todoist-ai). A one-off's phrase is left out, or Todoist would re-read
  "tomorrow" instead of taking the date.
- The queued action's id is the command's `uuid`. Todoist won't apply a uuid it has already
  applied, so a retry after a lost response can't move the task twice.
- `PendingAction.Reschedule` stores the new due worked out on the phone, plus the task snapshot.
  A per-command error in `sync_status` is sorted by its `http_code` like any other response (429
  and 5xx retried, other 4xx refused).
- **Calendar icon** (`CalendarIcon.kt`): a Compose vector, since LightIcons has none, drawn like
  the folder icon.

## Links and comments (built 2026-12-07)

Goal: tasks often carry links (`[text](url)`) and attachments that can't be opened on the
phone, so show them as readable text instead of raw markdown.

### Behavior

- **Links, everywhere a title or description shows** (Upcoming, Projects, NOT SYNCED, the
  detail screen, reminder alerts): a markdown link shows as its text with **↗** touching it,
  no space: `Read [the spec](https://…) first` → `Read the spec↗ first`. Image links
  (`![alt](url)`) read the same; an empty `[](url)` shows the url. Not tappable.
- **Bare URLs** (`https://…` not in a markdown link) are left exactly as typed. Other markdown
  is shown styled (see Markdown formatting).
- **Comments, detail screen only**: a COMMENTS section under the description lists each
  comment, oldest first: when it was posted ("Yesterday, 4:05 PM"), its text (links cleaned as
  above) and, if it has one, its attachment's file name as "Attached: Receipt.pdf". A link
  attachment shows its title, else its url. Attachments can't be opened from the phone.
- Comments are saved each time a task's detail screen loads them (only then: nothing is
  fetched ahead of time). Opening a task shows the saved copy at once, then fetches afresh; if
  the fetch fails the saved copy stays, with no message. Nothing shows while loading or when
  there are none. Only a task whose details were never loaded online shows a message:
  offline "Comments can't load offline.", a Todoist error "Couldn't load comments." (a
  rejected token isn't re-prompted from here).

### How it's built

- `TodoistText.kt` (pure, unit-tested): `readableText()` (one regex; urls may hold one level of
  balanced parentheses, or be `<…>`-wrapped) and `commentViews()` for the detail screen.
- The arrow is a plain text character rather than a drawn inline icon: an inline icon needs an
  extra layout slot per link, the arrow costs nothing.
- `GET /comments?task_id=…&limit=200`, paginated. Todoist puts attachments on comments
  (`file_attachment.file_name`), never on the task. The task's `note_count` can't be used to
  skip the call: Todoist documents it as deprecated and always 0.
- Cache: `comments_json` in DataStore, task id → its comments (an empty list is kept too, so an
  offline revisit shows nothing rather than a message). The 200 most recently opened tasks are
  kept; older ones drop.

## Markdown formatting (built 2026-12-09)

Goal: Todoist stores titles, descriptions and comments as markdown; show it the way Todoist
does instead of with its syntax.

### Behavior

- **Styled** wherever Tasks draws the text itself: Upcoming and REMINDERS rows, project rows,
  NOT SYNCED rows, the detail screen's title, description and comments, and a queued add's screen.
  - `**bold**` / `__bold__` → bold, `*italic*` / `_italic_` → italic, `***both***` → both,
    `~~struck~~` → struck through, `` `code` `` → monospace. They nest (`**very _much_**`).
  - Markers need text right inside them, as in Todoist: `5 * 3 * 2`, `** x **` and
    `snake_case_name` stay as typed. Emphasis never spans lines. `\*` is a literal `*`.
  - Descriptions and comments (not titles) also read lines: `# Heading` → bold line,
    `- item` / `* item` / `+ item` → `• item` (indent kept), `> quote` → italic line, and code
    fences (```` ``` ````) are dropped, with the lines between them shown in monospace.
    Numbered lists are left as typed.
- **Plain text** (the syntax dropped, nothing styled) where only a plain string fits: reminder
  and snooze alerts, and the Title / Description rows of the New task and Edit task forms.
- **Editing** still shows and saves the raw markdown: the title and description editors open
  with the text as Todoist has it.
- Links read as before (text + ↗), and their text can be styled too (`**[spec](…)**`).

### How it's built

- `styledText()` / `plainText()` in `TodoistText.kt` (pure, unit-tested in MarkdownTest): one
  regex for inline emphasis, applied recursively, plus a line pass for `blocks`. The result is
  the text without markers and a list of `StyledSpan`s.
- `MarkdownText.kt`: `LightText` takes only a `String`, so styled text is drawn with Compose's
  `BasicText` and an `AnnotatedString`, using the same theme typography (scaled to the screen as
  `LightText` scales it) and colours. Text with no styles still goes through `LightText`.
- The `* ` uncompletable prefix is removed before parsing, so it's never read as a bullet or
  italics.

## Browsing projects (built 2026-12-07)

Goal: see every task, including undated ones that never show on Upcoming. Look-only: there's
no adding from here.

### Behavior

- The **folder** (bottom bar, right; next to settings and +) opens **Projects**: Inbox first,
  then projects in Todoist's order with sub-projects indented, from the cached `/sync` lookups
  (so the list works offline; empty until a first sync).
- Tapping a project lists **all its active tasks**: tasks in no section first (no heading), then
  each section in order under a **larger heading with a rule** under it. Empty sections are
  left out. Within each, Todoist's manual order, with sub-tasks indented under their parent.
- Dated tasks get a short date in front: "Yesterday", "Today", "Tomorrow", "Fri 12/11", or
  "1/4/27" outside this year. Undated tasks show just the title.
- Tapping a task opens the usual **detail screen**, with **COMPLETE** (and SNOOZE/DISMISS if
  it's pinned). A completed task is struck through until it syncs (**UNDO** on its detail), then
  leaves the list; a recurring one comes back with its next date.
- The title is the project name, "Name…" while fetching, "Name (offline)" when the fetch failed.
  Offline, a project shows whatever it last fetched; one never opened says it can't load offline.

### How it's built

- `GET /tasks?project_id=…&limit=200` (paginated) each time the project screen opens or is
  returned to, and after a completion from the queue has been sent. Each project's last fetch is
  cached in DataStore (`project_tasks_json`, project id → tasks).
- `TodoistTask` now also reads `section_id`, `parent_id` and `child_order`.
- **Grouping** (`ProjectTasks.kt`, pure, unit-tested): a task whose section isn't in the lookups
  (archived, or no sync yet) goes with the unsectioned ones; a sub-task whose parent isn't in the
  same group shows at the top level. Indents stop at three levels.
- **UI** (`ProjectsScreen.kt`): `ProjectsScreen` and `ProjectTasksScreen` (+ `ProjectTasksViewModel`).
  The detail screen's result goes to the home screen's `TasksViewModel.onDetailResult`, so the
  queue, pins and the Upcoming list behave exactly as when a task is opened from Upcoming. The
  project view watches the queue for strike-throughs and for sent completions.
- **Folder icon** (`FolderIcon.kt`): `LightIcons` has no folder, so it's a Compose vector outline
  drawn on the + icon's canvas and line weight, in the theme's content colour
  (`LightBarButton.Icon` doesn't tint).

## Adding tasks (built 2026-12-07)

Goal: set a task's metadata with selectors, since the phone can't show what Todoist will
parse out of the typed text.

### Behavior

- **+** opens the keyboard for the title (**NEXT**), then the **New task** form. Backing out
  of the keyboard with nothing typed cancels. **ADD** queues the task (as before, it shows
  under NOT SYNCED until Todoist has it).
- Form rows (tap to change): **Title**, **Project**, **Due**, **Assignee** (only for a shared
  project picked on the form), **Labels**, **Description**. Nothing is preset: Project and Due
  start "Not set".
- **The title is still parsed.** It goes through quick add, so "Call mom tomorrow #Family @phone"
  still works. Anything picked on the form wins over what the title said; picked labels are
  *added* to labels written in the title.
- **Project**: Inbox first, then projects in Todoist's order, sub-projects indented. Picking a
  project with sections opens its sections ("No section" first). Changing project drops an
  assignee who isn't in the new one.
- **Due** shows Date / Time / Repeat, with **CLEAR** (no date) and **DONE**. With no date yet,
  tapping Due opens the calendar straight away.
  - **Date**: Today / Tomorrow / Next week (next Monday) above a month calendar
    (Sunday first, ‹ › for months, today underlined, past days dimmed but pickable).
  - **Time**: scrolling hours (1–12) and minutes (00–59) plus AM/PM; **SET**, or **CLEAR** for
    all day. Picking a time with no date means today.
  - **Repeat**: Never / Every day / Every weekday / Every week on <day> / Every month on the
    <nth> / Every year on <date>, all anchored on the picked date.
- **Assignee**: Unassigned, Me, then the project's active members by name.
- **Labels**: a checklist of Todoist's labels, plus **New label…** (typed; a name Todoist
  already has just gets checked). New labels are created in Todoist when the task syncs.
- **Description**: multi-line text.
- A queued add's NOT SYNCED screen lists its picks. If Todoist created the task but refused a
  pick (say, the assignee), the add is marked **Failed** with "Added to Todoist, but…";
  **RETRY** applies the remaining picks, **REMOVE** keeps the task as Todoist has it.

### How it's built

- **Lookups** (`Lookups.kt`, pure): projects, sections, labels, collaborators and the user,
  from one `POST /sync` (`sync_token=*`, `resource_types` projects/sections/labels/collaborators/user)
  run alongside every list refresh, replacing the old `GET /projects`. Cached in DataStore
  (`lookups_json`), so the form works offline from the last fetch; archived/deleted items dropped.
- **Draft and sending** (`NewTask.kt`, pure): `TaskDraft` rides on the queued `PendingAction.Add`.
  `sendAdd` runs, skipping what wasn't picked:
  1. `POST /tasks/quick` with the title;
  2. `POST /labels` for each new label (a refusal is ignored: it most likely exists already);
  3. `POST /tasks/{id}/move` with the section, else the project;
  4. `POST /tasks/{id}` with due, assignee, labels (parsed ∪ picked) and description.
  Progress (`AddProgress`: task id, parsed labels, steps done) is saved after each step, so a send
  cut off halfway resumes and never creates the task twice. Steps 2–4 send their own stable
  `X-Request-Id` (a name-based UUID of the action id and step).
- **Due fields**: a one-off date goes as `due_date`, a timed one as `due_datetime` (UTC). A repeat
  goes as an English `due_string`, laid out as Todoist's help recommends (pattern, then time, then
  start date): "every mon at 17:00 starting on Dec 14 2026", "every 14th …", "every Dec 14 …",
  "every workday …".
- `assignee_id` is sent as a number when the id is numeric (Todoist documents it as an integer).
- **UI**: `AddTaskScreen.kt` (form + `AddTaskViewModel`, whose picker rules are unit-tested) and
  `AddTaskPickers.kt` (pickers drawn over the form; back closes the top one; selection is shown
  inverted).
- Adds queued by an older build (no draft) still send as a plain quick add.

Verified on the phone 2026-12-07 with a real account: the `/sync` lookups load, and adds using
the form's pickers come out in Todoist as picked.

## Working offline (built 2026-12-07)

Goal: adding and completing tasks work without a connection. They're queued on the phone and
sent to Todoist once it's reachable again.

### Behavior

- **Everything goes through the queue**, online or not. Online, it's sent within a second or
  so, so nothing looks different.
- **Adding offline**: the task shows in a **NOT SYNCED** section, as typed, at the top of the
  list (under REMINDERS, if any). Todoist reads the date out of the text only when it syncs.
  After that, the task moves to its day.
  - Tap it to see it, with **REMOVE** to drop it before it syncs.
- **Completing offline**: the task stays where it is, **struck through**, until it syncs.
  Completing a pinned task drops its pin straight away, as before.
  - Tap it to see "Completed, not synced yet", with **UNDO**.
  - A recurring task moves to its next date only after the sync (the phone can't work that out).
- **Title**: "Upcoming (offline)" when Todoist can't be reached. Otherwise "Upcoming · N to
  sync" while something is queued. Network errors no longer show a modal. A rejected token
  still shows one, and the queue is kept and sent once a new token is entered.
- **Refused by Todoist** (a 4xx other than 401/403/408/429):
  - **Adds** stay in NOT SYNCED, labeled **Failed**, with the reason. They offer **RETRY** and
    **REMOVE**, so the typed text is never lost.
  - **Completes** are dropped. A 404 (the task was deleted elsewhere) counts as done.
- **When the queue is sent**, oldest first:
  - on every refresh (opening Tasks, returning to the list; something waiting to send skips
    the 1-minute refresh throttle);
  - when the phone gets a connection back while Tasks is open;
  - from a one-off background job, enqueued whenever something is queued. WorkManager retries it
    with backoff until the queue is through, so it goes even if Tasks is closed;
  - at the start of each periodic background sync.
- A queue send stops at the first network error (the rest would fail the same way) and keeps
  the order.

### How it's built

- `OfflineQueue.kt` (pure, unit-tested): `PendingAction.Add` / `Complete`, failure
  classification, the flush loop, the NOT SYNCED section and struck-through rows, and the title.
- `OfflineSync.kt`: the queue in DataStore (`pending_actions_json`), a lock shared across the
  process (the screen and a background job never send at once), and the `flush-queue` job.
- **No double sends**: each action's id goes to Todoist as `X-Request-Id`. Sending an action and
  removing it from the queue can't be cancelled halfway, so an accepted action is never resent.
  Todoist's REST API documented `X-Request-Id` for dropping duplicates. Whether api/v1 honours it
  on `/tasks/quick` is not yet verified. If not, a response lost on a dropping connection could
  still add a task twice.
- `lighttool.toml` adds `ACCESS_NETWORK_STATE` (a normal permission, granted at install) for
  `LightConnectivity`. Without it the app still works; it only notices it's offline when a
  request fails.
- **Known edge**: REMOVE or UNDO pressed while that very action is being sent can't stop it.

## Reminders (built 2026-12-07)

Goal: Todoist reminders ring the phone and surface their tasks at the top of the list.
The phone has no Todoist app, so this tool is the only way they reach it.

Since 2026-12-09 (LightOS 610) a reminder behaves like a text in Light's Phone tool: the phone
plays its notification sound and **Tasks shows with an asterisk** in the tool list. Nothing
opens. See "Ringing" below.

### Behavior

- **What fires**: only reminders set in Todoist (`GET /api/v1/reminders`), not due times.
  - *Absolute* reminders fire at their own `due`.
  - *Relative* reminders fire `minute_offset` minutes before the task's due time, so they
    only apply to timed tasks. Recomputed each sync, so recurring tasks follow their next
    occurrence.
  - *Location* reminders are ignored.
  - **Automatic reminders**: current Todoist apps don't save the account's automatic reminder
    ("remind me N min before timed tasks", `user.auto_reminder`) as a reminder per task. Todoist
    still sends it, but the API lists nothing (found 2026-12-09: a timed task made in a Todoist
    app had no reminder in `GET /reminders`, in `/reminders?task_id=` or anywhere in a full
    Sync). So every open timed task with **no saved reminder** gets one at due time minus
    `auto_reminder` minutes (`withAutoReminders`, ids `auto-<task id>`). The setting is read on
    each sync and cached. Tasks assigned to someone else get none. A task whose saved reminders
    you removed in Todoist looks the same, so it rings here at the automatic time.
  - Free Todoist plans only allow at-due reminders (`minute_offset` 0); that just works.
- **When it fires**: the phone **rings once** and Tasks gets an asterisk (see Ringing). Tasks
  doesn't open and the screen doesn't wake.
- **REMINDERS section**: pinned to the very top of the list, above Overdue and every day.
  - Each row shows the task's **due time**, not the reminder time.
  - The task also still appears in its usual section below.
  - One row per task, however many of its reminders have fired.
- **Clearing a pin**: only by action. Opening a pinned task shows
  **SNOOZE / RESCHEDULE / DISMISS / COMPLETE**, as alarm / calendar / × / confirm-triangle icons because
  the words don't fit the bar.
  - **Complete** closes the task in Todoist and drops the pin.
  - **Dismiss** drops the pin (phone only; Todoist is unchanged).
  - **Snooze** drops the pin and re-fires (ring + asterisk + pin) later, as late as a reminder
    can be (see Ringing).
  - **Reschedule** moves the task in Todoist and drops the pin (see Rescheduling).
  - A pin also goes when the task is completed or deleted elsewhere (noticed on the next sync).
  - **Repeating tasks** don't close when completed: Todoist moves them to their next date. So
    a pin also goes once Todoist has the task at a different due date or time than when its
    reminder (or snooze) was set: completed for today, or rescheduled, elsewhere. On the phone,
    Reschedule and a due date edit already drop the pin, so this matches.
  - A reminder that newly pins always triggers a fetch (even within the refresh throttle), so
    a task done elsewhere since its reminder fired leaves REMINDERS straight away.
  - Pins from before 2026-12-09 don't know their date, so only completion/deletion clears
    them (or Dismiss).
- **Snooze length**, a setting:
  - **Ask each time** (default): choose 15 min / 1 hour / tomorrow 9:00 AM.
  - **Always 15 minutes**.
  - **Always 1 hour**.
  - Snoozes live on the phone only.
- **Background sync**, a setting: every 15 min / 30 min / **1 hour (default)** / 6 hours.
  - Alerts are scheduled from the last sync, so a reminder added on another device reaches
    the phone within about one interval. The phone may delay a sync.
  - The app also syncs whenever it's opened, as now.
- **Late reminders**: if a sync finds a reminder whose time passed less than **3 hours** ago
  and it hasn't fired here, it rings and pins immediately. Older ones are skipped (the task
  still shows under its day). A reminder that sat due for more than 3 hours (e.g. the phone was
  off) pins silently.

### Ringing (built 2026-12-09)

- **Sound**: one notification from Tasks. It plays the phone's notification sound and follows the
  ring / vibrate / silent mode. With the ringer on it only sounds: the SDK's notification
  channel has vibration off, unlike LightOS's own text channel. In vibrate mode it buzzes
  instead. Tasks no longer does a buzz of its own.
- **Asterisk**: LightOS marks a tool in the tool list while it has a notification up. Opening
  Tasks (any screen) clears it. A reminder that rings while Tasks is open pins and rings but
  leaves no asterisk, because leaving Tasks clears it too.
- **When**: while Tasks is open, it checks every minute and rings on time. While it's closed,
  the **reminder check** job runs every **15 min** (default) / 30 min / 1 hour: it fetches
  Upcoming and reminders (so ones added elsewhere, and new timed tasks, are seen), re-plans,
  then rings what's due. A reminder can be up to that late. Offline, it rings from the last
  fetch. "Sync every" also sends the offline queue.
  - Background jobs can't run more often than every 15 minutes (WorkManager), and the SDK has
    no "run once in N minutes" job, so 1 or 5 minutes would need a job that loops with the CPU
    awake. Not done.
  - On LightOS 610 Doze is off and Tasks is in the "exempted" standby bucket, so the jobs
    run on time.
- **Permission**: `POST_NOTIFICATIONS`. Tasks asks once, the first time the list shows, and only
  if LightOS would grant it (`checkPermission` says Denied, not BlockedByServer). LightOS 610
  shows a DENY / ACCEPT page. Settings → Reminder sound shows the state and asks again. Without
  it, reminders still pin, silently, with no asterisk.
- **Why not SDK alerts**: every SDK alert posts a notification that makes LightOS open the tool,
  wake the screen, and bring it back on each screen-off until dismissed. There is no opt-out,
  and that's not the Phone shape. A "quiet alert" or delayed one-off job in the SDK would let
  reminders ring on time without that.

### Settings screen (new)

Opened from a gear icon in the home screen's bottom bar:
- Default view (Today / Upcoming): see Today view.
- Snooze (ask each time / 15 min / 1 hour)
- Check reminders every (15 min / 30 min / 1 hour): how often the background fetches tasks and
  reminders and rings what's due, so how late a reminder can ring while Tasks is closed.
- Sync every (15 min / 30 min / 1 hour / 6 hours): sending the offline queue, plus the same fetch.
- Reminder sound: On / "Off: tap to allow" / "Not allowed by LightOS".
- Change Todoist token

Settings are stored in the tool's DataStore (LightOS has no settings UI for tools).


### How it's built

- `lighttool.toml`: `POST_NOTIFICATIONS` in `permissions`, and no `alerts` capability (so no exact
  alarms or boot receiver of the SDK's).
- **Schedule ids carry their own data** (`Reminders.kt`): `r|<reminder>|<task>|<fireAt>|<due>` for
  reminders and `s|<task>|<fireAt>|<due>` for snoozes, `<due>` being the task's `due.date` when
  it was scheduled (empty if none). They live in Tasks' own schedule (`reminder_schedule_json`),
  so a due one can be handled without a lookup, after process death or a reboot.
  - The due date has to travel in the id: by the time a reminder is delivered, a background
    sync may already have fetched the task at its next date.
  - Ids without `<due>` (older builds) still parse, with the date unknown. "Already fired"
    is matched without `<due>` (`firedKey`), so a reminder doesn't fire again just because its
    task moved, or because the id format changed.
  - The pin keeps the id's date as `firedDue`. `occurrencePassed()` compares it with the
    task's latest due (as parsed dates, so formatting doesn't matter). Delivery skips a reminder
    whose task was already fetched at another date after it came due (`pinsForFired`).
- **Sync** (`ReminderSync.kt`) runs after every successful list refresh and from the periodic
  `@LightJob("sync-reminders")`. It fetches reminders, computes fire times, adds new ones to the
  schedule and drops stale *future* ones, and drops pins for tasks completed, deleted or moved on
  elsewhere. A late reminder (< 3 h) goes in at its past time and is delivered right after.
- **Delivery** (`ReminderDelivery.kt`) takes what's due off the schedule (one DataStore edit, behind
  a process-wide lock, so nothing is delivered twice), pins it, marks it fired, and posts the
  notification if `shouldRing` (a task newly pinned, by a reminder under 3 h old). It runs from
  `@LightJob("check-reminders")` (which fetches and re-plans first), after each sync, and every minute (or at the next fire time)
  while any Tasks screen is up (`TasksOnScreen`, fed by the `TasksScreen` base class's
  `willShow` / `onAppPause`, which also clear the notification).
- **Moving off SDK alerts**: the first delivery copies any SDK alerts still scheduled by an older
  build (snoozes included) onto the schedule and cancels them.
- **State** (`ReminderStore.kt`, DataStore): the schedule, pins, ids already fired (pruned after a
  week), task snapshots for scheduled reminders, and the settings.

### LightOS 592 (history)

LightOS 592 refused `POST_NOTIFICATIONS` for tools ("not grantable by this server"). Asking showed
a full-screen "Not allowed" page with no way out, and its LightOS lacked the SDK's notification
listener, so alerts couldn't bring Tasks forward. Tasks now asks only when `checkPermission`
says the permission can be granted.

## How it works

| File | Role |
| --- | --- |
| `HomeScreen.kt` | Compose UI. Opens text entry with `editText` (the phone's keyboard app) when the view model asks. |
| `AddTaskScreen.kt` / `AddTaskPickers.kt` | The New task and Edit task forms and their pickers (project/section, due date/time/repeat, priority, assignee, labels). |
| `EditTask.kt` | Pure: the Edit task form's starting draft, what changed, how it shows, and its Sync commands (unit-tested). |
| `NewTask.kt` | Pure: the draft, due fields and repeat phrases, calendar/time helpers, the multi-step send (unit-tested). |
| `Lookups.kt` | Pure: projects/sections/labels/collaborators from `/sync`, ordered for the pickers (unit-tested). |
| `TasksViewModel.kt` | State machine: token prompt → loading → Upcoming; cache-first; each refresh sends the queue, then fetches. |
| `TodoistApi.kt` | Ktor + OkHttp client for Todoist's `api/v1` (bundled by `:sdk:client`). |
| `TodoistModels.kt` | The few task fields the tool uses; unknown fields are ignored. |
| `TodoistUpcoming.kt` | Pure, Android-free grouping/sorting and due/priority formatting (unit-tested). |
| `ProjectsScreen.kt` / `ProjectTasks.kt` / `FolderIcon.kt` | Projects: the project list and a project's tasks; pure grouping (unit-tested); the bottom-bar folder. |
| `TodoistText.kt` | Pure: markdown links → readable text + ↗, markdown emphasis → styled spans or plain text, task titles (`* ` hidden) and ○ / ⊘ markers, and comments for the detail screen (unit-tested). |
| `MarkdownText.kt` | `LightText` for markdown: styled spans drawn with `BasicText` in the theme's typography. |
| `TaskListRow.kt` | A task row in Upcoming or a project: the ○ / ● / ⊘ mark as its own button, then the text. |
| `TaskDetailScreen.kt` | Task detail (fetches its comments): the ○ heading button (as on a row), the pencil (Edit task), RESCHEDULE and COMPLETE (queued; none for a `* ` task), plus SNOOZE / DISMISS for pinned tasks, or UNDO for a completion not yet synced; returns a `TaskDetailResult`. |
| `Reschedule.kt` / `CalendarIcon.kt` | Pure: the moved due date and the Sync `item_update` (unit-tested); the calendar icon. |
| `PendingAddScreen.kt` | A queued add from NOT SYNCED: REMOVE, plus RETRY if Todoist refused it. |
| `OfflineQueue.kt` / `OfflineSync.kt` | The offline queue: pure logic, then DataStore, the flush lock and the background `flush-queue` job. |
| `SettingsScreen.kt` | Snooze, sync interval, Todoist token. |
| `Reminders.kt` | Pure reminder logic: fire times, alert ids, planning/reconciling, pins, snooze (unit-tested). |
| `ReminderSync.kt` / `ReminderStore.kt` | Planning the reminder schedule, the background sync job, and DataStore state. |
| `ReminderDelivery.kt` | Ringing and pinning due reminders, the reminder check job, `TasksOnScreen` / `TasksScreen` (asterisk clearing). |
| `TokenStore.kt` | The only reader/writer of the token: AES-GCM with an Android Keystore key, moves a plaintext token from older versions (unit-tested with a fake cipher). |
| `TodoistPreferences.kt` | DataStore keys: the encrypted API token, and JSON caches of the last fetch, the lookups and opened tasks' comments (so they work offline). |

Behavior worth knowing:

- **Token**: entered once on first launch (password field). A 401/403 clears it and re-prompts.
  Stored encrypted (see Token storage below).
- **Refresh**: on opening Tasks and on every return to the Upcoming screen (not when coming
  back from the editor), except within **1 minute** of the last successful fetch (built
  2026-12-09). That fetch can be this screen's or the background sync's; if it was the
  background sync's, its cached copy is shown instead. The time is kept in DataStore
  (`last_fetch_millis`), so it holds across a cold start too.
  - Not throttled: anything queued (add, complete, reschedule, edit, from Upcoming or
    Projects) refreshes at once, as before. So does a queue still waiting to be sent, a newly
    pinned reminder, the phone coming back online, and a token change.
  - `refreshDueOnShow()` in `TasksViewModel.kt` is the rule (unit-tested in RefreshThrottleTest).
  - The title shows "Upcoming…" while a refresh is running.

### Todoist API notes (verified July 2026)

`/rest/v2` is deprecated (HTTP 410); the tool targets `https://api.todoist.com/api/v1`:

- **Upcoming**: `GET /tasks/filter?query=overdue | 30 days`. The `query` param is ignored on
  plain `/tasks`, so the dedicated `/tasks/filter` endpoint is required. Responses are
  paginated (`{ results, next_cursor }`); the client follows the cursor.
- **Add**: `POST /tasks/quick` with `{ "text": "..." }` (natural-language parsing; returns the
  task). Then, for form picks: `POST /tasks/{id}/move` (`project_id` or `section_id`; the update
  endpoint can't change them), `POST /tasks/{id}` (update), `POST /labels`.
- **Project tasks**: `GET /tasks?project_id=…` (plain `/tasks` does filter by project; `limit`
  up to 200, default 50), paginated like the others.
- **Lookups**: `POST /sync` with `sync_token=*` and `resource_types` (see Adding tasks).
- **Complete**: `POST /tasks/{id}/close` (recurring tasks move to their next date).
- **Reschedule**: `POST /sync` with one `item_update` command (see Rescheduling).
- **Edit**: `POST /sync` with `label_add` / `item_move` / `item_update` commands (see Editing tasks). Errors come
  back per command in `sync_status` (`error`, `error_code`, `http_code`), with HTTP 200 overall.
- Both send `X-Request-Id: <queued action id>` (see Working offline).
- **Reminders**: `GET /reminders`, paginated (verified 2026-12-07: 20 on this account).
  Single task: `GET /tasks/{id}` (404 when deleted, `checked` when completed).
- **Comments**: `GET /comments?task_id=…` (`limit` up to 200), paginated; attachments are on
  comments. Task `note_count` is deprecated and always 0 (docs, checked 2026-12-07).
- **`due.date`** is `yyyy-MM-dd` (all-day) or `yyyy-MM-ddTHH:mm:ss[Z|±offset]` (timed);
  there is no separate `datetime` field. Zoned values are converted to the device zone.

## Token storage (2026-12-07)

The Todoist token gives full access to the account and doesn't expire, so it isn't kept in
plaintext. `TokenStore` encrypts it with AES-256-GCM using a key created in the Android
Keystore (the approach of the SDK's `authenticator` example; the SDK has no secure-storage
API of its own), and saves Base64(IV + ciphertext) under `api_token_encrypted` in the shared
DataStore. A plaintext `api_token` saved by an earlier build is encrypted and removed on the
first read, in one DataStore transaction. If the token can't be decrypted, the tool asks for
it again rather than deleting it, so a brief Keystore failure doesn't lose it. The key has no
user-auth or unlocked-device requirement, because background sync runs while the phone is locked.

What this covers: a copy of the tool's files taken off the phone (a file-level dump, a
debuggable build's `run-as`) no longer shows the token. What it doesn't:

- **Code running as the tool** can still use the Keystore key. That includes an update signed
  with the same key: while it's signed with the public `lightsdk-dev` key, anyone who can
  install tools on the phone can push one under `com.zachmueller.tasks` and read the token.
  A Light-signed release fixes that.
- **Debug builds are debuggable**, so with USB debugging on, `run-as` gives a shell as the tool.
  It can't `cat` the token any more, but a determined person could run code as the tool. Turn
  USB debugging off when not developing.
- **The cached task data** (tasks, projects, comments) is still plaintext. Only the token is
  sensitive enough to justify it.
- **If the token leaks**, revoke it in Todoist → Settings → Integrations → Developer (issue a
  new one) and enter the new one in Settings.

The tool doesn't use Tool Manager or backups, so none of this leaves the phone, and the token
only goes to `api.todoist.com` over HTTPS as a bearer header. HTTP logging is off.

## Roadmap: sign in without an API token (researched 2026-12-07, not built)

Today the user finds a ~40-character API token in Todoist's settings and types it on the
phone. Todoist's OAuth would replace that with a normal "sign in to Todoist" page (Google and
Apple sign-in included), but it can't finish on the phone alone: Todoist only redirects to
HTTPS URLs (no custom schemes, localhost for testing only), it has no device-code flow, and
LightOS has no browser.

**Possible design.** Run a small relay so the sign-in can happen on another device:

1. Self-host [`lightphone/light-oauth-relay`](https://github.com/lightphone/light-oauth-relay)
   (MIT, a Cloudflare Worker) in its RELAY mode. Light's own relay host is for SDK development
   only ("please don't use it for your own projects").
2. Identify the tool to Todoist with an **OAuth Client ID Metadata Document**: a small JSON file
   at an HTTPS URL that *is* the client id, with `redirect_uris: ["https://<worker>/callback"]`
   and `token_endpoint_auth_method: "none"`. This makes the tool a public client using PKCE, so
   no client secret ships in the APK. The Worker can serve the file. (Apps registered in the
   App Management Console use a client secret, which a public repo can't keep.)
3. On the phone, a "Sign in" screen opens the relay's websocket and shows a QR code of the
   `https://app.todoist.com/oauth/authorize?...` URL (with `scope=data:read_write,data:delete`,
   `state`, `code_challenge`). The URL is too long to type, so the QR code is needed. zxing is in
   the SDK's version catalog but no SDK module uses it, so the tool would add `zxing-core` itself
   (check the plugin allowlist).
4. The user scans it with their everyday phone or computer and approves. Todoist redirects to the
   Worker, the Worker passes the one-time code down the websocket, and the phone exchanges it
   (with the PKCE verifier) at `https://api.todoist.com/oauth/access_token`. The Worker never
   sees a token, and the code is useless without the verifier.

**What changes in the tool.**

- `TokenStore` keeps an access token (1 hour), a refresh token and the expiry, instead of one
  token that never expires.
- Refresh tokens rotate, and reusing a used one more than 60 s later revokes all of the user's
  tokens. The background sync and the app must therefore refresh under one lock (the pattern in
  the SDK's `StoredOAuthTokenProvider`).
- A 401 refreshes once before falling back to sign-in.
- Signing out deletes the stored tokens. Users can also remove the app in Todoist → Settings →
  Integrations.
- Keep "Use an API token instead" as a fallback in case the relay is down.
- Existing users sign in again: `migrate_personal_token` needs a client secret.

**Why the SDK doesn't cover it yet.** The SDK's OAuth code (`OAuthTunnelClient`,
`OAuthJobDataTree`) lives in `:sdk:server`, which tools can't use. The Tool Manager protocol's
`JobStartResponse` has a `redirectUrl`, but the tool-side `LightToolManagerJobBridge` always
leaves it empty. Ask Light whether tool OAuth is planned, and whether they mind tools depending
on a developer-run relay.

**Unverified.** Whether a metadata-document client receives refresh tokens. The docs' example
lists the `refresh_token` grant, but a quick test against a throwaway Worker would settle it.

Sources: [Todoist authorization docs](https://developer.todoist.com/api/v1/authorization.md),
`sdk/server/.../toolmanager/OAuthTunnelClient.kt` in [light-sdk](https://github.com/lightphone/light-sdk).

## Setup

1. Get a Todoist API token: Todoist → Settings → Integrations → Developer.
2. Install on the phone. On LightOS 592 the working path is the Tool Manager's
   `uploadTool` task (see Light's [sideloading guide](https://github.com/lightphone/light-sdk/tree/main/docs/sideloading); the dev signing key's fingerprint for Tool Manager → Developer Keys is [`sdk/keys/light_debug_signing_key.txt`](../sdk/keys/light_debug_signing_key.txt)), then launch
   with adb, because sideloaded tools don't show up in the LightOS tool list:

   ```bash
   adb shell am start -n com.zachmueller.tasks/com.thelightphone.sdk.LightActivity
   ```

   On LightOS 610 (2026-12-08) Tool Manager connects over **USB** instead: plugged in, it opens
   a USB network link and serves plain HTTP on port 54448 (it shows
   `http://lightphone-XXXX.local:54448` and a pairing code, which `uploadTool` doesn't need). It's
   the same signed API, so upload with the tether address and the key LightOS logs:

   ```bash
   K=$(adb logcat -d -s DeviceServices:D | grep -o 'tool_manager.*#[0-9a-f]\{64\}' | tail -1 | sed 's/.*#//')
   IP=$(adb logcat -d -s TetherHttpServer:I | grep -o 'Serving http://[^ ]* on [0-9.]*' | tail -1 | awk '{print $NF}')
   ./gradlew :tool:uploadTool -Pdevice.ip=$IP -Pdevice.port=54448 -Pdevice.scheme=http -Pdevice.token="$K"
   ```

3. On first launch, enter the token. It persists across restarts, encrypted (see Token storage).

## Tests

```bash
./gradlew :tool:testDebugUnitTest
```

Covers JSON decoding of the v1 task shape and the Upcoming grouping (overdue first,
per-day buckets, all-day before timed, timezone conversion, undated tasks excluded). Also the
reminder logic, and the offline queue: send order, stopping on network errors, what's kept or
dropped when Todoist refuses an action, the NOT SYNCED section and the title. And the add form:
lookups ordering, the form's picker rules, due fields and repeat phrases, the calendar grid,
12-hour times, and the multi-step send (order, resuming, refused steps). And the project view:
section order, unsectioned first, empty sections dropped, manual order, sub-task nesting, short
due labels and the title. And links and comments: link text + ↗, bare URLs untouched, urls with
parentheses, image and empty links, comment order, deleted/empty comments dropped, attachment
names, posted dates and which tasks' comments the cache keeps. And rescheduling: kept times
(floating, fixed and across daylight saving), repeat phrases sent only for recurring tasks, NO
DATE, per-command errors, and queued reschedules shown at their new date. And token storage:
only the encrypted form is saved, plaintext tokens from older builds are moved, failed
encryption keeps the old one, and an undecryptable token re-prompts without being deleted.
And uncompletable tasks: which titles count as `* `, the hidden prefix (with links), the ○ / ⊘
markers, and the detail bar with and without COMPLETE (pinned, unpinned, completion queued).
And completing from the list: ○ / ● / ⊘ and what tapping each does (on a row and on the detail heading), the undo-window hold (held
completions skipped by a flush, then sent), the background job's wait, and the hold surviving a
restart while older queues still load. And editing: the form's starting values (kept repeats,
fixed times in the phone's zone), only changed fields sent, due dates (kept time, floating vs fixed,
kept repeat, preset repeat, ending a repeat, no date), the edited task shown at once and in order
with reschedules, a moved task leaving its project, the Sync commands (order, stable uuids, nulls),
refused labels ignored, and the form's back / Discard / SAVE rules. Plus priority on the add form.
And tasks assigned to others: hidden from Upcoming (pins too, by their latest copy), unassigned
and own tasks kept, nothing hidden while the user's id is unknown, and a queued reassignment.
And markdown: each emphasis style, nesting, code taken literally, markers left as typed (spaced,
intraword underscores, multi-line), escapes, links inside emphasis, and description lines
(headings, bullets, quotes, code fences). And reminder pins moving on: due dates in alert ids
(older ids still parse), fired matching without the date, and `occurrencePassed()` (a repeating
task's next date, a new time, the same moment written differently, an unknown date). And the
1-minute refresh throttle.

## History

Ported from the `feat/todoist-tool` branch (July 2026, SDK of 2026-07-06) to SDK 0.4.2:
moved to `com.zachmueller.tasks`, and replaced the embedded `LightTextInputEditor` screens
with `editText`.
