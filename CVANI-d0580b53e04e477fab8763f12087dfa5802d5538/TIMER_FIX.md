# Timer: add / subtract time done correctly

- New assistant/TimerWords.kt reads the length and the intent: "add 30 seconds", "30 more seconds", "another minute", "extend the timer by 2 minutes", "make it 30 seconds longer", "half a minute more", "one and a half hours", "thirty seconds" (words or digits).
- Subtract: "remove 30 seconds from the timer", "take off 10 seconds", "30 seconds less", "make it shorter by ...".
- "set a timer for 5 minutes plus 30 seconds" is ONE new timer (330 s), no longer added to the running one. "add another timer for 5 minutes" starts a new timer.
- Timer that just rang: adding time restarts it from now with the added time (before: it failed).
- Subtracting more than what is left leaves 1 second and says so (before it claimed it subtracted the full amount).
- Replies state the new time left ("Added 30 seconds. 4 minutes 30 seconds left").
- The clock updates at once (before: up to 0.5 s later).
- Gemini tool: add_time / subtract_time listed in the vani_timer op list; seconds = only the amount to add or take off.
Files: assistant/TimerWords.kt (new), assistant/LocalLive.kt, executor/BlackoutOverlay.kt, assistant/Triggers.kt, test/TimerWordsTest.kt (new).
Not compiled or run here (no Kotlin / Android SDK); phrase logic was checked with a Python port of the same regexes.
