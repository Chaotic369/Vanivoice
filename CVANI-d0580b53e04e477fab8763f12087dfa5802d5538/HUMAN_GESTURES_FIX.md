# Human-like drag, pinch and zoom

## What was wrong
- Pinch and drag were two perfectly straight lines at constant speed, 450 ms, the same for 50 px or 800 px. Apps see that as a robot.
- Default pinch span was 45% of the short screen side.
- "The pinch had no effect, x0.97" on a normal mobile web page is usually correct: such pages cannot zoom out below 100%.
  The AI kept retrying instead of scrolling.

## Changes
- New `executor/HumanGesture.kt`: slow start, fast middle, slow end (5 chained slices, equal time, unequal distance),
  a small arc (pinch: max 6 px, drag: max 14 px, zero at both ends), duration grows with travel
  (pinch 380 ms + 0.6 ms/px, drag 260 ms + 0.5 ms/px; never shorter than asked).
- `VaniAccessibilityService`: new `gestureFrames`; `pinchRadii` and the plain branch of `dragDrop` use it first
  and fall back to the old straight gesture only if the first slice is refused (API < 26 also falls back).
- `PinchMeasure.Spec`: default pinch span 0.45 -> 0.70 of the short side (zoom is set by the finger ratio, so measured results do not change).
- `StepExecutor`: the "no effect" message now says the page is at its zoom limit and tells the AI NOT to pinch again, but to scroll or use text/OCR.
- New test `HumanGestureTest.kt` (chaining, exact end points, speed curve, durations).

## Not changed
- Long-press drag-and-drop (hold + move + settle) and `swipeBy` scrolling keep their old paths on purpose (list fling behaviour).
- Drags shorter than 200 ms or 120 px stay plain flings.

## Not verified
Not compiled and not run on a phone (no Android toolchain here). Run `./gradlew testPersonalDebugUnitTest`
(especially PinchMeasureTest, which uses the new 0.70 default span) before trusting it.

## Integration notes (v3 merge)
- Merged onto CVANI-file-manager-v3: the patch touched only files identical to v3 except for its own lines, so nothing was lost.
- `PinchMeasureTest`: the old assertion "span 45%" now expects 70% (350 of a 500 px short side).
- `GeminiLiveToolsSchema.json`: pinch `amount` description now says default 0.7.
- `HumanGesture.pinchDurationMs/dragDurationMs`: the cap now applies to the computed time only, so a longer request is never shortened.
- HumanGestureTest (5 tests) now compiled and passing on a JVM; the Android-dependent parts are still not built (no Gradle/Android here).

## Human taps (added)
- `HumanTap` (in `HumanGesture.kt`): a tap lands up to 4 px from the aim (bell-shaped, no bias), presses 55-115 ms instead of a fixed 45 ms; a long press lasts as asked plus 0-90 ms; a double tap has a 70-130 ms gap and its second tap lands within 2 px of the first.
- `VaniAccessibilityService.tapAt / doubleTapAt / longPressAt / holdAt` use it. Hit-testing is unchanged (it runs on the aim point; the miss is smaller than any tappable element).
- Tests: `HumanGestureTest` (7 tests) pass on a JVM.
