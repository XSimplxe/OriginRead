package com.yuanyue.reader.core.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.yuanyue.reader.model.OnlineReadingProgressEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface OnlineReadingProgressDao {
    @Query("SELECT * FROM online_reading_progress ORDER BY updatedAt DESC LIMIT 20")
    fun observeRecent(): Flow<List<OnlineReadingProgressEntity>>

    @Query("SELECT * FROM online_reading_progress WHERE bookId = :bookId LIMIT 1")
    suspend fun getByBook(bookId: Long): OnlineReadingProgressEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(progress: OnlineReadingProgressEntity)

    @Query("DELETE FROM online_reading_progress WHERE bookId = :bookId")
    suspend fun deleteByBook(bookId: Long)
}
