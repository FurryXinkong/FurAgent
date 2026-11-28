package net.xinkong.furagent.shared.util

/**
 * 异常的统一简短描述。
 *
 */
val Throwable.describe: String
    get() = "${javaClass.simpleName}: $message"
