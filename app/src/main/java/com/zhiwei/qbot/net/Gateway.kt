package com.zhiwei.qbot.net

import com.zhiwei.qbot.bot.Runtime
import com.zhiwei.qbot.core.Logs
import com.zhiwei.qbot.core.Prefs
import com.zhiwei.qbot.core.num
import com.zhiwei.qbot.core.obj
import com.zhiwei.qbot.core.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * QQ 官方机器人 WebSocket 网关。
 *
 * 稳定性策略：
 * 1. 心跳按服务端下发的 interval 发，op11 与任何下行帧都算 ACK；
 * 2. 独立看门狗：长时间收不到任何数据就强制重连（心跳协程死了也能兜住）；
 * 3. 断线指数退避（1/2/4/8/16/30 秒）带抖动，连续失败切备用网关；
 * 4. 只认「当前这把 socket」的回调，旧连接的 onFailure 不会把新连接踩掉；
 * 5. op7 / op9 单独处理，op9 自动刷新 token；续连失败自动回到全新鉴权。
 */
class Gateway(private val onDispatch: (String, JSONObject) -> Unit) {

    private companion object {
        /** 心跳间隔边界：服务端下发值异常时兜底，别让它大到几小时或小到打爆 */
        const val MIN_HEARTBEAT_MS = 5_000L
        const val MAX_HEARTBEAT_MS = 120_000L
        /** 连上后多久发第一拍。给 op10/READY 一点时间，但绝不依赖它 */
        const val HEARTBEAT_FIRST_DELAY_MS = 2_000L
        /** 同一时刻只允许一个重连在排队，避免多路回调把重连打成一串 */
        const val RECONNECT_MIN_GAP_MS = 800L
        /** 连上后等多久还没完成鉴权/续连，就判定这条连接不可用 */
        const val AUTH_GRACE_MS = 30_000L
    }

    private var scope: CoroutineScope? = null
    private var socket: WebSocket? = null
    private var hbJob: Job? = null
    private var watchJob: Job? = null
    /** 已排队的重连任务。新的一次重连必须把旧的顶掉，否则会堆出好几把 socket */
    private var reconnectJob: Job? = null
    /**
     * 事件分发队列。
     *
     * 为什么不是每个事件各起一个协程：那样虽然也能离开读线程，
     * 但事件顺序会被打乱（被动回复次数、指令优先级都依赖顺序）。
     * 这里用「无界队列 + 单消费者」：读线程只做 trySend（非阻塞），
     * 真正的处理串行在一条 IO 协程里，顺序与到达顺序一致。
     */
    @Volatile private var events = Channel<Pair<String, JSONObject>>(Channel.UNLIMITED)
    private var dispatchJob: Job? = null
    private val opening = AtomicBoolean(false)

    @Volatile private var running = false
    @Volatile private var lastSeq: Int = 0
    @Volatile private var lastAck: Long = 0L
    @Volatile private var currentUrl: String = ""
    @Volatile private var attempt: Int = 0
    @Volatile private var stopping = false
    @Volatile private var lastReconnectAt: Long = 0L
    @Volatile private var sessionId: String = ""
    @Volatile private var resumeUrl: String = ""
    @Volatile private var intervalMs: Long = 41_250L

    /**
     * 鉴权/续连是否已完成。
     *
     * 为什么需要这个标记：QQ 网关在 op2（鉴权）/ op6（续连）之前**不接受 op1 心跳**，
     * 未鉴权就发 op1 会被当作非法帧直接断开。
     * 旧代码的心跳只在 op10 之后启动，天然躲开了这段窗口；
     * 现在心跳常驻，就必须显式区分"连上了"和"认证好了"。
     */
    @Volatile private var ready = false

    fun isRunning(): Boolean = running

