# Faster, human-style swipes, drags and pinches

Why it felt slow (found by tracking the touch dots in your two recordings and reading the gesture code):
- Pinches and long drags were sent as 5 chained slices. Each slice waits for the previous one to report back, so the fingers
  stood still for 0.2-0.4 s in the middle of the gesture (pixel-identical dots in the video).
- Vertical swipes ended with a deliberate slow 24 px tail (~120 px/s): the list or recents card stopped and never flung.
- Durations were floors, not caps: pinch 450 ms (+0.6 ms/px, up to 2.5 s), drag 450 ms (+0.5 ms/px), swipe 300-380 ms.
- After each pinch: up to 1.0 s wait + 0.9 s settle.

What changed
- HumanGesture: gestures up to 260 ms are ONE unbroken stroke; longer ones use at most 3 slices (was 5).
  Pinch ~110 ms + 0.45 ms/px (140-520 ms). Drag ~120 ms + 0.3 ms/px (120-600 ms). Flick = 70 ms + 0.2 ms/px (600 px = 190 ms, ~3000 px/s).
  Durations are now caps (never slower than asked); only an explicit request over 900 ms is kept slow.
- VaniAccessibilityService.swipeBy: normal swipes are one fast, slightly curved stroke that ends at speed, so lists and recents
  cards fling and dismiss. The slow soft-landing tail is kept only for explicit controlled scrolls (700 ms or more).
  A vertical swipe that would start on the open keyboard is lifted above it. Gesture pass-through delay 35 -> 20 ms.
- StepExecutor: default scroll is a flick (more screen per swipe: 66 % / fast 86 %); "scroll by an amount" stays controlled.
  Pinch 450 -> 240 ms; waits after a pinch 1000/900 -> 650/450 ms.
- Tests: HumanGestureTest updated (9 pass on a JVM).

Not run on a phone. If a list now overshoots, lower the 0.2 in HumanGesture.flickMs (e.g. 0.25 = slower).
If a pinch is too fast for an app, raise 0.45 in pinchDurationMs.
