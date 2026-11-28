package net.xinkong.furagent.shared.superagent

import java.io.File

/** 平台提供的 Python 增强 API 执行器（桌面 CPython / Android Chaquopy）。 */
interface PythonApiExecutor {
    fun execute(script: File, argsJson: String, timeoutSec: Int): ApiResult
}
