package net.xinkong.furagent.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object MessageType {
    const val HELLO = "hello"
    const val WELCOME = "welcome"
    const val PING = "ping"
    const val PONG = "pong"
    const val LIST_TOOLS = "list_tools"
    const val TOOLS_LIST = "tools_list"
    const val TOOL_CALL = "tool_call"
    const val TOOL_RESULT = "tool_result"
    const val ERROR = "error"
    const val DEVICE_INFO = "device_info"
    const val REQUEST_DEVICE_INFO = "request_device_info"
    const val RELAY_FILE = "relay_file"
    const val RELAY_FILE_RESULT = "relay_file_result"
    const val LIST_PEERS = "list_peers"
    const val PEERS_LIST = "peers_list"

    /** 手机端通知同步到电脑（单向）。 */
    const val NOTIFICATION = "notification"

    /** 跨端确认：任一端发起的确认请求同步到对端，任一端回答两端一起关。 */
    const val CONFIRM_REQUEST = "confirm_request"
    const val CONFIRM_ANSWER = "confirm_answer"

    /** 跨端结构化问答（ask_user）：选项卡片同步到对端，任一端回答两端一起关。 */
    const val ASK_USER_REQUEST = "ask_user_request"
    const val ASK_USER_ANSWER = "ask_user_answer"
}

object EndpointId {
    const val PHONE = "phone"
    const val PC = "pc"
}

object BridgeConfig {
    const val DEFAULT_PORT = 8425

    /**
     * 心跳间隔 20s → 10s。
     *
     * 原因：部分路由器的 NAT 表对空闲 TCP 连接的超时在 30~60 秒。
     * 旧值 20s 会在弱网/空闲时被路由或运营商设备悄悄断掉，客户端表现为
     * onFailure(1006)。缩短到 10s 显著减少"莫名断线"。
     */
    const val HEARTBEAT_INTERVAL_MS = 10_000L

    const val RECONNECT_BASE_DELAY_MS = 1_000L
    const val RECONNECT_MAX_DELAY_MS = 30_000L
    const val HANDSHAKE_TIMEOUT_MS = 8_000L
    const val PROTOCOL_VERSION = "1.0"

    /**
     * 连续 N 次没收到 pong 才判定连接死。
     *
     * 20s×3 或 10s×5：超时窗口从 60s 略放宽到 50s，但探测频率翻倍，
     * 实际死连接检测更快，而弱网下误判断线更少。
     */
    const val MAX_PENDING_PINGS = 5L
}

