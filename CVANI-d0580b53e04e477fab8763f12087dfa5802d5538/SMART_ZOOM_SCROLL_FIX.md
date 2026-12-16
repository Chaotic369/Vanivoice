# Fix: smart zoom and scroll

## Problems
1. Only zoomed-in pages were repaired; shrunken (desktop-size) pages were not.
2. Any zoom-in, including the AI's own, disabled the repair for 10 minutes.
3. The repair could zoom the page under a coordinate tap, so the tap landed in the wrong place.
4. The remembered normal text size was lost after every AI action.
5. "Scroll until" searched in one direction only.

## Changes
- PageZoom.kt: detects too-small text; computes how far to zoom in.
- StepExecutor.kt:
  - Repairs both cases (double-tap or measured pinch, max 3 tries).
  - A deliberate zoom-in is respected only while the target is still on screen.
  - Coordinate-only taps never trigger a zoom.
  - A small page is left alone if the target is already found.
  - "Scroll until" repairs the zoom and searches the other way before failing.
  - Zooming out clears the "deliberate zoom" mark.
- Triggers.kt: read_screen, look_screen and ai_step fix the page before the AI sees it.
- PageZoomTest.kt: 4 new tests.

## Limits
- Automatic repair applies to browsers/WebView-named packages only (not maps, photos, games).
- A page you zoomed by hand is reset when the AI next reads or acts on it.
- Executor and page-zoom tests (25 at the time) pass on a plain JVM with stubs. Triggers.kt and the APK were not compiled; not tried on a phone.

## Page zooming while Vani writes
- Problem (reproduced in a test): the page stayed zoomed, and a field pushed off screen was never written.
- Fix: the page is pinched back if the field goes missing during typing, right after the text is verified, and before submit. No double-tap here, so the cursor is not dropped.
- Test: TypingZoomTest.kt (2 cases). 27 tests pass on a plain JVM with stubs; not built as an APK or tried on a phone.

## Faster next step (saved multi-step tasks)
- After a tap, open-URL, search, submit or launch, the settle wait now ends once the NEXT step's target has newly appeared and held its position (3 reads).
- Does not apply to single AI actions, where the next step is not known, or when the target was already on screen.
- Test: FastNextStepTest.kt, a page that never goes quiet. Simulated waiting only, not timed on a phone.

## No fixed pauses in the step executor
- 13 fixed `settle(ms)` pauses now end once the screen has reported a change and been still for 50 ms.
- The old duration remains only as a ceiling, used when nothing is reported.
- Not changed: gesture durations, PIN keypad gaps, user WAIT steps, and `delay()` calls outside StepExecutor (Triggers, WindowOps, etc.).
- Test: NoFixedPauseTest.kt. Not tried on a phone.

## Zoom checks only where you ask (replaces the automatic behaviour described above)
No rule, no zoom check: nothing runs before steps, on screen reads or during typing.

Rules, checked after the matching step:
- check zoom after tap Search
- check zoom after type
- check zoom after search
- check zoom after open
- check zoom after any step

A ruled step also reads the page before acting, to note the normal text size. Browsers only.
If the page cannot be restored the step result says NOT confirmed. A typing rule also covers the field going missing.
28 tests pass on a plain JVM with stubs; Triggers.kt, Settings.kt and the APK were not compiled; not tried on a phone.
