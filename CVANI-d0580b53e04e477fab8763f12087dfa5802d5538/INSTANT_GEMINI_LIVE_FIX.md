# Instant Gemini Live: 50 ms turns, fastest way first, AI as fallback

Applies only when "Silence before action" is **Instant** (or the no-wait switch is on).
Restart the live session after moving the slider.

## Changes
- Silence sent to Gemini: 500 ms -> 50 ms (was the cause of the delay); speech prefix 40 -> 20 ms.
- Each step tries the fast way once: one quick node check (600 ms, was 3-6 s), then the AI does that step
  from the screen, another way, trying at least 3 ways until "stop". Replaces the blind re-run of the last zip.
- Phone controls, app opening and saved actions run directly on the phone, as soon as they are heard.
  Searches and everything else go to the AI. Local mode is unchanged.
- After the AI fixes a step, the next one uses the fastest way again.
- If one step of a batch fails, the later screen steps are held back until it is fixed.
- A saved skill that stops hands only the failed step to the AI, then resumes (run_skill from=N).
  Skills with if/loop steps are finished by hand as before.
- A phone command or saved action that fails is passed to the AI with the screen. For a multi-step saved
  action the AI is told which step failed, does only that one, then resumes the rest the fast way.
  Commands queued after it wait and are done by the AI.
- Screen read waits and settle times shortened; noise cut-offs no longer stall a task or repeat a tap/send.
- Saying just "stop" / "vani stop" / "ruko" / "bas" halts the remaining steps.
- Files: assistant/Triggers.kt, Skills.kt, InstantDriver.kt, new InstantSteps.kt, GeminiLiveToolsSchema.json, InstantStepsTest.kt.

## Limits
- A command said after a search or an AI task in the same sentence is left to the AI, to keep the order.
- 50 ms is the silence wait, not the total delay: network and model time still add to it.
- A pause mid-sentence can end your turn early.
- 600 ms may send slow-loading screens to the AI more often.
- If the session shows "retrying without fast turn-taking", Google refused the 50 ms setting.
- Not built or tried on a phone here.
