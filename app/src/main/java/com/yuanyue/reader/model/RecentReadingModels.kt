package com.yuanyue.reader.model

enum class RecentReadingKind {
    LOCAL,
    ONLINE,
}

data class RecentReading(
    val kind: RecentReadingKind,
    val bookId: Long,
    val chapterId: Long = 0L,
    val title: String,
    val author: String? = null,
    val cover: String? = null,
    val subtitle: String,
    val progressPercent: Float = 0f,
    val lastReadAt: Long,
)
