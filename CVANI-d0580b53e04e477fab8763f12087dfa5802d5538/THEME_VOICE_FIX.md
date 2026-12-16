# Voice theme: overlay + blackout + app together, live; Home transcription under the orb

- "change theme to black / white / dark / light" now switches the Live overlay, the blackout screen and the app in one go, and also the timer, label and transcription colours. Works while blackout is on.
- "blackout theme white" still changes blackout only; "app theme black" app only.
- App screens reload as soon as a voice setting is saved (poll 1200 ms -> 250 ms, plus an immediate sync).
- Timer, label and transcription colours set by voice now also show on the app's Home timer and transcription.
- Window behind the page (status / nav bar areas) follows the Vani theme, not the phone's dark mode.
- Gemini Live tool set_theme_color: black/white/dark/light = whole theme; other colours = accent as before.
- Home: live transcription (#htx) moved directly under the orb. Other screens unchanged.

Files: assistant/Triggers.kt, assistant/InstantControls.kt, assistant/LocalLive.kt, ui/MainActivity.kt, assets/ui/index.html.
Not built or run on a phone here (no Android SDK): only the HTML script was syntax-checked.
