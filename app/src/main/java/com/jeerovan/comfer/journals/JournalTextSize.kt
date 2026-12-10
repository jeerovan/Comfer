package com.jeerovan.comfer.journals

internal class JournalTextTooLarge : IllegalArgumentException("Journal text must be 8 MiB or less.")

internal fun checkJournalTextSize(text: String) {
    val maxBytes = 8 * 1024 * 1024
    if (text.length <= maxBytes / 3) return
    if (text.length > maxBytes || text.toByteArray(Charsets.UTF_8).size > maxBytes) throw JournalTextTooLarge()
}
