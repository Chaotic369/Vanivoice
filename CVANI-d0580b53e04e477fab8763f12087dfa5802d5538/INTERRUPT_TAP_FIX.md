# Interrupting Gemini, tap accuracy, playback lag
- Interrupt: the mic was not sent to Gemini while Vani spoke unless you were very loud (level 0.40 for 100 ms). It now always streams when the phone has an echo canceller or headphones are on, so speaking over Vani interrupts at once. Phones without one still gate, but at a lower level (0.25, 60 ms).
- Gemini's "interrupted" signal is trusted with headphones, and with an echo canceller whenever the mic heard a voice in the last 0.8 s.
- Taps: a coordinate tap that lands on nothing pressable but within ~6% of the screen's short side of a button/link is moved to that element's centre (above the keyboard). Taps on something pressable are untouched.
- Lag: Vani's voice waited up to 1.5 s for the action chain plus 150 ms before playing; now 0.5 s plus 60 ms.
Files: assistant/Triggers.kt, executor/TapPlan.kt. Not compiled or run here.