@Serializable
data class BridgeMessage(
    val type: String,
    val id: String = "",
    val from: String = "",
    val timestamp: Long = 0L,
    val payload: Map<String, String> = emptyMap()
) {
    fun encodeToString(): String = Json.encodeToString(serializer(), this)

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            isLenient = true
        }

        fun decodeFromString(text: String): BridgeMessage? =
            try { json.decodeFromString(serializer(), text) } catch (_: Exception) { null }

        /** 工厂公共构造：统一时间戳注入，避免每个工厂重复写 timestamp。 */
        private fun base(
            type: String,
            id: String = "",
            from: String = "",
            payload: Map<String, String> = emptyMap()
        ): BridgeMessage = BridgeMessage(
            type, id = id, from = from, timestamp = currentTimeMillis(), payload = payload
        )

        /**
         * 上线握手。携带 HTTP 通道信息 + 本机 MAC（WOL 用）。
         */
        fun helloExtended(
            from: String, version: String,
            deviceName: String, httpPort: Int, httpToken: String,
            mac: String = "",
            publicKey: String = "",
            bridgeToken: String = ""
        ): BridgeMessage = base(
            MessageType.HELLO, from = from,
            payload = mapOf(
                "version" to version,
                "deviceName" to deviceName,
                "httpPort" to httpPort.toString(),
                "httpToken" to httpToken,
                "mac" to mac,
                "publicKey" to publicKey,
                "bridgeToken" to bridgeToken
            )
        )

        fun welcomeWithHttp(
            from: String, version: String,
            httpPort: Int, httpToken: String, deviceName: String = "",
            mac: String = "",
            publicKey: String = ""
        ): BridgeMessage = base(
            MessageType.WELCOME, from = from,
            payload = mapOf(
                "version" to version,
                "deviceName" to deviceName,
                "httpPort" to httpPort.toString(),
                "httpToken" to httpToken,
                "mac" to mac,
                "publicKey" to publicKey
            )
        )

        fun ping(from: String): BridgeMessage =
            base(MessageType.PING, from = from)

        fun pong(id: String, from: String): BridgeMessage =
            base(MessageType.PONG, id = id, from = from)

        fun listTools(id: String, from: String): BridgeMessage =
            base(MessageType.LIST_TOOLS, id = id, from = from)

        fun toolsList(id: String, from: String, toolsJson: String): BridgeMessage =
            base(MessageType.TOOLS_LIST, id = id, from = from,
                payload = mapOf("tools" to toolsJson))

        fun toolCall(id: String, from: String, tool: String, argsJson: String): BridgeMessage =
            base(MessageType.TOOL_CALL, id = id, from = from,
                payload = mapOf("tool" to tool, "args" to argsJson))

        fun toolResult(id: String, from: String, success: Boolean, result: String): BridgeMessage =
            base(MessageType.TOOL_RESULT, id = id, from = from,
                payload = mapOf("success" to if (success) "true" else "false", "result" to result))

        fun error(from: String, message: String, refId: String = ""): BridgeMessage =
            base(MessageType.ERROR, id = refId, from = from,
                payload = mapOf("message" to message))

        fun deviceInfo(from: String, httpPort: Int, httpToken: String): BridgeMessage =
            base(MessageType.DEVICE_INFO, from = from,
                payload = mapOf("httpPort" to httpPort.toString(), "httpToken" to httpToken))

        fun requestDeviceInfo(id: String, from: String): BridgeMessage =
            base(MessageType.REQUEST_DEVICE_INFO, id = id, from = from)

        /**
         * 请求中转文件。
         * @param targetClientId 目标设备的 client_id
         * @param relayId 本次中转的唯一 ID
         * @param fileName 文件名
         * @param size 字节大小
         * @param relayPath 在桌面 HTTP 服务器上的相对路径（基于 receiveDir）
         * @param source 发起端显示名
         */
        fun relayFile(
            id: String, from: String,
            targetClientId: String,
            relayId: String,
            fileName: String,
            size: Long,
            relayPath: String,
            source: String = ""
        ): BridgeMessage = base(
            MessageType.RELAY_FILE, id = id, from = from,
            payload = mapOf(
                "targetClientId" to targetClientId,
                "relayId" to relayId,
                "fileName" to fileName,
                "size" to size.toString(),
                "relayPath" to relayPath,
                "source" to source
            )
        )

        /**
         * 中转结果回执。
         * @param targetClientId 需要把结果转发给谁（发起端 client_id）
         */
        fun relayFileResult(
            id: String, from: String,
            targetClientId: String,
            relayId: String,
            success: Boolean,
            message: String
        ): BridgeMessage = base(
            MessageType.RELAY_FILE_RESULT, id = id, from = from,
            payload = mapOf(
                "targetClientId" to targetClientId,
                "relayId" to relayId,
                "success" to if (success) "true" else "false",
                "message" to message
            )
        )

        /** 请求列出当前在线的所有设备。 */
        fun listPeers(id: String, from: String): BridgeMessage =
            base(MessageType.LIST_PEERS, id = id, from = from)

        /** 回复设备列表。peersJson 是 JSON 数组。 */
        fun peersList(id: String, from: String, peersJson: String): BridgeMessage =
            base(MessageType.PEERS_LIST, id = id, from = from,
                payload = mapOf("peers" to peersJson))

        /**
         * 手机端通知转发到电脑。
         *
         * 单向：手机 → 电脑。电脑端收到后弹系统通知。
         *
         * @param appName     应用名（如“微信”）
         * @param packageName 包名（用于电脑端过滤/去重）
         * @param title       通知标题
         * @param text        通知正文
         * @param postTime    通知产生时间（毫秒）
         * @param notifKey    通知唯一 key（用于去重）
         */
        fun notification(
            from: String,
            appName: String,
            packageName: String,
            title: String,
            text: String,
            postTime: Long,
            notifKey: String = ""
        ): BridgeMessage = base(
            MessageType.NOTIFICATION, from = from,
            payload = mapOf(
                "appName" to appName,
                "packageName" to packageName,
                "title" to title,
                "text" to text,
                "postTime" to postTime.toString(),
                "notifKey" to notifKey
            )
        )

        /** 跨端确认请求：title/message 同步到对端，任一端回答后两端一起关。 */
        fun confirmRequest(
            from: String, requestId: String, title: String, message: String,
            rememberKey: String = ""
        ): BridgeMessage = base(
            MessageType.CONFIRM_REQUEST, id = requestId, from = from,
            payload = mapOf(
                "requestId" to requestId,
                "title" to title,
                "message" to message,
                "rememberKey" to rememberKey
            )
        )

        /** 跨端确认回答：approved/remember 回传，对端按 requestId 精确关闭对应确认。 */
        fun confirmAnswer(
            from: String, requestId: String, approved: Boolean, remember: Boolean = false
        ): BridgeMessage = base(
            MessageType.CONFIRM_ANSWER, id = requestId, from = from,
            payload = mapOf(
                "requestId" to requestId,
                "approved" to approved.toString(),
                "remember" to remember.toString()
            )
        )

        /** 跨端问答请求：header/question/optionsJson 同步到对端。 */
        fun askUserRequest(
            from: String, requestId: String, header: String, question: String, optionsJson: String
        ): BridgeMessage = base(
            MessageType.ASK_USER_REQUEST, id = requestId, from = from,
            payload = mapOf(
                "requestId" to requestId,
                "header" to header,
                "question" to question,
                "options" to optionsJson
            )
        )

        /** 跨端问答回答：answer 回传，对端按 requestId 精确关掉对应问题。 */
        fun askUserAnswer(
            from: String, requestId: String, answer: String
        ): BridgeMessage = base(
            MessageType.ASK_USER_ANSWER, id = requestId, from = from,
            payload = mapOf("requestId" to requestId, "answer" to answer)
        )
}
}

expect fun currentTimeMillis(): Long

@Serializable
data class BridgeToolInfo(
    val name: String,
    val displayName: String,
    val description: String = "",
    val paramsJson: String = ""
)

@Serializable
data class BridgeToolList(val tools: List<BridgeToolInfo>) {
    fun encodeToString(): String = Json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        fun decodeFromString(text: String): BridgeToolList? =
            try { json.decodeFromString(serializer(), text) } catch (_: Exception) { null }
    }
}