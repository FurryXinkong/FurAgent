package net.xinkong.furagent.desktop.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.xinkong.furagent.desktop.tools.PhoneTools
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Screen capabilities used by the mirroring settings page.
 *
 * The phone emits a stable `CAPS_JSON:` line in `device op=info`. The localized prose
 * lines are still accepted as a fallback for phone builds that do not emit it yet.
 */
data class ScrcpyDeviceCaps(
    val width: Int = 0,
    val height: Int = 0,
    val refreshRates: List<Int> = emptyList(),
    val resolutions: List<String> = emptyList(),
    val error: String? = null
) {
    val resolutionOptions: List<String>
        get() = (resolutions + listOfNotNull(if (width > 0 && height > 0) "${width}x${height}" else null))
            .distinct().take(12)

    /**
     * scrcpy `--max-size` caps the LONGER edge, so the option must be max(width, height).
     * Using the short edge silently downscales the image far beyond what the user picked.
     */
    val maxSizeOptions: List<String>
        get() = resolutionOptions.mapNotNull { option ->
            val parts = option.split("x")
            val w = parts.getOrNull(0)?.toIntOrNull()
            val h = parts.getOrNull(1)?.toIntOrNull()
            if (w != null && h != null) maxOf(w, h).toString() else null
        }.filter { it.toIntOrNull() in 1..4096 }.distinct().sortedBy { it.toInt() }.take(12)

    val fpsOptions: List<String>
        get() = refreshRates.filter { it in 1..240 }.distinct().sorted().map { it.toString() }.take(12)

    /** Compact bitrate ladder in bits/s, sorted from low to high. */
    val bitrateOptions: List<String>
        get() = listOf("500K", "1M", "5M", "10M", "20M", "50M", "100M")
}

object ScrcpyDeviceCapsLoader {
    private const val CAPS_MARKER = "CAPS_JSON:"
    private val cache = ConcurrentHashMap<String, ScrcpyDeviceCaps>()
    // The settings page is hosted by EditorPageBus, which outlives the device card that
    // opened it. Loading must not be cancelled when that card leaves the composition.
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun refresh(clientId: String, force: Boolean, onResult: (ScrcpyDeviceCaps) -> Unit) {
        uiScope.launch { onResult(load(clientId, force)) }
    }

    /**
     * Read capabilities from the phone. Cached per connection so reopening the settings
     * page is instant; `force` bypasses the cache for the "rescan" button.
     * Transport failures are returned as [ScrcpyDeviceCaps.error] instead of being
     * silently converted to an empty capability set.
     */
    suspend fun load(clientId: String, force: Boolean = false): ScrcpyDeviceCaps = withContext(Dispatchers.IO) {
        if (!force) cache[clientId]?.let { return@withContext it }
        val previous = cache[clientId]
        val first = PhoneTools.callRemoteTool(clientId, "device", JSONObject().put("op", "info"), 15)
        // A single short retry absorbs transient bridge / phone-side delays.
        val result = if (first.success) first
        else PhoneTools.callRemoteTool(clientId, "device", JSONObject().put("op", "info"), 8)

        if (!result.success) {
            val message = result.output.ifBlank { "device info request failed" }
            return@withContext previous?.copy(error = message) ?: ScrcpyDeviceCaps(error = message)
        }
        val caps = parse(result.output)
        if (caps.width <= 0 && caps.refreshRates.isEmpty() && caps.resolutions.isEmpty()) {
            val message = "device reported no display modes"
            return@withContext previous?.copy(error = message) ?: ScrcpyDeviceCaps(error = message)
        }
        cache[clientId] = caps
        caps
    }

    internal fun parse(text: String): ScrcpyDeviceCaps {
        val structured = text.lineSequence()
            .firstOrNull { it.contains(CAPS_MARKER) }
            ?.substringAfter(CAPS_MARKER)
            ?.trim()
        if (!structured.isNullOrBlank()) {
            try {
                val o = JSONObject(structured)
                val rates = o.optJSONArray("refreshRates")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optInt(it, 0).takeIf { v -> v in 1..240 } }
                } ?: emptyList()
                val resolutions = o.optJSONArray("resolutions")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { v -> v.contains("x") } }
                } ?: emptyList()
                return ScrcpyDeviceCaps(
                    width = o.optInt("width", 0).coerceAtLeast(0),
                    height = o.optInt("height", 0).coerceAtLeast(0),
                    refreshRates = rates,
                    resolutions = resolutions
                )
            } catch (_: Exception) {
                // Malformed marker: fall back to the prose lines below.
            }
        }
        val screen = Regex("""屏幕：(\d+)x(\d+)""").find(text)
        val fps = Regex("""刷新率：([0-9,]+)""").find(text)
        val modes = Regex("""支持分辨率：([^\n]+)""").find(text)
        return ScrcpyDeviceCaps(
            width = screen?.groupValues?.get(1)?.toIntOrNull() ?: 0,
            height = screen?.groupValues?.get(2)?.toIntOrNull() ?: 0,
            refreshRates = fps?.groupValues?.get(1)?.split(",")
                ?.mapNotNull { it.trim().toIntOrNull() } ?: emptyList(),
            resolutions = modes?.groupValues?.get(1)?.split(",")
                ?.map { it.trim().substringBefore("@") }
                ?.filter { it.contains("x") } ?: emptyList()
        )
    }
}
