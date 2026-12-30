package com.notice.android.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.data.NoticeRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

const val COLLAPSE_LINES = 5

enum class Organize { CONV, FLAT }
enum class ThemeMode { LIGHT, DARK, SYSTEM }
enum class FilterMode { ALL, UNREAD }

data class SessionItem(
    val topic: String, val title: String, val content: String,
    val timestamp: Long, val hasUnread: Boolean,
    /** 该会话的精确未读条数(isRead=false 且 !isOutgoing);[hasUnread] = unreadCount > 0。 */
    val unreadCount: Int = 0,
)

/**
 * 按 topic 分组 → 每组最后一条(时间最大)做摘要,按组内最新消息 `timestamp` 降序排列
 * (最新会话在前);组内仍取时间最大的一条做摘要。
 *
 * 单次 O(N) 遍历同时统计:每组最新行 + 每组未读条数(未读 = isRead=false 且 !isOutgoing)。
 * [SessionItem.hasUnread] 保留为 `unreadCount > 0` 的派生值(既有过滤/接线不变),
 * [SessionItem.unreadCount] 供角标显示精确数字。
 */
fun groupSessions(items: List<NoticeMessageEntity>): List<SessionItem> {
    val lastByTopic = LinkedHashMap<String, NoticeMessageEntity>()
    val unreadByTopic = HashMap<String, Int>()
    for (m in items) {
        val cur = lastByTopic[m.topic]
        if (cur == null || m.timestamp > cur.timestamp) lastByTopic[m.topic] = m
        if (!m.isRead && !m.isOutgoing) {
            unreadByTopic[m.topic] = (unreadByTopic[m.topic] ?: 0) + 1
        }
    }
    return lastByTopic.values
        .map { m ->
            val unreadCount = unreadByTopic[m.topic] ?: 0
            SessionItem(m.topic, m.title, m.content, m.timestamp, unreadCount > 0, unreadCount)
        }
        .sortedByDescending { it.timestamp }
}

/** 单列表未读过滤。 */
fun filterUnread(items: List<NoticeMessageEntity>): List<NoticeMessageEntity> =
    items.filter { !it.isRead && !it.isOutgoing }

/** 会话列表过滤(全部/未读)。 */
fun sessionsFilter(items: List<SessionItem>, mode: FilterMode): List<SessionItem> =
    if (mode == FilterMode.ALL) items else items.filter { it.hasUnread || it.unreadCount > 0 }

/** 折叠判定(近似;精确 clamp 在 View 层)。 */
fun shouldCollapse(content: String, maxLines: Int = COLLAPSE_LINES): Boolean =
    content.count { it == '\n' } >= maxLines || content.length > 200

class NoticeViewModel(
    application: Application,
    private val repository: NoticeRepository,
    private val configStore: NoticeConfigStore,
) : AndroidViewModel(application) {

    private val _organize = MutableStateFlow(Organize.CONV)
    val organize: StateFlow<Organize> = _organize.asStateFlow()
    private val _theme = MutableStateFlow(ThemeMode.SYSTEM)
    val theme: StateFlow<ThemeMode> = _theme.asStateFlow()
    private val _filter = MutableStateFlow(FilterMode.ALL)
    val filter: StateFlow<FilterMode> = _filter.asStateFlow()

    val messages: StateFlow<List<NoticeMessageEntity>> = repository.messages
    val sessions: StateFlow<List<SessionItem>> = combine(repository.messages, _filter) { msgs, f ->
        sessionsFilter(groupSessions(msgs), f)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val connection = repository.connection
    val unread = repository.unread

    fun setOrganize(o: Organize) { _organize.value = o }
    fun setTheme(t: ThemeMode) { _theme.value = t }
    fun setFilter(f: FilterMode) { _filter.value = f }

    fun sendTo(topic: String, content: String): Job = viewModelScope.launch { repository.sendReplyTo(topic, content) }
    fun sendReply(content: String, filter: String): Job = viewModelScope.launch { repository.sendReply(content, filter) }

    /**
     * 带反馈发送(整支评审 I-B):发送完成后在主线程回调 [onResult](repository.sendReplyTo 的
     * Result;成功 = 发布已发起并本地入库,失败 = 主题非法或发布异常,不抛异常冒泡)。
     * 供 UI 依据结果决定是否清空输入框 / 弹失败提示,避免「发送失败仍清空输入」的静默丢消息。
     */
    fun sendToWithFeedback(topic: String, content: String, onResult: (Result<Unit>) -> Unit): Job =
        viewModelScope.launch { onResult(repository.sendReplyTo(topic, content)) }

    fun openConversation(topic: String) { viewModelScope.launch { repository.markTopicRead(topic) } }
    fun openMessage(id: String) { viewModelScope.launch { repository.markRead(id) } }

    /** 删除单条/多选(墓碑 + 删行由仓库的 DAO 事务完成;UI 不感知墓碑)。 */
    fun deleteMessages(ids: List<String>) { viewModelScope.launch { repository.deleteMessages(ids) } }

    /** 清空某个会话(topic)。 */
    fun clearTopic(topic: String) { viewModelScope.launch { repository.clearTopic(topic) } }

    fun clearAll() { viewModelScope.launch { repository.clearAll() } }

    companion object {
        fun factory(app: Application, repo: NoticeRepository, cfg: NoticeConfigStore) =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = NoticeViewModel(app, repo, cfg) as T
            }
    }
}