    fun start(host: CoroutineScope) {
        if (running) return
        scope = host
        running = true
        stopping = false
        attempt = 0
        lastSeq = 0
        ready = false
        // stop() 会关闭队列，重启时必须换一条新的，否则 trySend 全部失败、事件悄无声息地丢光
        events = Channel(Channel.UNLIMITED)
        lastAck = System.currentTimeMillis()
        open()
        // 心跳协程从这一刻起常驻，贯穿整个生命周期（包括所有重连），不再由 op10 决定生死
        ensureHeartbeat()
        // 事件消费者同样常驻：读线程只入队，处理串行在 IO 上
        startDispatcher()
        startWatchdog()
    }

    fun stop() {
        running = false
        stopping = true
        ready = false
        hbJob?.cancel()
        hbJob = null
        watchJob?.cancel()
        watchJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        // 消费者协程随 stop 退出：先把 running 置 false，再关闭队列让 for 循环结束
        events.close()
        dispatchJob?.cancel()
        dispatchJob = null
        runCatching { socket?.close(1000, "bye") }
        socket = null
        Runtime.setState(Runtime.State.STOPPED, "已停止")
        Logs.i("网关已断开")
    }

    private fun send(text: String): Boolean = runCatching {
        socket?.send(text) ?: false
    }.getOrDefault(false)

    private fun open() {
        if (!running) return
        val s = scope ?: return
        if (!opening.compareAndSet(false, true)) return
        s.launch(Dispatchers.IO) {
            try {
                Runtime.setState(
                    if (attempt == 0) Runtime.State.CONNECTING else Runtime.State.RECONNECTING,
                    if (attempt == 0) "正在获取网关…" else "第 $attempt 次重连…"
                )
                val cfg = Prefs.current
                val canResume = sessionId.isNotBlank() && lastSeq > 0 && resumeUrl.isNotBlank()
                val useBackup = !canResume && attempt >= 2 && cfg.backupGateway.isNotBlank()
                val url = when {
                    canResume -> resumeUrl
                    useBackup -> cfg.backupGateway.trim()
                    else -> QqApi.gatewayUrl()
                }
                if (url != currentUrl) {
                    Logs.i("线路[${if (canResume) "续连" else if (useBackup) "备用" else "主"}] $url")
                    currentUrl = url
                }
                val req = Request.Builder().url(url).build()
                // 新连接建立前清零鉴权状态：心跳据此判断"能不能发 op1"
                ready = false
                socket = Http.wsClient.newWebSocket(req, listener)
            } catch (e: Exception) {
                Logs.e("取网关失败：${e.message}")
                // 若这次重连被节流跳过（返回 false），说明没人接手，这里必须自己续上，
                // 否则一次失败就永久卡在"没有 socket、也没人重连"的状态。
                // 用新协程延后重试，不能在这里递归 open()——此刻 opening 还是 true，会被自己挡掉。
                if (!reconnect("取网关失败")) {
                    scope?.launch(Dispatchers.IO) {
                        delay(3_000)
                        open()
                    }
                }
            } finally {
                opening.set(false)
            }
        }
    }

    /** 事件分发统一出口：任何异常都不许冒到消费者协程外 */
    private fun dispatchSafely(type: String, data: JSONObject) {
        try {
            onDispatch(type, data)
        } catch (e: Exception) {
            Logs.e("处理事件 $type 出错：${e.message}")
        }
    }

    /** 单消费者：串行处理事件，保持到达顺序，同时把读线程彻底解放出来 */
    private fun startDispatcher() {
        val s = scope ?: return
        if (dispatchJob?.isActive == true) return
        dispatchJob = s.launch(Dispatchers.IO) {
            // 捕获当前这条队列：重启会换新的 Channel，for 循环必须绑在自己那条上
            for (e in events) {
                if (!running) continue
                dispatchSafely(e.first, e.second)
            }
        }
    }

