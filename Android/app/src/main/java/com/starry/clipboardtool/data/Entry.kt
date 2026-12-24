package com.starry.clipboardtool.data

data class Entry(
    val id: Long = 0,
    val type: String = "text", // text | image | file
    val content: String = "",
    val thumb: ByteArray? = null,
    val source: String = "local", // local | pc
    /** 内容哈希（入库时计算，跨端删除/置顶的身份依据）。 */
    val hash: String = "",
    val createdAt: Long = 0,
    val pinned: Boolean = false,
    val fileSize: Long = 0,
    val syncState: String = "", // "" | local_only_oversize | syncing | manual_synced
)
