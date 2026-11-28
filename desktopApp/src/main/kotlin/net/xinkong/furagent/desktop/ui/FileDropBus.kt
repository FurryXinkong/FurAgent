package net.xinkong.furagent.desktop.ui

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File

/**
 * 文件拖拽事件总线：AWT 窗口层 DropTarget 收到文件后推这里，
 * 聊天输入区订阅并复用现有的 PendingAttachment 流水线。
 */
object FileDropBus {
    private val _files = MutableSharedFlow<List<File>>(extraBufferCapacity = 8)
    val files: SharedFlow<List<File>> = _files.asSharedFlow()

    fun emit(files: List<File>) {
        if (files.isNotEmpty()) _files.tryEmit(files)
    }
}
