---
name: lp3-deploy
description: Push a tool build onto the USB-connected Light Phone III and launch it, or look at / drive the phone's screen. Use whenever a change needs to be installed, tried, or checked on the real phone (deploy, install, upload, "try it on the phone", screenshot the phone, tap through the tool).
---

# Deploying to and driving the Light Phone III

`scripts/lp3.py` is the only supported way to put a build on the phone. Don't
hand-roll adb/curl/uploadTool commands; if the script can't do something, fix
the script.

## Deploy (the standard path)

```bash
scripts/lp3.py deploy
```

Wakes the screen → opens Tool Manager through the LightOS UI if it isn't already up
(side button → Settings → Developer → Tool Manager) → reads the pairing code
from the view hierarchy → `POST /api/pair` → `:tool:uploadTool --no-daemon` over
the USB tether → launches the tool → waits for `Acquired service token` in its
log. Last stdout line is JSON, e.g. `{"ok": true, "tool": ..., "artifacts": "build/lp3/<time>-deploy"}`;
that directory has `screen.png`, `ui.txt`, `ui.xml`, `logcat.txt`.

- About 20 s when Tool Manager is already up. Up to about 60 s when it has to be
  opened, because macOS takes about 30 s to give itself a link-local address on
  the new tether interface. Run it with a 10-minute timeout.
- Run `:tool:check` first. `deploy` only builds the debug APK.
- Flags: `--no-launch`, `--no-navigate` (fail instead of tapping through the
  phone), `--verify ''` (skip the log check), `--module <dir>` for another tool.

## Seeing and driving the phone

```bash
scripts/lp3.py status                 # JSON: adb, LightOS version, top activity, Tool Manager
scripts/lp3.py screen                 # screenshot + visible text/buttons with tap coordinates
scripts/lp3.py tap --text "Add task"  # also --id <resource-id>, --desc, --contains, --scroll, --xy X Y
scripts/lp3.py key BACK               # HOME = the side button; ENTER, DEL, ...
scripts/lp3.py type "buy milk"        # into the focused field
scripts/lp3.py swipe up               # scrolls content down
scripts/lp3.py wait-text "Today"
scripts/lp3.py launch --restart       # force-stop, start, verify
scripts/lp3.py logs --grep Todoist --lines 50
```

Prefer `screen` (text) over reading the PNG; open `build/lp3/screen/screen.png`
only when layout or styling matters. Match taps by text, id or desc, not coordinates.
The screen sleeps after 60 s, and every command wakes it, so nobody has to touch the phone.

## When it stops

Exit codes: 3 device, 4 UI navigation, 5 pairing, 6 upload, 7 launch/verify.

- `ACTION NEEDED: tap Allow on the phone's 'Allow USB debugging?' prompt`: switching
  in and out of Tool Manager changes the USB mode, and the phone can ask again.
  Tell the user and wait (the script waits up to 3 min). Ticking "Always allow
  from this computer" stops it from coming back.
- Exit 4 with "no 'Developer' in Settings": developer mode is off (dashboard.thelightphone.com).
- Upload "succeeds" but nothing installs: the phone's External Tools setting isn't
  "all tools", or the debug signing key isn't uploaded to Tool Manager → Developer Keys.
- LightOS updates can move things. Re-check with `status` and `screen`, then update
  the script and the facts in its docstring.

Never print or commit the pairing key. `deploy` keeps it in memory and hands it to Gradle via
`ORG_GRADLE_PROJECT_device.token`. `pair` writes it to a 0600 file in `$TMPDIR`.
