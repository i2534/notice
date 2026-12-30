package com.notice.android.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 附件入口隐藏守卫(2026-09-15 决策,见 client/AGENTS.md §11):
 * 媒体/语音能力延后到独立里程碑,"＋" 按钮必须在**所有场景**置 gone、附件托盘恒收起。
 *
 * 本用例分别 inflate 三处承载发送栏的布局,钉住 addBtn + attachTray 的 visibility:
 *  - activity_main.xml(主界面列表页);
 *  - fragment_message_detail.xml(消息详情页回复栏,即用户报缺陷的位置);
 *  - view_conversation_detail.xml(会话详情视图)。
 *
 * 只要有人删掉任一 `android:visibility="gone"`,对应断言必须变红 —— 这是防止
 * "+ 又被放出来"的牙。恢复意图时(见各布局上方注释)应同步删除/改写本用例。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AttachEntryHiddenTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(layout: Int): View = LayoutInflater.from(ctx).inflate(layout, null, false)

    /** 断言某 id 的视图 is GONE,失败信息直接指向 AGENTS.md §11 的全场景隐藏要求。 */
    private fun assertHidden(root: View, id: Int, label: String) {
        val v = root.findViewById<View>(id)
        assertEquals(
            "附件入口必须在所有场景隐藏(AGENTS.md §11):" + label + " 应为 View.GONE,实际 " + v.visibility,
            View.GONE,
            v.visibility,
        )
    }

    @Test
    fun mainLayoutHidesAddEntryAndTray() {
        val root = inflate(R.layout.activity_main)
        assertHidden(root, R.id.addBtn, "activity_main.xml 的 addBtn")
        assertHidden(root, R.id.attachTray, "activity_main.xml 的 attachTray")
    }

    @Test
    fun messageDetailLayoutHidesAddEntryAndTray() {
        val root = inflate(R.layout.fragment_message_detail)
        assertHidden(root, R.id.detailMimeAddBtn, "fragment_message_detail.xml 的 detailMimeAddBtn")
        assertHidden(root, R.id.detailMimeAttachTray, "fragment_message_detail.xml 的 detailMimeAttachTray")
    }

    @Test
    fun conversationDetailLayoutHidesAddEntryAndTray() {
        val root = inflate(R.layout.view_conversation_detail)
        assertHidden(root, R.id.detailAddBtn, "view_conversation_detail.xml 的 detailAddBtn")
        assertHidden(root, R.id.detailAttachTray, "view_conversation_detail.xml 的 detailAttachTray")
    }
}
