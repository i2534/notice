package com.notice.android.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 服务类型契约:必须 remoteMessaging(AOSP:`remoteMessaging` 既无 6h 预算,也不受 BOOT_COMPLETED 限制)、
 * 且不再声明 dataSync。用 DOM 解析**结构化**断言属性挂在正确的 <service> 上(String.contains 分不清注释/声明)。
 */
class FgsTypeContractTest {

    private val doc = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml"))

    private fun services(): List<Element> {
        val nodes = doc.getElementsByTagName("service")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.attr(name: String): String? =
        getAttributeNS("http://schemas.android.com/apk/res/android", name)

    @Test
    fun noticeServiceDeclaresRemoteMessagingOnly() {
        val svc = services().firstOrNull { it.attr("name") == ".service.NoticeService" }
        assertNotNull("必须声明 NoticeService", svc)
        assertEquals("remoteMessaging", svc!!.attr("foregroundServiceType"))
        assertFalse(
            "不得再声明 dataSync",
            services().any { (it.attr("foregroundServiceType") ?: "").contains("dataSync") },
        )
    }

    @Test
    fun manifestRequestsRemoteMessagingPermissionNotDataSync() {
        val text = File("src/main/AndroidManifest.xml").readText()
        assertTrue(text.contains("android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING"))
        assertFalse(text.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"))
    }
}
