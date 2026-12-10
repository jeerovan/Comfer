package com.jeerovan.comfer.journals

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

class JournalTimestampTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun cardUsesViewingZoneWhileKeepingTheSavedJournalDay() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".notificationtest"))
        val local = ZoneId.systemDefault()
        val now = Instant.now()
        val localTime = now.atZone(local)
        val source = if (localTime.offset.totalSeconds >= 0) ZoneOffset.ofHours(-10) else ZoneOffset.ofHours(12)
        val entry = JournalEntry(day = localTime.toLocalDate().toEpochDay(), zone = source.id,
            createdAt = now.toEpochMilli(), text = "QA Journal timezone")
        val dao = JournalDatabase.get(context).dao()
        runBlocking { dao.insert(entry) }
        try {
            ActivityScenario.launch(JournalActivity::class.java).use {
                val tag = "journal-time-" + entry.id
                ui.waitUntil(30000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithTag(tag).assertTextEquals(localTime.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)))
                check(runBlocking { dao.entry(entry.id) } == entry)
            }
        } finally { runBlocking { dao.update(entry.copy(deletedAt=now.toEpochMilli())); dao.purge(entry.id,entry.revision) } }
    }
}
