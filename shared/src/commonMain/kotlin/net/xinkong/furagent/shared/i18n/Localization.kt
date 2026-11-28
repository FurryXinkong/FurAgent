package net.xinkong.furagent.shared.i18n

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import furagent.shared.generated.resources.Res
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/**
 * 真正的 i18n 多语言引擎（双端共享，commonMain）。
 *
 * 模式：点分层级 key + **外部 JSON 语言文件** + 按系统语言自动判定。
 * 语言内容不再硬编码在 Kotlin 里，而是放在可打包、可编辑的资源文件：
 *   shared/src/commonMain/composeResources/files/i18n/zh.json
 *   shared/src/commonMain/composeResources/files/i18n/en.json
 * 一份文件双端共用（compose resources 打包进 apk / jar）。
 *
 * 文件格式就是用户指定的风格：
 * ```
 *   { "welcome.title": "FurAgent", "team.member_count": "{0} 位团队成员" }
 * ```
 *
 * 加载策略：首次访问时同步读一次 JSON 进内存 map（文件仅几 KB），之后查表同步。
 * 语言识别：zh* → zh，en* → en，其它回退中文；可 setLanguage 手动覆盖。
 * 缺失策略：当前语言缺 key → 回退中文 → 仍缺则返回 key 本身（便于发现漏翻译）。
 */
object Localization {

    /** 用户可选的语言模式：跟随系统 / 中文 / English。 */
    enum class LanguageMode(val code: String) {
        SYSTEM("system"), ZH("zh"), EN("en");

        companion object {
            fun from(code: String?): LanguageMode = when (code?.lowercase()) {
                "zh", "zh-cn" -> ZH
                "en", "en-us" -> EN
                else -> SYSTEM
            }
        }
    }

    private const val DEFAULT_LANGUAGE = "zh"
    private val SUPPORTED = setOf("zh", "en")
    private val json = Json { ignoreUnknownKeys = true }

    /** 语言包缓存：lang -> (key -> value)。 */
    private val packs: MutableMap<String, Map<String, String>> = mutableMapOf()

    /**
     * 当前语言模式。用 Compose State 存储：所有 t() 调用在 Composable 内读取 language 时
     * 会自动订阅，切换语言后立即触发重组，界面无需重建即可刷新。
     */
    private val modeState: MutableState<LanguageMode> = mutableStateOf(LanguageMode.SYSTEM)

    /** 当前语言模式（Composable 读取可订阅）。 */
    val languageMode: LanguageMode get() = modeState.value

    /** 当前生效语言代码（zh / en）。读取 modeState 以建立 Compose 订阅。 */
    val language: String
        get() = when (modeState.value) {
            LanguageMode.SYSTEM -> systemLanguage()
            LanguageMode.ZH -> "zh"
            LanguageMode.EN -> "en"
        }

    /** 是否已加载语言包。 */
    @Volatile
    private var loaded = false

    /**
     * 外部资源读取器：Android 端由 app 注入（用 Context.assets 读 app 自带副本），
     * 因为 shared 的 composeResources 在 `com.android.kotlin.multiplatform.library`
     * 下不会打包进 APK。桌面端保持 null，走 Res.readBytes。
     */
    @Volatile
    private var readerOverride: ((String) -> ByteArray?)? = null

    /** Android 启动时注入：path 形如 "i18n/zh.json"。 */
    fun setResourceReader(reader: (path: String) -> ByteArray?) {
        readerOverride = reader
        loaded = false
    }

    /** 同步加载语言文件（幂等）。失败不崩，退化为"显示 key"。 */
    @Synchronized
    fun preload() {
        if (loaded) return
        for (lang in SUPPORTED) {
            runCatching {
                val path = "i18n/$lang.json"
                val bytes = readerOverride?.invoke(path)
                    ?: runBlocking { Res.readBytes("files/i18n/$lang.json") }
                packs[lang] = json.decodeFromString<Map<String, String>>(bytes.decodeToString())
            }
        }
        loaded = true
    }

    /** 按系统语言推断：zh* → zh，en* → en，其它回退中文。 */
    fun systemLanguage(): String {
        val tag = detectSystemLanguageTag()
        val lang = tag.substringBefore('-').lowercase()
        return when {
            lang.startsWith("zh") -> "zh"
            lang.startsWith("en") -> "en"
            else -> DEFAULT_LANGUAGE
        }
    }

    /** 设置语言模式（SYSTEM / ZH / EN）。切换后已显示的 Composable 会自动重组刷新。 */
    fun setLanguageMode(mode: LanguageMode) {
        preload()
        modeState.value = mode
    }

    /** 按语言代码设置（测试与脚本入口）；null 或未知 → 跟随系统。 */
    fun setLanguage(code: String?) {
        setLanguageMode(LanguageMode.from(code))
    }

    fun isFollowSystem(): Boolean = modeState.value == LanguageMode.SYSTEM

    /** 取文案并替换 {0} {1} … 占位符。 */
    fun t(key: String, vararg args: Any?): String {
        preload()
        val raw = packs[language]?.get(key)
            ?: packs[DEFAULT_LANGUAGE]?.get(key)
            ?: return key
        if (args.isEmpty()) return raw
        var out = raw
        args.forEachIndexed { i, v -> out = out.replace("{$i}", v?.toString().orEmpty()) }
        return out
    }

    fun has(key: String): Boolean {
        preload()
        return packs.values.any { key in it }
    }

    /** 当前语言包缺失、但中文包存在的 key（发现漏翻译）。 */
    fun missingInCurrent(): List<String> {
        preload()
        val cur = packs[language] ?: emptyMap()
        return packs[DEFAULT_LANGUAGE]?.keys?.filter { it !in cur }.orEmpty().sorted()
    }

    /** 已加载的语言包 key 数（自检用，验证 JSON 确实被读到）。 */
    fun loadedKeyCount(lang: String = language): Int {
        preload()
        return packs[lang]?.size ?: 0
    }

    /** 指定语言包的全部 key（自检用：验证 key 均为 ASCII、双语对齐）。 */
    fun allKeys(lang: String = language): Set<String> {
        preload()
        return packs[lang]?.keys?.toSet() ?: emptySet()
    }
}
