package com.notice.android.service

import android.app.job.JobScheduler
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * 第二唤醒路径(R12 F2/F6)的 JVM 单测:
 * - `KeepAliveJobService` 的 manifest 契约(只允许系统绑定);
 * - job 醒来后的动作分派(能起 FGS 走保活,否则退化为仅补洞);
 * - `scheduleJob` 真的注册出 15min 周期、持久化的 job。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KeepAliveJobTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun jobServiceIsBoundOnlyToTheSystem() {
        // 本任务新建的 service 必须在 manifest 注册,且只允许系统绑定(BIND_JOB_SERVICE)
        val doc = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml"))
        val nodes = doc.getElementsByTagName("service")
        val svc = (0 until nodes.length).map { nodes.item(it) as Element }
            .firstOrNull {
                it.getAttributeNS("http://schemas.android.com/apk/res/android", "name") == ".service.KeepAliveJobService"
            }
        assertNotNull("必须在 manifest 声明 KeepAliveJobService", svc)
        assertEquals("false", svc!!.getAttributeNS("http://schemas.android.com/apk/res/android", "exported"))
        assertEquals(
            "android.permission.BIND_JOB_SERVICE",
            svc.getAttributeNS("http://schemas.android.com/apk/res/android", "permission"),
        )
    }

    @Test
    fun jobActionFallsBackToBackfillWhenFgsStartIsRejected() {
        assertEquals(KeepAliveScheduler.JobAction.KEEPALIVE, KeepAliveScheduler.jobActionFor(fgsStarted = true))
        assertEquals(KeepAliveScheduler.JobAction.BACKFILL_ONLY, KeepAliveScheduler.jobActionFor(fgsStarted = false))
    }

    @Test
    fun registersPersistedPeriodicJob() {
        KeepAliveScheduler.scheduleJob(ctx)
        val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        // 注意:Robolectric 4.10.3 的 `allPendingJobs` 是 protected ⇒ 用 public 的 getPendingJob(id)
        val job = shadowOf(js).getPendingJob(KeepAliveScheduler.JOB_ID_KEEP_ALIVE)
        assertNotNull("必须有 1 个保活 job", job)
        assertTrue("job 必须持久化(重启后仍在)", job.isPersisted)
        assertEquals(15 * 60 * 1000L, job.intervalMillis)
        assertNotNull(job.service)
    }
}
