package com.jeerovan.comfer

import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskCollectionTest {
    @Test fun existingCustomNameWinsWithoutTimesAndRecordedRenamesWinByTime() {
        val original = com.jeerovan.comfer.tasks.TaskList("tasks","Tasks")
        val work = original.copy(name="Work")
        val plans = original.copy(name="Plans")
        org.junit.Assert.assertEquals(work, original.mergeName(work))
        org.junit.Assert.assertEquals(work, work.mergeName(original))
        org.junit.Assert.assertEquals(plans, work.mergeName(plans))
        val earlier = plans.copy(renameMicros=100, renameId=java.util.UUID.randomUUID().toString())
        val later = original.copy(renameMicros=200, renameId=java.util.UUID.randomUUID().toString())
        org.junit.Assert.assertEquals(later, earlier.mergeName(later))
        org.junit.Assert.assertEquals(later, later.mergeName(earlier))
        org.junit.Assert.assertEquals(later, later.mergeName(work))
        org.junit.Assert.assertEquals(later, work.mergeName(later))
    }

    @Test fun validateListBeforeAcceptingItsTaskReferences() {
        fun parents(id: String, name: String) = taskCollectionParents(
            "task-list",
            JSONObject().put("version", 1).put("id", id).put("name", name),
            ByteArray(32),
        )
        val limit = "🌿".repeat(100)
        assertTrue(parents("a".repeat(256), limit).isEmpty())
        assertTrue(parents("tasks", "Tasks").isEmpty())
        for ((id, name) in listOf(
            "work" to limit + "x", " " to "Work", "a".repeat(257) to "Work", "work" to "  ",
        )) {
            assertThrows(IllegalArgumentException::class.java) { parents(id, name) }
        }
    }
}
