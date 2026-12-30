package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 补洞响应解析(R10b,2026-09-25)守卫。
 *
 * **为什么必须挂 Robolectric**:`parseHistoryPage` 走 `org.json`,而 Android 单元测试里的
 * `org.json` 是 `android.jar` 的桩;本工程开了 `unitTests.isReturnDefaultValues = true`
 * (app/build.gradle.kts:122) ⇒ `JSONObject` 构造**不抛异常但也不解析**,
 * `optBoolean("success")` 恒 false ⇒ 外层 try/catch 把它吞成 null,用例必红(测不到真解析结果,但**不是**假绿)。
 * Robolectric 提供真实 Android 运行时实现,故本类不能用普通 JUnit。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeHistoryParseTest {

    @Test
    fun parseHistoryPageReadsClient() {
        val body = """
            {"success":true,"data":{"messages":[
              {"id":"1789000000","topic":"notice/test","title":"T","content":"C",
               "timestamp":"2026-09-25T10:40:00Z","client":"crons"}
            ],"has_more":false}}
        """.trimIndent()
        val page = parseHistoryPage(body)
        assertNotNull("合法响应必须解析成功", page)
        assertEquals(1, page!!.messages.size)
        assertEquals("crons", page.messages.single().client)
    }

    @Test
    fun parseHistoryPageToleratesMissingClient() {
        // 老记录没有 client 字段:服务端 omitempty 会整个省略该键 ⇒ 必须是 null,不能变成空串,
        // 也不能让整页解析失败(否则一条老消息会把整次补洞打成 null)。
        val body = """
            {"success":true,"data":{"messages":[
              {"id":"1789000001","topic":"notice/test","title":"T","content":"C",
               "timestamp":"2026-09-25T10:41:00Z"}
            ],"has_more":false}}
        """.trimIndent()
        val page = parseHistoryPage(body)
        assertNotNull("缺 client 的响应仍须解析成功", page)
        assertNull("缺字段必须是 null(而不是空串)", page!!.messages.single().client)
    }

    /**
     * R10b 的**落库半边**:解析对了但 toEntity 漏传 client,库里的行照样是 null
     * (三方复审 I1:只测解析会假绿)。故 toEntity 必须一并钉住 ——
     * 它已被提升为文件级 internal 扩展函数(Step 3 ③),单测可直接调用。
     */
    @Test
    fun toEntityCarriesClientIntoTheRow() {
        val row = HistoryMessage(
            id = "1789000002", topic = "notice/test", title = "T", content = "C",
            timestampMs = 1_700_000_000_000L, client = "crons",
        ).toEntity(fp = "notice/test|C")
        assertEquals("crons", row.client)
        assertEquals("补洞入库的一律非本机发出", false, row.isOutgoing)
    }

    // ---- Task 4:extra 透传 + 档位/未读起点落库 ----

    @Test
    fun historyPageParsesExtraPriorityAlias() {
        val body = """
            {"success":true,"data":{"messages":[
              {"id":"1789000003","topic":"notice/test","title":"T","content":"C",
               "timestamp":"2026-09-25T10:42:00Z","extra":{"priority":"重要"}}
            ],"has_more":false}}
        """.trimIndent()
        val page = parseHistoryPage(body)
        assertNotNull("带 extra 的响应必须解析成功", page)
        assertEquals(mapOf("priority" to "重要"), page!!.messages.single().extra)
    }

    @Test
    fun historyPageWithoutExtraKeepsNullPriority() {
        val body = """
            {"success":true,"data":{"messages":[
              {"id":"1789000004","topic":"notice/test","title":"T","content":"C",
               "timestamp":"2026-09-25T10:43:00Z"}
            ],"has_more":false}}
        """.trimIndent()
        val page = parseHistoryPage(body)
        assertNotNull(page)
        assertEquals(emptyMap<String, String>(), page!!.messages.single().extra)
        val row = page!!.messages.single().toEntity(fp = "notice/test|C", nowMs = 1_700_000_000_000L)
        assertNull("缺键 ⇒ priority null", row.priority)
    }

    @Test
    fun historyPageExtraNonObjectIsIgnored() {
        for (raw in listOf("123", "[]", "\"priority\"", "null")) {
            val body = """
                {"success":true,"data":{"messages":[
                  {"id":"1789000005","topic":"notice/test","title":"T","content":"C",
                   "timestamp":"2026-09-25T10:44:00Z","extra":$raw}
                ],"has_more":false}}
            """.trimIndent()
            val page = parseHistoryPage(body)
            assertNotNull("extra=$raw 不得让整页解析失败", page)
            assertEquals("extra=$raw 应被忽略成空表", emptyMap<String, String>(), page!!.messages.single().extra)
        }
    }

    @Test
    fun historyPageExtraNestedValueIsStringified() {
        val body = """
            {"success":true,"data":{"messages":[
              {"id":"1789000006","topic":"notice/test","title":"T","content":"C",
               "timestamp":"2026-09-25T10:45:00Z","extra":{"priority":{"level":"high"}}}
            ],"has_more":false}}
        """.trimIndent()
        val page = parseHistoryPage(body)!!
        val row = page.messages.single().toEntity(fp = "notice/test|C", nowMs = 1_700_000_000_000L)
        assertNull("嵌套值不是契约内档位 ⇒ 不得升格", row.priority)
    }

    @Test
    fun toEntityCarriesPriorityAndUnreadStart() {
        val row = HistoryMessage(
            id = "1789000007", topic = "notice/test", title = "T", content = "C",
            timestampMs = 1_700_000_000_000L, extra = mapOf("priority" to "important"),
        ).toEntity(fp = "notice/test|C", nowMs = 1_700_000_123_456L)
        assertEquals("档位归一后落库", "important", row.priority)
        assertEquals("未读起点取传入的入库时刻", 1_700_000_123_456L, row.firstUnreadAtMs)
    }
}
