package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Task 1(spec §3.1):档位解析/严重度/门槛的纯函数 —— 不 import 任何 Android 类。 */
class PriorityTest {

    @Test
    fun parsesMainValuesAndChineseAliases() {
        for (raw in listOf("normal", "NORMAL", " Normal ", "常规")) {
            assertEquals("raw=$raw", PriorityParse.Known(Priority.NORMAL), parsePriority(raw))
        }
        for (raw in listOf("important", "IMPORTANT", " important ", "重要")) {
            assertEquals("raw=$raw", PriorityParse.Known(Priority.IMPORTANT), parsePriority(raw))
        }
        for (raw in listOf("urgent", "Urgent", " urgent ", "加急")) {
            assertEquals("raw=$raw", PriorityParse.Known(Priority.URGENT), parsePriority(raw))
        }
    }

    @Test
    fun absentAndUnknownAreDistinguishable() {
        for (raw in listOf(null, "", "   ")) {
            assertEquals("raw=$raw", PriorityParse.Absent, parsePriority(raw))
        }
        // 契约外值:原样带回,不做别名映射(info/warn/error 不在支持集合内 ⇒ 不升格)
        for (raw in listOf("warn", "fatal", "importnat", "info", "critical", "INFO")) {
            assertEquals("raw=$raw", PriorityParse.Unknown(raw), parsePriority(raw))
        }
    }

    @Test
    fun unknownIsNotPromoted() {
        assertNull(priorityOf(emptyMap()))
        assertNull(priorityOf(mapOf("other" to "important")))
        assertNull("契约外值不得升格成 important", priorityOf(mapOf("priority" to "critical")))
        assertNull("空字符串按缺键处理", priorityOf(mapOf("priority" to "  ")))
        assertEquals(Priority.IMPORTANT, priorityOf(mapOf("priority" to "重要")))
    }

    @Test
    fun thresholdUsesSeverityOrder() {
        assertEquals(0, severityOf(Priority.NORMAL))
        assertEquals(1, severityOf(Priority.IMPORTANT))
        assertEquals(2, severityOf(Priority.URGENT))

        assertTrue(meetsReminderThreshold(Priority.NORMAL, Priority.NORMAL))
        assertFalse(meetsReminderThreshold(Priority.NORMAL, Priority.IMPORTANT))
        assertTrue(meetsReminderThreshold(Priority.IMPORTANT, Priority.IMPORTANT))
        assertTrue(meetsReminderThreshold(Priority.URGENT, Priority.IMPORTANT))
        assertTrue(meetsReminderThreshold(Priority.URGENT, Priority.URGENT))
        assertFalse(meetsReminderThreshold(Priority.IMPORTANT, Priority.URGENT))
        assertFalse("无档位永不提醒", meetsReminderThreshold(null, Priority.NORMAL))
    }

    @Test
    fun allowedSetExpandsByThreshold() {
        assertEquals(listOf("important", "urgent"), allowedPriorities(Priority.IMPORTANT))
        assertEquals(listOf("urgent"), allowedPriorities(Priority.URGENT))
        assertEquals(listOf("normal", "important", "urgent"), allowedPriorities(Priority.NORMAL))

        // 与门槛判定**同源**:集合里的每个值都过门槛,门槛外的每个值都不过 —— 防两处各写一份
        for (threshold in Priority.values()) {
            for (candidate in Priority.values()) {
                assertEquals(
                    "threshold=$threshold candidate=$candidate",
                    meetsReminderThreshold(candidate, threshold),
                    candidate.name.lowercase() in allowedPriorities(threshold),
                )
            }
        }
    }
}
