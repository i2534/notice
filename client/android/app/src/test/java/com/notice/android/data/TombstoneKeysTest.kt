package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [TombstoneKeys] 的纯函数单测(无 Android/Room 依赖,纯 JVM)。
 *
 * 覆盖:行 id → 墓碑键的两条 id 分支与 fp 兜底分支(fp 键不得截断),
 * 以及 [TombstoneKeys.decide] 的 id / id-reuse / fp 三态与「先判 id、id-reuse 短路」优先级、
 * [TombstoneKeys.logLine] 的日志口径(id 维带键值、fp 维绝不带值)。
 */
class TombstoneKeysTest {

    private val now = 1_700_000_000_000L
    private val msgFp = "notice/test|hello"

    private fun rows(rowId: String, fingerprint: String = msgFp): List<DeletedMsgEntity> =
        TombstoneKeys.of(rowId, fingerprint, now)

    /** 撞号派生主键 `<id>#<ts>` ⇒ 取 `#` 前的服务端 id 作 id 键(派生口径见 MessageDao.newestNumericId 的注释)。 */
    @Test
    fun idWithTimestampYieldsIdKeyOfLeadingNumber() {
        val out = rows("123#1700000000")

        assertEquals(1, out.size)
        val row = out.single()
        assertEquals(TombstoneKeys.KIND_ID, row.keyKind)
        assertEquals("123", row.keyValue)
        assertEquals(msgFp, row.fp)
        assertEquals(now, row.deletedAt)
    }

    /** 纯数字 id ⇒ 整串作 id 键,fp 列写入删除时的指纹(供 id 复用自校验)。 */
    @Test
    fun numericIdYieldsIdKeyWithFingerprintRecorded() {
        val out = rows("123")

        assertEquals(1, out.size)
        val row = out.single()
        assertEquals(TombstoneKeys.KIND_ID, row.keyKind)
        assertEquals("123", row.keyValue)
        assertEquals(msgFp, row.fp)
        assertEquals(now, row.deletedAt)
    }

    /** 本机发出的 `local-<now>` 没有稳定服务端 id ⇒ 退化为 fp 键,且 fp 列必须为 null(不被误当自校验依据)。 */
    @Test
    fun localIdFallsBackToFingerprintKey() {
        val out = rows("local-1700000000123")

        assertEquals(1, out.size)
        val row = out.single()
        assertEquals(TombstoneKeys.KIND_FP, row.keyKind)
        assertEquals(msgFp, row.keyValue)
        assertNull(row.fp)
        assertEquals(now, row.deletedAt)
    }

    /**
     * 指纹兜底 id(消息无 id 时用指纹当 id)内容里带 `#`:`^\d+#\d+$` 不匹配 ⇒ 走 fp 键,
     * 且键值必须是**整串**,不得在 `#` 处截断(截断后与派生主键语义混淆,且永远匹配不到原消息)。
     */
    @Test
    fun fingerprintLikeIdWithHashIsNotTruncated() {
        val fallbackId = "notice/x|修复 #123"
        val out = rows(fallbackId, fallbackId)

        assertEquals(1, out.size)
        val row = out.single()
        assertEquals(TombstoneKeys.KIND_FP, row.keyKind)
        assertEquals(fallbackId, row.keyValue)
        assertNull(row.fp)
    }

    // ---------------- decide:先判 id,再判 fp ----------------

    private fun tombstone(kind: String, value: String, fpValue: String?) =
        DeletedMsgEntity(keyKind = kind, keyValue = value, fp = fpValue, deletedAt = now)

    /** 同 id 且指纹一致 ⇒ 就是被删的那条 ⇒ 命中 id 键。 */
    @Test
    fun decideHitsIdWhenFingerprintMatches() {
        val hit = TombstoneKeys.decide(
            incomingFp = msgFp,
            idRow = tombstone(TombstoneKeys.KIND_ID, "123", msgFp),
            fpRow = null,
        )

        assertEquals(TombstoneKeys.Hit(TombstoneKeys.KIND_ID, "123"), hit)
    }

    /** 同 id 但指纹不同 = 服务端 id 复用/回退后的**另一条**消息 ⇒ 必须放行(判 id-reuse,不是 id)。 */
    @Test
    fun decideHitsIdReuseWhenFingerprintDiffers() {
        val hit = TombstoneKeys.decide(
            incomingFp = "notice/test|brand new",
            idRow = tombstone(TombstoneKeys.KIND_ID, "123", msgFp),
            fpRow = null,
        )

        assertEquals(TombstoneKeys.Hit(TombstoneKeys.KIND_ID_REUSE, "123"), hit)
    }

