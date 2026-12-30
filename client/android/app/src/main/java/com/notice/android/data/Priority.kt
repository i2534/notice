package com.notice.android.data

/**
 * 消息档位(spec §3.1):发送方用 `extra.priority` 标注重要性。
 * 纯 Kotlin(不 import Android),可在 JVM 上直测。
 */
enum class Priority { NORMAL, IMPORTANT, URGENT }

/**
 * 解析三态:**缺键** / **契约内**(已归一)/ **契约外**。
 * 契约外值必须与"没给档位"可区分 —— 前者要打点 `unknown priority=<raw>`,后者不打。
 */
sealed interface PriorityParse {
    /** 缺键或空值(含全空白)。 */
    data object Absent : PriorityParse

    /** 契约内的档位(已归一成主值)。 */
    data class Known(val priority: Priority) : PriorityParse

    /** 契约外的原始值(**原样**带回,只用于打点,绝不升格)。 */
    data class Unknown(val raw: String) : PriorityParse
}

/** 载荷键(spec §3.1;R1 若改名,改这一处)。 */
const val EXTRA_PRIORITY = "priority"

/** 别名表:ASCII 主值 + 中文别名。归一 = `trim().lowercase()`。 */
private val ALIASES: Map<String, Priority> = mapOf(
    "normal" to Priority.NORMAL,
    "常规" to Priority.NORMAL,
    "important" to Priority.IMPORTANT,
    "重要" to Priority.IMPORTANT,
    "urgent" to Priority.URGENT,
    "加急" to Priority.URGENT,
)

/** 解析单个载荷值:大小写/空白不敏感;契约外值返回 [PriorityParse.Unknown](**不**别名映射 `info/warn/error`)。 */
fun parsePriority(raw: String?): PriorityParse {
    val normalized = raw?.trim()?.lowercase()
    if (normalized.isNullOrEmpty()) return PriorityParse.Absent
    return ALIASES[normalized]?.let { PriorityParse.Known(it) } ?: PriorityParse.Unknown(raw)
}

/** 从 `extra` 取档位:缺键/空值/契约外值都返回 `null`(契约外值由调用方按 [parsePriority] 另行打点)。 */
fun priorityOf(extra: Map<String, String>): Priority? =
    (parsePriority(extra[EXTRA_PRIORITY]) as? PriorityParse.Known)?.priority

/** 严重度:单调序,门槛判定退化成一次比较(spec §3.1 理由 4)。 */
fun severityOf(priority: Priority): Int = priority.ordinal

/** 是否达到提醒门槛;`null`(无档位)**永不提醒** —— 门槛=常规也不例外。 */
fun meetsReminderThreshold(priority: Priority?, threshold: Priority): Boolean =
    priority != null && severityOf(priority) >= severityOf(threshold)

/** 门槛展开成 SQL `IN (:allowed)` 用的集合;与 [meetsReminderThreshold] **同源**,不得各写一份。 */
fun allowedPriorities(threshold: Priority): List<String> =
    Priority.values().filter { meetsReminderThreshold(it, threshold) }.map { it.name.lowercase() }
