package com.eka.scribesdk.data.local.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.eka.scribesdk.data.local.db.entity.AudioChunkEntity
import com.eka.scribesdk.data.local.db.entity.SessionEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioChunkDaoTest {

    @Test
    fun anUploadedChunkStaysUploaded() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ScribeDatabase::class.java).build()
        try {
            db.sessionDao().insert(SessionEntity(sessionId = "s", createdAt = 0, updatedAt = 0, state = "RECORDING"))
            val dao = db.audioChunkDao()
            dao.insert(
                AudioChunkEntity(
                    chunkId = "c", sessionId = "s", chunkIndex = 0, filePath = "", fileName = "",
                    startTimeMs = 0, endTimeMs = 1, durationMs = 1, createdAt = 0
                )
            )
            dao.updateStateAndIncrementRetry("c", "FAILED")
            dao.updateState("c", "SUCCESS")
            dao.updateState("c", "IN_PROGRESS")
            dao.updateStateAndIncrementRetry("c", "FAILED")
            assertEquals("SUCCESS", dao.getByChunkId("c")?.uploadState)
        } finally {
            db.close()
        }
    }
}
