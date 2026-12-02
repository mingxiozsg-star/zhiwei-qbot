package com.zhiwei.qbot.bot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 全局运行状态，UI 直接订阅，不需要在界面里再维护一套连接逻辑。
 *
 * 两套订阅方式各有用途：
 * - [snap] 给 Compose 用，collectAsState 天生跟着重组；
 * - [addListener] 给悬浮窗这类纯 View 用。StateFlow 只有 value / collect，
 *   没有 addListener，View 层没有生命周期去挂协程，所以这里额外提供一份回调。
 */
object Runtime {

    enum class State { STOPPED, CONNECTING, ONLINE, RECONNECTING, ERROR }

    data class Snapshot(
        val state: State = State.STOPPED,
        val detail: String = "未启动",
        val since: Long = 0L,
        val received: Int = 0,
        val sent: Int = 0,
        val fails: Int = 0,
        val gateway: String = "",
        val botName: String = ""
    )

    private val _snap = MutableStateFlow(Snapshot())
    val snap: StateFlow<Snapshot> = _snap

    /** 悬浮窗等非 Compose 订阅者。CopyOnWrite 避免遍历中被增删 */
    private val listeners = CopyOnWriteArraySet<(Snapshot) -> Unit>()

    /**
     * 注册状态变更回调，返回注销句柄。
     * 回调在写状态的线程上同步触发，View 侧必须自己 post 回主线程。
     */
    fun addListener(l: (Snapshot) -> Unit): () -> Unit {
        listeners.add(l)
        return { listeners.remove(l) }
    }

    private fun emit(next: Snapshot) {
        _snap.value = next
        if (listeners.isEmpty()) return
        listeners.forEach { runCatching { it(next) } }
    }

    @Synchronized
    fun setState(state: State, detail: String) {
        val old = _snap.value
        emit(
            old.copy(
                state = state,
                detail = detail,
                since = if (state == old.state) old.since else System.currentTimeMillis()
            )
        )
    }

    @Synchronized
    fun connected(gateway: String) {
        val old = _snap.value
        emit(
            old.copy(
                state = State.ONLINE,
                detail = "已连接",
                since = System.currentTimeMillis(),
                gateway = gateway
            )
        )
    }

    @Synchronized
    fun botName(name: String) {
        emit(_snap.value.copy(botName = name))
    }

    @Synchronized
    fun received() {
        emit(_snap.value.copy(received = _snap.value.received + 1))
    }

    @Synchronized
    fun sent(count: Int = 1) {
        emit(_snap.value.copy(sent = _snap.value.sent + count))
    }

    @Synchronized
    fun fail() {
        emit(_snap.value.copy(fails = _snap.value.fails + 1))
    }

    @Synchronized
    fun stop() {
        emit(Snapshot())
    }
}