    private val listener = object : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!running || webSocket !== socket) {
                runCatching { webSocket.close(1000, "stale") }
                return
            }
            lastAck = System.currentTimeMillis()
            // 心跳协程已由 start() 常驻拉起，这里不用再启动；此刻 ready 仍为 false，
            // 心跳会自动停在"等鉴权"分支，不会把 op1 打进还没认证的连接。
            /*
             * 【重要】onOpen 跑在 OkHttp 的读线程上。
             * 旧代码在这里直接调 QqApi.accessToken()——那是一次同步 HTTP 请求，
             * 一旦 token 接口慢或网络刚恢复，读线程被占住，
             * 这个 socket 的所有后续帧（含 op11 ACK）全都读不进来，
             * 表现就是"刚连上就断"。所有网络动作必须挪出回调线程。
             */
            val s = scope ?: return
            s.launch(Dispatchers.IO) {
                try {
                    val token = QqApi.accessToken()
                    if (!running || webSocket !== socket) return@launch
                    if (sessionId.isNotBlank() && lastSeq > 0) {
                        val resume = JSONObject()
                            .put("op", 6)
                            .put(
                                "d",
                                JSONObject()
                                    .put("token", "QQBot $token")
                                    .put("session_id", sessionId)
                                    .put("seq", lastSeq)
                            )
                        Logs.i("WebSocket 已建立，尝试续连 seq=$lastSeq")
                        if (!webSocket.send(resume.toString())) reconnect("续连包发送失败")
                        return@launch
                    }
                    Logs.i("WebSocket 已建立，发送鉴权")
                    val props = JSONObject()
                        .put("\$os", "Android")
                        .put("\$browser", "ZhiweiQBot")
                        .put("\$device", "android")
                    val d = JSONObject()
                        .put("token", "QQBot $token")
                        .put("intents", QqApi.INTENT_GROUP_C2C or QqApi.INTENT_INTERACTION)
                        .put("shard", JSONArray().put(0).put(1))
                        .put("properties", props)
                    val identify = JSONObject().put("op", 2).put("d", d)
                    if (!webSocket.send(identify.toString())) {
                        reconnect("鉴权包发送失败")
                    }
                } catch (e: Exception) {
                    Logs.e("鉴权失败：${e.message}")
                    reconnect("鉴权失败")
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            lastAck = System.currentTimeMillis()
            try {
                val json = JSONObject(text)
                if (json.has("s") && !json.isNull("s")) lastSeq = json.num("s", lastSeq)
                when (json.num("op", -1)) {
                    10 -> {
                        val interval = json.obj("d").num("heartbeat_interval", 41250).toLong()
                        // startHeartbeat 内部会做边界收敛，这里不再重复 coerce
                        Logs.i("心跳间隔 ${interval}ms")
                        startHeartbeat(interval)
                    }
                    11 -> Unit
                    0 -> {
                        val type = json.str("t")
                        val data = json.obj("d")
                        if (type == "READY") {
                            attempt = 0
                            sessionId = data.str("session_id")
                            resumeUrl = data.str("resume_gateway_url")
                            ready = true
                            val name = data.obj("user").str("username", Prefs.current.persona.name)
                            Runtime.botName(name)
                            Runtime.connected(currentUrl)
                            // 兜底：万一心跳协程因异常退出（协程崩溃）这里重新拉起
                            ensureHeartbeat()
                            Logs.i("机器人已上线：$name")
                        } else if (type == "RESUMED") {
                            attempt = 0
                            // 【关键】续连成功服务端不会重发 op10；
                            // 这里置 ready 才能让常驻心跳恢复发送 op1，
                            // 否则下一个心跳周期就会被判定为死连接并踢掉。
                            ready = true
                            Runtime.connected(currentUrl)
                            ensureHeartbeat()
                            Logs.i("已续连，事件不丢")
                        } else if (type.isNotBlank()) {
                            Runtime.received()
                            /*
                             * 【重要】事件处理必须离开读线程。
                             * Brain.onDispatch 里虽然大多自己 launch 到 IO，
                             * 但入口处仍有纯字段解析与部分同步分支；更关键的是
                             * 一旦某个处理器真的同步发起 HTTP（例如按钮回调 ack），
                             * 读线程会被占住，同一个 socket 的 ACK 与后续推送全停，
                             * 服务端侧表现为"连接卡死"。
                             * 统一丢进 IO 协程，读线程只负责把帧读出来。
                             */
                            // 读线程只做一次非阻塞入队，真正的处理在单消费者协程里串行进行
                            events.trySend(type to data)
                        }
                    }
                    7 -> {
                        ready = false
                        reconnect("服务端要求重连")
                    }
                    9 -> {
                        Logs.w("会话失效，刷新 token 后重连")
                        ready = false
                        sessionId = ""
                        resumeUrl = ""
                        lastSeq = 0
                        /*
                         * 这里同样跑在 OkHttp 读线程上，绝不能同步调 accessToken()。
                         * 旧代码在这里阻塞刷新 token，读线程被占住的整个窗口里，
                         * 这个 socket 的所有下行帧都读不进来——"刚连上就断"的帮凶之一。
                         */
                        scope?.launch(Dispatchers.IO) {
                            runCatching { QqApi.accessToken(force = true) }
                        }
                        reconnect("会话失效")
                    }
                }
            } catch (e: Exception) {
                Logs.w("网关消息解析失败：${e.message}")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            opening.set(false)
            if (webSocket !== socket) return
            if (stopping) return
            // 连接已死：立刻关掉心跳的"可发送"状态，避免下一拍把 op1 打进一个死 socket
            ready = false
            Logs.w("WebSocket 断开：${t.message}")
            reconnect("连接断开")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== socket) return
            if (stopping) return
            ready = false
            if (code != 1000) {
                Logs.w("WebSocket 关闭：$code $reason")
                reconnect("连接关闭")
            }
        }
    }

    /**
     * 心跳协程。
     *
     * 【关键修复】旧版本只有收到服务端 `op10`（HELLO）才启动心跳，
     * 但**续连（op6 → RESUMED）服务端不会重发 op10**——而 `reconnect()` 一进来
     * 就把 hbJob 取消了。于是断线后走到续连这条路时，心跳永久停在"没有"的状态：
     *
     *   socket 活着 → 服务端收不到 op1 → 约 2 个 heartbeat_interval 后主动踢连接
     *   → onFailure → reconnect → 续连成功 → 心跳依然没启动 → 再被踢……
     *
     * 这正是"一直断联、一直断联"的死循环：它跟前台/后台无关，
     * 只是后台时进程不被别的操作唤醒，才显得每次都断。
     *
     * 现在的结构是**常驻心跳**：
     * 1. [start] 时拉起一次，之后整个生命周期不再销毁重建（[reconnect] 也刻意不动它）；
     * 2. 循环里按状态分流：socket 为空就在等重连、ready 为 false 就在等鉴权，
     *    两种情况都不发 op1，也不做超时判定；
     * 3. 只有 ready 之后才真正发 op1 并检查静默；
     * 4. 收到 op10 只用来**更新间隔**，不重启协程（重启会把已排的 delay 丢掉）。
     *
     * 这样"续连成功后心跳没人管"这条路被彻底堵死：心跳协程从头到尾都活着。
     */
    private fun ensureHeartbeat() {
        val s = scope ?: return
        if (!running) return
        // 已经在跑就别动它：重建会丢掉已排好的 delay，等于把心跳往后推
        if (hbJob?.isActive == true) return
        hbJob = s.launch(Dispatchers.IO) {
            // 首拍稍等一拍：刚连上时服务端还在发 op10/READY，立刻发 op1 没害处但没必要抢
            delay(HEARTBEAT_FIRST_DELAY_MS)
            while (running) {
                val iv = intervalMs.coerceIn(MIN_HEARTBEAT_MS, MAX_HEARTBEAT_MS)
                /*
                 * socket 为空说明正在重连（reconnect 已经把连接摘掉了）。
                 * 此时既不能发心跳，也不能做超时判定——不然每一拍都"发送失败"，
                 * 又把重连请求打回去，把退避搅乱。安静等新连接即可。
                 */
                if (socket == null) {
                    delay(minOf(iv, 5_000L))
                    continue
                }
                /*
                 * 还没完成鉴权/续连：不能发 op1。
                 * 未鉴权就发心跳会被网关当作非法帧直接断开。
                 * 但也不能无限等——token 接口卡住时这个窗口可能拖很久，
                 * 超过 [AUTH_GRACE_MS] 就判定这条连接不可用，直接换一条。
                 */
                if (!ready) {
                    val waitMs = System.currentTimeMillis() - lastAck
                    if (waitMs > AUTH_GRACE_MS) {
                        Logs.w("鉴权超时（${waitMs / 1000}s 未完成），重连")
                        reconnect("鉴权超时")
                    }
                    delay(2_000L)
                    continue
                }
                // 注意：此处先在发心跳前判超时，判完立刻发，
                // 顺序反了会把"刚刚回过的 ACK"当成超时。
                val gap = System.currentTimeMillis() - lastAck
                if (gap > iv * 2 + 15_000) {
                    Logs.w("心跳超时：${gap / 1000}s 无下行数据，主动重连")
                    // 心跳协程常驻，不退出：reconnect 会把 socket 摘空，
                    // 下一轮自然落进上面的 socket == null 等待分支，
                    // 新连接建立后这个协程直接接管，全程没有"心跳没人管"的真空期。
                    reconnect("心跳超时（${gap / 1000}s 无响应）")
                    delay(iv)
                    continue
                }
                val payload = JSONObject().put("op", 1)
                if (lastSeq > 0) payload.put("d", lastSeq) else payload.put("d", JSONObject.NULL)
                if (!send(payload.toString())) {
                    Logs.w("心跳发送失败，重连")
                    reconnect("心跳发送失败")
                    delay(iv)
                    continue
                }
                delay(iv)
            }
        }
    }

    /** 兼容旧调用点：收到 op10 时更新间隔并确保心跳在跑 */
    private fun startHeartbeat(interval: Long) {
        intervalMs = interval.coerceIn(MIN_HEARTBEAT_MS, MAX_HEARTBEAT_MS)
        ensureHeartbeat()
    }

    /** 独立看门狗：心跳协程本身挂了、或者半死不活时，这条兜底 */
    private fun startWatchdog() {
        watchJob?.cancel()
        val s = scope ?: return
        watchJob = s.launch(Dispatchers.IO) {
            while (running) {
                delay(20_000)
                if (!running) break
                if (currentUrl.isBlank()) continue
                // socket 为空说明重连已经在路上，这里再推一次只会把退避越堆越大
                if (socket == null) continue
                val gap = System.currentTimeMillis() - lastAck
                val limit = max(intervalMs * 2 + 30_000, 150_000)
                if (gap > limit) {
                    reconnect("看门狗：${gap / 1000}s 没有数据")
                }
            }
        }
    }

    private fun reconnect(reason: String): Boolean {
        if (!running) return false
        val now = System.currentTimeMillis()
        if (now - lastReconnectAt < RECONNECT_MIN_GAP_MS) {
            /*
             * 已经有人排过重连了，这次不重复排。
             * 但必须把「没排」这件事告诉调用方：旧版本这里是静默 return，
             * 而心跳协程拿到 return 之后紧接着 `break`，于是心跳协程自己退出了，
             * 而真正的重连由别处负责——续连成功又没有 op10，心跳就再也没人拉起来。
             * 这就是 Bug A 的第二条触发路径。
             */
            Logs.w("$reason（已有重连在排队，跳过）")
            return false
        }
        lastReconnectAt = now
        /*
         * 这里**故意不取消**心跳协程。
         * 心跳协程现在是常驻的：socket 被摘掉后它自己会走 `socket == null` 的等待分支，
         * 等新连接建好再自动接管。取消重建反而挖出一段"心跳真空期"，
         * 而这正是本次要根治的东西。
         */
        val old = socket
        socket = null
        runCatching { old?.cancel() }
        attempt += 1
        Runtime.setState(Runtime.State.RECONNECTING, reason)
        Runtime.fail()
        val wait = (1000L shl min(attempt, 5)).coerceAtMost(30_000L) + Random.nextLong(0, 800)
        Logs.w("$reason → ${wait}ms 后第 $attempt 次重连")
        val s = scope ?: return true
        // 把上一次排队的重连顶掉：否则 30 秒退避期间进来一次 connectNow，
        // 旧的 delay 到点照样 open()，两把 socket 抢同一个 session。
        reconnectJob?.cancel()
        reconnectJob = s.launch(Dispatchers.IO) {
            delay(wait)
            open()
        }
        return true
    }

    /**
     * 网络恢复时立刻重连。
     *
     * 退避已经排到 30 秒时，如果这期间 WiFi 恢复了，干等毫无意义；
     * 息屏场景下这 30 秒的 delay 还可能被 Doze 拉长到几分钟。
     * 这里直接把退避清零并立即开新连接。
     */
    fun connectNow(reason: String) {
        if (!running) return
        /*
         * 【修复】旧版本只要 socket 存在且 30 秒内有过数据就直接 return。
         * 问题在于网络切换回调恰好走这个入口：socket 可能只是"还挂着"，
         * 链路早就不可用了（静默已经 29 秒）。此时静默丢弃等于什么都没做，
         * WiFi 恢复了却依然断着。现在只有"连接确实还活"才跳过。
         */
        val alive = socket != null && silentMs() < aliveLimit()
        if (alive) {
            Logs.i("立即重连：$reason（连接仍活跃，跳过）")
            return
        }
        Logs.i("立即重连：$reason")
        attempt = 0
        lastReconnectAt = 0
        dropAndOpen(reason)
    }

    /**
     * 摘掉当前 socket 并立即开新连接（不走退避）。
     * [connectNow] 与 [forceReconnect] 共用，避免两处维护同样的清理顺序。
     */
    private fun dropAndOpen(reason: String) {
        // 同 reconnect：心跳协程常驻，不取消；它会走 socket == null 的等待分支
        // 顶掉排队中的退避重连，否则它到点还会再 open 一次，两把 socket 抢同一个 session
        reconnectJob?.cancel()
        reconnectJob = null
        val old = socket
        socket = null
        runCatching { old?.cancel() }
        Runtime.setState(Runtime.State.CONNECTING, reason)
        scope?.launch(Dispatchers.IO) { open() }
    }

    /**
     * 距上一次收到服务端数据过去了多久。
     * 给上层巡检用：Gateway 自己的看门狗跑在协程里，进程被冻结时它也会一起停，
     * 外层 30 秒的巡检节拍反而更早发现「假在线」。
     */
    fun silentMs(): Long = System.currentTimeMillis() - lastAck

    /**
     * 强制重连：不看连接是否还"看起来活着"，直接换一条。
     * 用户手动点「重连」、或者上层明确判定连接不可用时走这里。
     */
    fun forceReconnect(reason: String) {
        if (!running) return
        Logs.i("强制重连：$reason")
        dropAndOpen(reason)
    }

    /** 服务端下发的心跳间隔，用来判断多长的静默算异常 */
    fun heartbeatMs(): Long = intervalMs

    /**
     * 判定"连接还活着"的静默上限。
     *
     * 不能写死 30 秒：正常心跳间隔是 41 秒，服务端每拍回一个 op11，
     * 那么任意时刻的静默本来就可能接近 41 秒。
     * 写死 30 秒的后果是——15 分钟一次的保活闹钟每次唤醒都认为连接已死，
     * 于是强行重连，凭空制造断连，正是用户看到的现象之一。
     *
     * 改成跟随心跳：两拍 + 10 秒余量，最少 60 秒。
     */
    private fun aliveLimit(): Long =
        maxOf(intervalMs.coerceIn(MIN_HEARTBEAT_MS, MAX_HEARTBEAT_MS) * 2 + 10_000, 60_000L)
}