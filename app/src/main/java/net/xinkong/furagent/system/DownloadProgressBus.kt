package net.xinkong.furagent.system

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.xinkong.furagent.shared.util.DownloadSnapshot

/**
 * 全局下载进度状态源。
 *
 * 过去下载只有通知里的一行进度，AI 状态小窗（FloatingService）看不到；
 * 现在 download_file 把进度报到这里，侧边小窗在系统通知之外多一个不遮挡的观察点。
 */
object DownloadProgressBus {

    private val _active = MutableStateFlow<List<DownloadSnapshot>>(emptyList())
    val active: StateFlow<List<DownloadSnapshot>> = _active.asStateFlow()

    fun begin(id: String, fileName: String) {
        _active.value += DownloadSnapshot(
                    id = id, fileName = fileName, downloaded = 0L, total = -1L, speedBps = 0L
                )
    }

    fun update(snapshot: DownloadSnapshot) {
        val current = _active.value
        _active.value = if (current.any { it.id == snapshot.id }) {
            current.map { if (it.id == snapshot.id) snapshot else it }
        } else {
            current + snapshot
        }
    }

    fun finish(id: String) {
        _active.value = _active.value.filterNot { it.id == id }
    }

    fun current(): List<DownloadSnapshot> = _active.value
}
