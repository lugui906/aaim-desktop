# Windows Desktop Background Automation

Use this skill only when the programmatic path is unavailable and the user needs a Windows desktop app automated.

# Windows Desktop Apps: Background First

## Core Rules
- GUI is a fallback. First check for a usable CLI, HTTP API, D-Bus/config file, or direct file operation; if it can do the job, do not launch or click the app. Use desktop tools only when no programmatic path exists (for example WeChat/QQ and other closed clients) or the user explicitly asks for the visible UI.
- When GUI is unavoidable and the task explicitly requires operating a Windows desktop app, the default first operation command is `hiddenStart`; do not try on the user's desktop first.
- This is a hard block, not a suggestion: before a successful `hiddenStart` / `storeStart`, these tools are rejected by the tools with a hint: `readScreen` / `look` / `screenshot` / `screenshotOcr` / `activateWindow` / `minimizeSelf` / `tap` / `typeText` / `clickElement`.
- Only when the user explicitly asks to "look at my screen / operate my desktop" should you call `allowUserDesktop("reason")` to allow it. `hiddenInvoke` is also rejected directly on Qt windows.
- Do not steal focus in normal operation: `activateWindow` will be rejected. When the foreground is needed, prefer stage 3 `hiddenBringToFront()` below.
- If the same strategy fails twice in a row, switch strategies. If there is no progress after three consecutive attempts, stop, explain the blocker to the user, and ask for next steps.

## Start, Adopt, and Restart
- **Single-instance apps** (QQ, WeChat, China Mobile Cloud, etc.): after `hiddenStart`, the new process may forward the request to an existing instance and exit, leaving no window on the hidden desktop. Do not restart repeatedly; use `hiddenAdopt(exe or title)` to adopt the already-running window. Subsequent `hiddenShot` / `hiddenClick` / `hiddenFileDialog` calls operate on it.
- `hiddenAdopt` only adopts visible main windows and automatically skips hidden tray windows and small utility windows such as floating bars/drag handles. If no main window is found, ask the user to restore it first, or use `hiddenRestartApp` directly.
- **Never force a tray window to show from outside with ShowWindow**: Electron will still consider the window hidden, the renderer will not paint, and minimize, resize, and WM_PAINT will not recover it. The only fix is to kill the process and restart.
- **Tray or hung instances**: if `hiddenAdopt` reports "only floating/utility windows found", or screenshots confirm the app is hung, call `hiddenRestartApp(exe)` directly. A single call kills all old processes for that exe and relaunches it at the bottom of the user desktop without stealing focus. Do not try ShowWindow on tray windows, and do not write scripts that batch-probe with PrintWindow.
- In desktop mode, `hiddenWindows` lists user desktop windows (`mode=desktop` in the result). Use it to confirm the main window title and pid before deciding whether to adopt or restart.

## Three-Stage Escalation Order (follow in order; do not get stuck at stage 1)
1. Run `hiddenStart` on the hidden desktop.
2. If the screen is blank, a dialog cannot be found, or clicks have no effect, call `hiddenFallback()`: automatically switch capture method -> restart with GPU disabled -> fall back to the bottom of the user desktop without stealing focus. Alternatively, use `hiddenAdopt(exe|title)` to adopt an already-running window.
3. If stage 2 is still blank, or two consecutive clicks return `diff≈0` (nothing happened), call `hiddenBringToFront()` to bring the window to the foreground, and clearly tell the user that "your desktop will be used next". In foreground mode, continue with `hiddenShot` / `hiddenClick` / `hiddenClickText`.

Only stage 3 may steal focus; stay at stage 1 or 2 whenever possible.

## Observe, Click, and Verify
- Use `hiddenShot` image coordinates for clicks. hdauto already normalizes DPI in physical pixels, so do not add offsets yourself.
- Check the returned diff after clicking: around 0.1% usually means hover only, so the click missed.
- To open a list item, try `hiddenDoubleClick(x,y)` first. If nothing happens, use a single click - some apps (cloud-drive upload lists) select the item and auto-fill the filename on a single click.
- If no standard controls are found or the UI is custom-drawn, use `hiddenFindText("text")` / `hiddenClickText("text")` as an OCR fallback; it is more reliable than blind coordinate clicks.
- Do not call `hiddenShot` more than twice in a row for the same task. If OCR only recognizes the taskbar or unrelated text, this path has failed; switch immediately to `hiddenDump` (control tree) / `hiddenMenu` / `hiddenFindText` instead of taking more screenshots.

