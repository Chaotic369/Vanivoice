# Conflict call-outs (people + apps) and stronger echo / noise cancelling

## Conflict call-outs
- Two or more people match a name ("Raj" -> Raj Kumar, Raj Sharma; or two contacts both called "Amit"):
  call, whatsapp_message, send_media, telegram_message and send_sms now stop and say AMBIGUOUS. Vani asks which one
  (telling same-name people apart by the last digits of the number) and what to call each one from now on.
  The answer is saved with `name_contacts` ("Raj office=9876543210; Raj home=9123456780").
  Before, it silently took the first match from the phone's contacts.
- Saved names work at once, also in local / instant mode ("call raj office" runs with no AI). The bare "raj" keeps asking.
  Vani is told the saved names and to use them when it speaks. `forget_contact_name` removes one.
- Two apps with the same name (e.g. two "YouTube" apps): launch_app now asks which one (built in / installed later).
  Package names are in the message for Vani only; it says them only if you ask (find_apps lists them).
  After you choose it calls save_app_name, so it never asks again. Before, exact same-name apps opened the first one.
- Older typed path (Controller) refuses to guess between same-name contacts too.

## Echo and noise
- Found: the phone's echo canceller / noise suppressor were created but never kept, so Android can release them
  silently. New MicFx holds them for the whole recording and releases them at the end (Gemini Live mic, CloudEar, GaplessEar).
- New MicCleaner on top (software): rumble filter (~90 Hz), noise gate that follows the room's noise level, and a
  residual-echo gate whose bar goes up while Vani's own voice is playing. Quiet frames are turned down (not cut);
  clear speech and a loud interruption pass unchanged.
- Level: off / normal / strong (default strong). Voice or typed setting: "noise cancellation off / normal / strong".
  Applies the next time the mic opens. Log tag VaniMic shows what the phone's effects did.

## Files
New: assistant/Conflicts.kt, assistant/MicFx.kt, tests ConflictsTest.kt, MicCleanerTest.kt.
Changed: Triggers.kt, ContactBook.kt, Messaging.kt, Controller.kt, CloudEar.kt, GaplessEar.kt, CardSpec.kt, VaniApp.kt.

## Limits
- Not built or run on a phone here (no Android SDK). The pure logic (Conflicts, MicCleaner) was compiled and its 18 tests pass;
  the other edited files were only syntax-checked.
- The gate numbers in MicCleaner are first guesses. If it clips quiet speech or still hears echo, tune the constants
  (0.006 / 3.5 / 0.20 for strong) or use "normal".
- Same-name apps that are system duplicates (e.g. two "Settings") will now also ask once.