    /** id 键存活时**短路**:即使 fp 键也命中,仍按 id 维判定(id-reuse 不得被 fp 命中改回「已删」)。 */
    @Test
    fun decideIdReuseShortCircuitsBeforeFingerprintRow() {
        val hit = TombstoneKeys.decide(
            incomingFp = "notice/test|brand new",
            idRow = tombstone(TombstoneKeys.KIND_ID, "123", msgFp),
            fpRow = tombstone(TombstoneKeys.KIND_FP, "notice/test|brand new", null),
        )

        assertEquals(TombstoneKeys.Hit(TombstoneKeys.KIND_ID_REUSE, "123"), hit)
    }

    /** 同 id 同指纹时 fp 键命中也不改判:仍是 id(id 维优先)。 */
    @Test
    fun decideIdWinsOverFingerprintRow() {
        val hit = TombstoneKeys.decide(
            incomingFp = msgFp,
            idRow = tombstone(TombstoneKeys.KIND_ID, "123", msgFp),
            fpRow = tombstone(TombstoneKeys.KIND_FP, msgFp, null),
        )

        assertEquals(TombstoneKeys.Hit(TombstoneKeys.KIND_ID, "123"), hit)
    }

    /** 无 id 键、有 fp 键 ⇒ 命中 fp(本机发送行/fp 兜底行的删除只靠指纹拦)。 */
    @Test
    fun decideHitsFingerprintWhenNoIdRow() {
        val hit = TombstoneKeys.decide(
            incomingFp = msgFp,
            idRow = null,
            fpRow = tombstone(TombstoneKeys.KIND_FP, msgFp, null),
        )

        assertEquals(TombstoneKeys.Hit(TombstoneKeys.KIND_FP, msgFp), hit)
    }

    /** 两维都没命中 ⇒ null(放行入库)。 */
    @Test
    fun decideNullWhenNothingMatches() {
        assertNull(TombstoneKeys.decide(incomingFp = msgFp, idRow = null, fpRow = null))
    }

    // ---------------- logLine:打点口径(spec §5)只此一处 ----------------

    /**
     * F2:id 维命中必须带**可定位的键值**,id 复用必须带 `id=`,补洞侧加 `backfill ` 前缀。
     * (只断言"有 skip=" 的写法看不出删的是哪一条,定位无从谈起。)
     */
    @Test
    fun logLineCarriesKeyValueForIdDimension() {
        assertEquals(
            "skip=id:123",
            TombstoneKeys.logLine(TombstoneKeys.Hit(TombstoneKeys.KIND_ID, "123")),
        )
        assertEquals(
            "id-reuse id=123",
            TombstoneKeys.logLine(TombstoneKeys.Hit(TombstoneKeys.KIND_ID_REUSE, "123")),
        )
        assertEquals(
            "backfill skip=id:123",
            TombstoneKeys.logLine(TombstoneKeys.Hit(TombstoneKeys.KIND_ID, "123"), backfill = true),
        )
        assertEquals(
            "backfill id-reuse id=123",
            TombstoneKeys.logLine(TombstoneKeys.Hit(TombstoneKeys.KIND_ID_REUSE, "123"), backfill = true),
        )
    }

    /**
     * F2 的另一半(**隐私红线**):fp 维的值 = `topic|content` 指纹 = 整篇正文 ⇒ 日志行**绝不能**带值。
     * 未修复前若把 `Hit.value` 直接打印,删一条 240KB 正文的消息就等于把正文写进日志。
     */
    @Test
    fun logLineNeverPrintsFingerprintValue() {
        val hit = TombstoneKeys.Hit(TombstoneKeys.KIND_FP, msgFp)
        assertEquals("fp 维只报维度", "skip=fp", TombstoneKeys.logLine(hit))
        assertEquals("补洞前缀照加", "backfill skip=fp", TombstoneKeys.logLine(hit, backfill = true))
        assertFalse(
            "fp 维日志不得包含指纹(正文):" + TombstoneKeys.logLine(hit),
            TombstoneKeys.logLine(hit).contains(msgFp),
        )
    }
}
