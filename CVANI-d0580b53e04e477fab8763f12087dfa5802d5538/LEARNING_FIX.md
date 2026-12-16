# Better teaching and rules

## Teaching (learn it once, do it right)
- `SkillLint` (new): the moment a skill is saved it is judged. FIX = will break later (taps a bare screen position, taps the same thing twice in a row, most steps have no check that they worked). NOTE = good to know (label with numbers, fixed typed text, very long). The result is part of what `save_skill` returns, so the AI tells the user right away and offers to teach it again, instead of the skill failing later.
- `SkillTidy` (new, used by `SkillCompiler.compact`): scrolls that cancel each other and repeated identical "wait until" steps are removed before saving.
- `PhraseLearn` + `SkillEngine.learnPhrase` (new): when a skill runs correctly for a sentence it does not know yet, those words become another phrase of the skill, so next time it starts with no model call. Skills that are flagged or disabled never learn; sentences with numbers, input values, several jobs ("and", "then") or only filler are never learned; max 12 phrases.

## Rules (the phone enforces them, not just the AI)
- `RuleGuard.compile` understands many more spoken forms: "when X appears/pops up/shows up, tap/press/click/select Y", "... close/dismiss/skip it", "always tap Y when X appears", Hinglish "jab X dikhai de/khule to Y dabao/tap kar do", quoted button names.
- `RuleGuard.verdict` (new): `remember_rule` now answers honestly "Enforced: ..." or "NOT enforced by the phone: ..." so the AI can tell the user and suggest the form the phone can enforce.
- `RuleGuard.contradicts` (new): "never open X in Chrome" followed by "always open X in Chrome" now replaces the old rule, so two opposite rules never stay in force together.
- `ScreenRules.match`: the screen text must match as whole words ("ON ok" no longer fires on "Book" or "Cookies").

## Tests
New: `TeachingTests`, `RuleTeachingTests`, `ScreenRulesWholeWordTest`.
Run on a JVM with Kotlin 2.0.21 (pure parts only): TeachingTests, RuleTeachingTests, ScreenRulesTest, ScreenRulesWholeWordTest, MediaRulesTest, HumanGestureTest all pass.
Not compiled here: the Android-dependent edits in `Skills.kt`, `Triggers.kt`, `Settings.kt` (small, reviewed by diff). Run `./gradlew testPersonalDebugUnitTest` before shipping.
