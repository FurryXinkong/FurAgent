package net.xinkong.furagent.shared.util

/**
 * 会话卫生判定（平台无关，可单测）。
 *
 * 背景：历史上"新建会话"会立即落盘一条空 Session（标题=新会话、messages=空），
 * 导致历史列表被大量空会话污染。约定：
 *  - 没有任何消息的会话不应落盘，也不应出现在历史列表。
 *  - 子会话（parentId != null）不进主历史列表。
 */
object SessionHygiene {

    /** 空会话判定：没有任何消息。 */
    fun isEmpty(messageCount: Int): Boolean = messageCount <= 0

    /** 是否应出现在主历史列表：非空 + 非子会话。 */
    fun isMainHistoryVisible(messageCount: Int, parentId: String?): Boolean =
        messageCount > 0 && parentId == null

    /** persist 落盘守卫：空历史不落盘（避免造出空壳会话）。 */
    fun shouldPersist(messageCount: Int): Boolean = messageCount > 0
}
