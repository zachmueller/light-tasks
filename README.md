# Tasks

A minimal [Todoist](https://www.todoist.com/) client for the Light Phone III, built with the
[Light SDK](https://github.com/lightphone/light-sdk). Tool id `com.zachmueller.tasks`.

## What it does

- **Upcoming**: overdue tasks, then the next 30 days grouped by day, with Todoist reminders
  pinned at the top. Tap a task's circle to complete it, with a short undo window.
- **Add** from the **+**: type a title (Todoist's quick add still reads "tomorrow 5pm"), then pick
  project, section, due date and time, repeat, priority, assignee, labels and description.
- **Task details**: due date, repeat, priority, project, labels, description and comments. From
  here you can complete, reschedule or edit the task.
- **Projects**: every project's tasks, dated or not, grouped by section.
- **Reminders**: Todoist reminders fire on the phone, with snooze and dismiss.
- **Offline**: adds, completions, reschedules and edits are queued and sent when the phone is
  back online. The last fetch stays readable offline.

It asks for `INTERNET` and `ACCESS_NETWORK_STATE`, and declares the SDK's `alerts` capability.
It only talks to `api.todoist.com`. The API token is stored encrypted with an Android Keystore
key.

## Setup

1. Get your Todoist API token: Todoist → Settings → Integrations → Developer.
2. Install the tool and open it.
3. Enter the token on first launch. You can change it later in Settings.

## Building

```bash
./gradlew :tool:check          # unit tests + Light lint
./gradlew :tool:assembleDebug  # debug APK, signed with the SDK's dev key
```

### On a Light Phone III over USB

With the phone plugged in (USB debugging allowed, "always allow" ticked):

```bash
scripts/lp3.py deploy   # open Tool Manager, pair, build + upload, launch, verify
```

`deploy` drives the phone itself: it wakes the screen, opens Settings → Developer →
Tool Manager if that isn't already up, reads the pairing code from the view
hierarchy, exchanges it for the upload key, runs `:tool:uploadTool` over the USB
tether, then launches the tool and waits for `Acquired service token` in its log.
Screenshot, UI dump and logcat land in `build/lp3/<time>-deploy/`.

Other commands for inspecting and driving the phone: `status`, `screen`, `logs`,
`tap`, `key`, `type`, `swipe`, `wait-text` (`scripts/lp3.py -h`). Needs LightOS 610+,
developer mode, "External Tools: all tools", and the debug key uploaded to Tool
Manager. The `uploadTool` task itself is described in [tool/README.md](tool/README.md#setup).

## Documentation

[tool/README.md](tool/README.md) is the full spec: how each feature behaves, how it's built,
Todoist API notes, token storage, tests, and the roadmap.

## Repository layout

The tool lives in [`tool/`](tool). The rest is the part of the Light SDK needed to build it
locally: `plugin/` and `lint-rules/` (dependency and API allowlists), `sdk/shared`, `sdk/ui`,
`sdk/client`, `sdk/keys` (the public dev signing key) and the Gradle setup. Light's build
server reads only `gradle.properties`, `tool/lighttool.toml`, `tool/build.gradle.kts` and
`tool/src/main/`, and builds them against its own pinned copy of the SDK. The SDK version is
`sdkVersion` in [`gradle.properties`](gradle.properties).

This repository started as a fork of `lightphone/light-sdk`. The SDK's other modules, examples,
docs and build infrastructure were removed. To update the SDK, merge a release tag from the
`upstream` remote, clear the conflicts on removed files, then delete any new upstream-only files
that the merge brought in:

```bash
git remote add upstream https://github.com/lightphone/light-sdk.git   # once per clone
git fetch upstream --tags
git merge v0.5.0                                                       # the new release tag
git status --porcelain | grep '^DU' | cut -c4- | xargs git rm          # removed files upstream changed
```

## License

MIT. See [LICENSE](LICENSE). The SDK code is © The Light Phone.