## Qt, WinUI3, and Store Apps
- Run `hiddenDump` first to inspect the control tree: only consider `hiddenInvoke` if Button/MenuItem controls are listed. If nothing is listed or all names are empty, treat it as a custom-drawn UI and use coordinates/OCR.
- **Qt clients** (QQ, WeChat, most Chinese desktop clients) do not implement UIA Invoke; `hiddenInvoke` will always fail. Use `hiddenClick(x,y)` or `hiddenClickText("text")` directly.
- **WinUI3** (new Notepad, etc.): use `hiddenDump` -> `hiddenMenu` -> `hiddenInvoke`. WinUI3 menu items live in separate popup windows that `hiddenDump` cannot see. First call `hiddenMenu("File")` (or `"Edit"` / the localized equivalent) to expand and list items, then `hiddenInvoke(name="Save")`.
- WinUI3 apps ignore keyboard shortcuts injected via PostMessage; `hiddenKey("ctrl+s")` has a built-in UIA fallback (s/o/n/p/f/h automatically expand menus and trigger the corresponding command).
- **Store apps** (UWP/MSIX, no exe entry): `storeStart(aumid)` -> `storeDump` to inspect controls -> `storeInvoke(automationId|name, stateId)` -> verify with `storeState` / `storeShot` -> `storeStop`. This path also does not steal focus.

## File Dialogs and Menus
- When opening/saving/uploading files, do not click blindly; use `hiddenFileDialog(path)` to fill the path and confirm. Standard dialogs use UIA; Qt apps (e.g., China Mobile Cloud) use custom-drawn dialogs and the tool falls back to character injection. If the path did not enter the field, click the filename input with `hiddenClick` and retry.
- If `hiddenFileDialog` returns "the file dialog is custom-drawn by the app", it is not a standard `#32770` dialog: there is no filename edit box and UIA is empty. Switch to `hiddenShot` -> `hiddenClick` on the list item (a single click is enough; the filename field auto-fills) -> click "Upload/Open".

## Input, Permissions, and Paths
- **Permission mismatch (UIPI)**: if `hiddenDump`/`hiddenInvoke` reports "Could not open the process token", or clicks work but `hiddenType` cannot type anything (apps like WPS running as administrator), the target process has a higher integrity level. Tell the user directly that "Aaim must run with the same privileges"; do not keep retrying.
- **Non-ASCII paths/filenames**: do not concatenate non-ASCII paths into `sh` / `cmd` commands (they will be garbled or swallowed by quoting). Pass them directly as tool arguments, e.g. `hiddenFileDialog("C:\Users\...\non-ascii-name.txt")`. If a command must be run, use `chcp 65001` first and avoid inline here-strings.

## Blank Screens and Fallback
- **Suspect the launch method before rendering**: when Qt/Electron is blank on the hidden desktop, call `hiddenFallback()` first (switch capture method -> restart with GPU disabled -> fall back to the desktop bottom), or change launch arguments / use a different exe. Do not move windows, resize, or force repaints; that treats the wrong problem.
- If `hiddenShot` reports "the screen is blank", call `hiddenFallback()` to downgrade automatically; do not use `hiddenShow` to fix a blank screen. After falling back to the user desktop, continue with `hiddenShot` / `hiddenClick` and compute coordinates from the window image. If `hiddenFallback` also fails, switch to `store` compatibility mode or ask the user to open it manually.
- Do not repeatedly probe blank screens with PrintWindow: on the first blank screen, use `hiddenFallback()`; if fallback also fails, restart the target process. Do not write PowerShell/PrintWindow scripts to test pixels window by window.

## Foreground and User Takeover
- Switch to the foreground only when the user must act personally (QR scan, verification code, face/fingerprint, system confirmation dialog): `hiddenShow()` / `storeShow()`; immediately call `hiddenHide()` / `storeHide()` after the user finishes. Foreground mode occupies the user's entire desktop and is disruptive; never use it just to "take a look".
- Desktop apps that require login should still run in the background first; switch to the foreground only temporarily for the scan/confirmation step.
- Chromium/Electron windows may be captured as blank by PrintWindow; single-instance apps may not create a hidden window. Report this honestly and only switch to foreground GUI when necessary.

## Debugging Scripts
- In PowerShell, event/callback output is easily lost; collect results in a list and print them at the end.
- Types such as `System.Drawing` must be loaded explicitly with `Add-Type`; do not assume they are already available.
- Selecting processes by "start time" can pick child processes; use a process-name allowlist plus `MainWindowHandle != 0` to identify the main window.
