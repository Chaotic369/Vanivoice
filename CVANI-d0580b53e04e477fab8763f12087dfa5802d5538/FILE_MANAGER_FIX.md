# File manager fix: the pop-up is Vani's own, and it controls everything

## What was wrong

1. **"Open file manager" launched your phone's Files app.** Several paths looked for an installed app first (`InstantControls.find`, `resolveFuzzyApp`, the AI's `launch_app`) and found one called "Files" or "File Manager" before the pop-up rule was ever reached.
2. **Folders appeared in the storage root, then the copy went "somewhere else".** `FileOps.dirFor(..., create = true)` swallowed every lookup error, including "AMBIGUOUS", and quietly made a brand-new folder at the root. Copy and move used it for the destination, so a destination that was not found became a new root folder. Blank paths also meant "root" even when you were looking at another folder.
3. **The pop-up never told the phone which folder it was showing.** Every new sentence started from the root, so "create folder x" ignored where you were.
4. **Sometimes nothing happened.** The sheet had 2 seconds to appear; a cold WebView takes longer, and that was reported as a fake "needs permission" error. Sentences with "and" inside a name (photos and videos) were cut in half. Without the sheet open, "create ..." tapped whatever app was in front.

## What changed

### Phone side (Kotlin)
- `executor/FileNames.kt` (new): one place that decides "file manager / files / file explorer / my files / ... popup" means Vani's sheet.
- `assistant/InstantControls.kt`, `assistant/LocalControls.kt`, `assistant/LocalLive.kt` (`resolveFuzzyApp`), `assistant/Triggers.kt` (`launch_app`), `assistant/Controller.kt`: the file manager can no longer resolve to an installed app. Say "open Files by Google" if you really want that app.
- `executor/FileOps.kt`: `resolve` and `dirFor` take the current folder; names are found there first; "/Download/x" counts from the storage root; AMBIGUOUS is reported, never swallowed; destinations are folders only; a folder that must be created is made inside the closest folder that exists, never loose in the root.
- `executor/FileTools.kt`: every file op uses the sheet's current folder; blank path means that folder, but delete, rename, open and unzip refuse a blank name; copy and move need an existing destination (clear error instead of a new root folder); new `cd` op; creating a file at a new path works.
- `executor/FileManagerOverlay.kt`: tracks the folder on screen (`cwd`), `go()` jumps the sheet into a folder, `here()` bridge, 6 second start-up wait, honest error text.
- `assistant/FileVoice.kt` (new) and `LocalLive.tryFileVoice`: voice control of the open sheet. While it is open (or after "open file manager") these work, one or many per sentence:
  - open / go to a folder or file, back, up, home, list, find, read
  - create folder or file (`create folder trip in documents`, `create notes.txt`), copy / move X to Y, rename X to Y (keeps the extension), delete X, undo, zip, unzip, share, close
  - Words that match no file ("open chrome") are left to the normal handlers.
  - Several items in one sentence still nest as before: `open downloads create folder bca create sem 1` makes sem 1 inside bca.
  - Deleting a main folder (Download, DCIM...) by voice is refused. Everything else goes to the trash and `undo` brings it back.
- AI prompt (`Triggers.kt`): a FILE MANAGER rule and updated `files` tool text, so the AI uses the tool and never another app.

### Pop-up side (`assets/overlay/files.html`)
- Tells the phone which folder it shows (`here`) after every render.
- A voice "go to" now really jumps into that folder (`nav` with `go`).

## Tests added
`FileVoiceTest`, `FileOpsHereTest` (missing destination never creates a root folder, new folder lands where you are, nested paths, root-relative paths, a file is never a destination).

## Also in this zip
The git changed files from `vani-git-changed-files.zip` are applied (GitCore, RepoFiles, GitHubRemote, RepoOps, GitVoiceTools, Triggers git tool text, tests, GIT_GITHUB.md). The git edits to `Triggers.kt` and this fix's edits to `Triggers.kt` were combined.

## Not run here
I could not compile or run Gradle in this environment. The voice grammar was checked by running the same patterns on sample sentences; please let the GitHub Actions build confirm the Kotlin compiles and the unit tests pass.

## Try it
1. "Open file manager" should show Vani's sheet, not the Files app.
2. "Open downloads, create folder bca, create sem 1, create notes.txt" then "close".
3. Open the sheet, tap into Documents by hand, say "create folder test": it appears in Documents.
4. "Copy report to nowhere": clear error, no new folder.
