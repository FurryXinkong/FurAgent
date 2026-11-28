package net.xinkong.furagent.shared.knowledge

import net.xinkong.furagent.shared.SecretCodec
import net.xinkong.furagent.shared.i18n.Localization
import net.xinkong.furagent.shared.util.JsonFile
import org.json.JSONObject
import java.io.File

/**
 * 向量检索（embedding）配置。
 *
 * 为什么单独放一个文件而不是塞进 AppSettings / DesktopSettings：
 *   - 这是**知识库专属**的可选增强，关掉时整条链路必须零影响；
 *   - 双端设置类各自序列化，字段一多就容易出现「一端有、另一端丢」；
 *   - 用户主要在这里填模型名 / 端点，放在知识库管理页里比埋在设置深处更合理。
 * 所以落盘在 {root}/kb/embedding.json，双端路径规则一致，无需平台注入。
 *
 * apiKey 用 [SecretCodec] 混淆后存盘，读取时还原：
 *   明文 API Key 直接落盘在 Android 上会被同机其它应用的可读目录扫到，
 *   这里沿用脚本配置那套 XOR+Base64 方案（防肉眼，不防有心人）。
 */
data class EmbeddingConfig(
    /** 总开关。false 时检索自动退回纯 BM25，不发任何网络请求。 */
    val enabled: Boolean = false,
    /**
     * 端点基址。
     *   - openai 协议：填 https://api.xxx.com/v1 或完整 .../embeddings 都行；
     *   - ollama 协议：填 http://127.0.0.1:11434 即可。
     */
    val baseUrl: String = "",
    /** 明文 API Key（落盘时混淆）。Ollama 本地通常留空。 */
    val apiKey: String = "",
    /** 模型名，如 text-embedding-3-small / bge-m3 / nomic-embed-text。 */
    val model: String = "",
    /** openai（OpenAI 兼容 /embeddings）或 ollama（/api/embed）。 */
    val protocol: String = PROTOCOL_OPENAI,
    /** 上次成功请求观测到的维度，仅用于展示与索引一致性校验。 */
    val dims: Int = 0,
    /** 单条文本送入 embedding 前的截断长度，防止超长块被服务端拒绝。 */
    val maxChars: Int = 2000
) {
    /** 是否具备真正发起请求的条件。 */
    val usable: Boolean
        get() = enabled && baseUrl.isNotBlank() && model.isNotBlank() &&
                (protocol == PROTOCOL_OLLAMA || apiKey.isNotBlank())

    fun sanitized(): EmbeddingConfig = copy(
        baseUrl = baseUrl.trim(),
        apiKey = apiKey.trim(),
        model = model.trim(),
        protocol = if (protocol == PROTOCOL_OLLAMA) PROTOCOL_OLLAMA else PROTOCOL_OPENAI,
        maxChars = maxChars.coerceIn(200, 8000)
    )

    companion object {
        const val PROTOCOL_OPENAI = "openai"
        const val PROTOCOL_OLLAMA = "ollama"
    }
}

/**
 * embedding 配置的读写。
 *
 * 写入后回读校验：配置类文件一旦静默写失败，用户会以为「开了向量检索」
 * 其实一直是纯 BM25，排查成本极高。这里当场报错。
 */
object EmbeddingConfigStore {

    private const val DIR = "kb"
    private const val NAME = "embedding.json"

    fun file(root: File): File = File(root, "$DIR/$NAME")

    fun load(root: File): EmbeddingConfig {
        val f = file(root)
        if (!f.isFile) return EmbeddingConfig()
        return try {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            EmbeddingConfig(
                enabled = o.optBoolean("enabled", false),
                baseUrl = o.optString("baseUrl", ""),
                // 盘上是混淆串，读出来必须是明文；解不开的封印串置空，绝不把密文发给服务端。
                apiKey = SecretCodec.decryptOrNull(o.optString("apiKey", "")) ?: "",
                model = o.optString("model", ""),
                protocol = o.optString("protocol", EmbeddingConfig.PROTOCOL_OPENAI),
                dims = o.optInt("dims", 0),
                maxChars = o.optInt("maxChars", 2000)
            ).sanitized()
        } catch (_: Exception) {
            EmbeddingConfig()
        }
    }

    fun save(root: File, cfg: EmbeddingConfig) {
        val clean = cfg.sanitized()
        val json = JSONObject().apply {
            put("enabled", clean.enabled)
            put("baseUrl", clean.baseUrl)
            put("apiKey", SecretCodec.obfuscate(clean.apiKey))
            put("model", clean.model)
            put("protocol", clean.protocol)
            put("dims", clean.dims)
            put("maxChars", clean.maxChars)
        }
        val f = file(root)
        JsonFile.atomicWrite(f, json.toString())
        // 回读校验：至少确认开关与模型名落盘成功。
        val back = load(root)
        if (back.enabled != clean.enabled || back.model != clean.model) {
            error("embedding 配置写入校验失败，本次修改可能未生效")
        }
        // 换了模型 / 端点后旧向量全部作废，必须重建，否则维度不一致会算出垃圾相似度。
        VectorIndex.invalidate(root)
    }

    /** 面向用户/面板的一行描述。 */
    fun describe(root: File): String {
        val c = load(root)
        if (!c.usable) {
            return if (!c.enabled) Localization.t("kb.vector_disabled_bm25")
            else Localization.t("kb.vector_incomplete_bm25")
        }
        val dims = if (c.dims > 0) Localization.t("kb.vector_dims_suffix", c.dims) else ""
        return Localization.t("kb.vector_enabled", c.protocol, c.model, dims)
    }
}
