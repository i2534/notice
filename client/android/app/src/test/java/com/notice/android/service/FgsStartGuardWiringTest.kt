package com.notice.android.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * RF2:所有 FGS 启动点必须经 FgsStartGuard,漏一个就把崩溃留着。
 *
 * 两类守卫:
 * 1. [everyStartSiteGoesThroughTheGuard] —— **已知启动点清单**逐个断言(第 4 个 = Task 2 新增的
 *    [KeepAliveJobService],此前不在清单里,README/评审都点过这个盲区);
 * 2. [noSourceFileOutsideTheGuardCallsFgsStartApisDirectly] —— **目录级**兜底:将来新增第 5 个
 *    启动点、即便忘了补进清单,也会被挡住。
 */
class FgsStartGuardWiringTest {

    /** 已知 FGS 启动点(相对 `app/` 测试工作目录)。 */
    private val files = listOf(
        "src/main/java/com/notice/android/MainActivity.kt",
        "src/main/java/com/notice/android/receiver/BootReceiver.kt",
        "src/main/java/com/notice/android/service/KeepAliveScheduler.kt",
        "src/main/java/com/notice/android/service/KeepAliveJobService.kt",
    )

    /** 守卫自身是 `startForegroundService` / `startForeground` 的**唯一**合法调用点,目录级扫描必须豁免它。 */
    private val guardFile = "FgsStartGuard.kt"

    @Test
    fun everyStartSiteGoesThroughTheGuard() {
        for (f in files) {
            val src = File(f).readText()
            assertFalse("$f 不得再直接调用 startForegroundService", src.contains("ContextCompat.startForegroundService"))
            // 必须带左括号:`FgsStartGuard.startForegroundSafely` 也含子串 `FgsStartGuard.start`,
            // 旧写法会被它误满足 —— 而守卫入口本身绝不允许出现在启动点里。
            assertTrue("$f 必须经 FgsStartGuard.start(", src.contains("FgsStartGuard.start("))
        }
    }

    /**
     * 目录级保险:`src/main/java` 下除 [guardFile] 外任何 `.kt` 都不得直接触碰 FGS 启动 API。
     * 两个子串覆盖生产写法(`ContextCompat.startForegroundService(` / `ServiceCompat.startForeground(`),
     * 含注释里带括号的引用也会被拦下(宁可让人多看一眼)。
     */
    @Test
    fun noSourceFileOutsideTheGuardCallsFgsStartApisDirectly() {
        val offenders = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != guardFile }
            .filter { f ->
                val src = f.readText()
                src.contains("startForegroundService(") || src.contains(".startForeground(")
            }
            .map { it.path }
            .toList()
        assertTrue(
            "除 $guardFile 外不得直接调用 FGS 启动 API(违规文件: $offenders)",
            offenders.isEmpty(),
        )
    }
}
