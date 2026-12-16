package com.vani.app.executor

/** Pure helpers (no Android) for telling "the file manager" apart from an app called Files. Unit-tested. */
object FileNames {
    /**
     * "open file manager", "file manager", "my files", "show the file manager popup", "file manager kholo", "open files please".
     * These always mean Vani's own file manager sheet, never an app on the phone with a similar name.
     */
    val MANAGER_RX = Regex(
        """^(?:please |can you |could you )?(?:(?:open|show|launch|start|run|bring up|pull up) )?(?:the |my )?(?:file manager|file explorer|files|file overlay|file sheet|files sheet|file window)(?: pop ?up| sheet| window| overlay| panel)?(?: app)?(?: (?:kholo|khol do|khol|open|please))?$""",
        RegexOption.IGNORE_CASE
    )

    fun isManager(s: String): Boolean = MANAGER_RX.matches(s.trim().trim('.', '!', '?').replace(Regex("\\s+"), " "))
}
