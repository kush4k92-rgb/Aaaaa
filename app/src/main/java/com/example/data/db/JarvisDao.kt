package com.example.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface JarvisDao {
    // Threads
    @Query("SELECT * FROM chat_threads ORDER BY updatedAt DESC")
    fun observeThreads(): Flow<List<ChatThreadEntity>>

    @Query("SELECT * FROM chat_threads ORDER BY updatedAt DESC")
    suspend fun getAllThreadsOnce(): List<ChatThreadEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertThreadIfAbsent(thread: ChatThreadEntity): Long

    @Update
    suspend fun updateThread(thread: ChatThreadEntity)

    @Transaction
    suspend fun upsertThread(thread: ChatThreadEntity) {
        if (insertThreadIfAbsent(thread) == -1L) {
            updateThread(thread)
        }
    }

    @Query("DELETE FROM chat_threads WHERE id = :id")
    suspend fun deleteThread(id: String)

    // Messages
    @Query("SELECT * FROM chat_messages WHERE threadId = :threadId ORDER BY timestamp ASC")
    fun observeMessages(threadId: String): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages ORDER BY timestamp ASC")
    suspend fun getAllMessagesOnce(): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages WHERE threadId = :threadId ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentMessagesForThread(threadId: String, limit: Int): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ChatMessageEntity)

    @Query("DELETE FROM chat_messages WHERE threadId = :threadId")
    suspend fun clearThreadMessages(threadId: String)

    // Projects
    @Query("SELECT * FROM projects ORDER BY updatedAt DESC")
    fun observeProjects(): Flow<List<ProjectEntity>>

    @Query("SELECT * FROM projects ORDER BY updatedAt DESC")
    suspend fun getAllProjectsOnce(): List<ProjectEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProject(project: ProjectEntity)

    @Query("DELETE FROM projects WHERE id = :id")
    suspend fun deleteProject(id: String)

    // Tasks
    @Query("SELECT * FROM tasks ORDER BY isCompleted ASC, createdAt DESC")
    fun observeTasks(): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks ORDER BY createdAt DESC")
    suspend fun getAllTasksOnce(): List<TaskEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: TaskEntity)

    @Update
    suspend fun updateTask(task: TaskEntity)

    @Query("DELETE FROM tasks WHERE id = :id")
    suspend fun deleteTask(id: String)

    // Providers
    @Query(
        "SELECT * FROM provider_profiles ORDER BY isEnabled DESC, CASE WHEN pinOrder IS NULL THEN 9999 ELSE pinOrder END ASC, isDefault DESC, updatedAt DESC"
    )
    fun observeProviders(): Flow<List<ProviderProfileEntity>>

    @Query(
        "SELECT * FROM provider_profiles ORDER BY isEnabled DESC, CASE WHEN pinOrder IS NULL THEN 9999 ELSE pinOrder END ASC, isDefault DESC, updatedAt DESC"
    )
    suspend fun getAllProvidersOnce(): List<ProviderProfileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProvider(provider: ProviderProfileEntity)

    @Query("UPDATE provider_profiles SET isDefault = 0")
    suspend fun clearDefaultProvider()

    @Query("UPDATE provider_profiles SET isDefault = (id = :id)")
    suspend fun setDefaultProvider(id: String)

    @Query("UPDATE provider_profiles SET isEnabled = :enabled, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setProviderEnabled(id: String, enabled: Boolean, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE provider_profiles SET pinOrder = :pinOrder, isDefault = :isDefault, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateProviderPinState(
        id: String,
        pinOrder: Int?,
        isDefault: Boolean,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Transaction
    suspend fun applyPinPriorities(pinnedIdsInOrder: List<String>) {
        val all = getAllProvidersOnce()
        val now = System.currentTimeMillis()
        all.forEach { p ->
            val idx = pinnedIdsInOrder.indexOf(p.id)
            if (idx >= 0) {
                updateProviderPinState(p.id, pinOrder = idx + 1, isDefault = (idx == 0), updatedAt = now)
            } else {
                updateProviderPinState(p.id, pinOrder = null, isDefault = false, updatedAt = now)
            }
        }
    }

    @Transaction
    suspend fun toggleProviderPin(id: String) {
        val all = getAllProvidersOnce()
        val currentPinned = all.filter { it.pinOrder != null }
            .sortedWith(compareBy<ProviderProfileEntity> { it.pinOrder ?: Int.MAX_VALUE }.thenByDescending { it.isDefault })
            .map { it.id }
            .toMutableList()
        if (id in currentPinned) {
            currentPinned.remove(id)
        } else if (all.any { it.id == id }) {
            currentPinned.add(id)
        }
        applyPinPriorities(currentPinned)
    }

    @Transaction
    suspend fun moveProviderPriority(id: String, delta: Int) {
        val all = getAllProvidersOnce()
        val currentPinned = all.filter { it.pinOrder != null }
            .sortedWith(compareBy<ProviderProfileEntity> { it.pinOrder ?: Int.MAX_VALUE }.thenByDescending { it.isDefault })
            .map { it.id }
            .toMutableList()
        val idx = currentPinned.indexOf(id)
        if (idx < 0) return
        val targetIdx = (idx + delta).coerceIn(0, currentPinned.lastIndex)
        if (targetIdx == idx) return
        val item = currentPinned.removeAt(idx)
        currentPinned.add(targetIdx, item)
        applyPinPriorities(currentPinned)
    }

    @Transaction
    suspend fun promoteProviderToPrimary(id: String) {
        val all = getAllProvidersOnce()
        if (all.none { it.id == id }) return
        val currentPinned = all.filter { it.pinOrder != null }
            .sortedWith(compareBy<ProviderProfileEntity> { it.pinOrder ?: Int.MAX_VALUE }.thenByDescending { it.isDefault })
            .map { it.id }
            .toMutableList()
        currentPinned.remove(id)
        currentPinned.add(0, id)
        applyPinPriorities(currentPinned)
    }

    @Query("DELETE FROM provider_profiles WHERE id = :id")
    suspend fun deleteProvider(id: String)

    // Memories
    @Query("SELECT * FROM memories ORDER BY updatedAt DESC")
    fun observeMemories(): Flow<List<MemoryItemEntity>>

    @Query("SELECT * FROM memories ORDER BY updatedAt DESC")
    suspend fun getAllMemoriesOnce(): List<MemoryItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemory(item: MemoryItemEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteMemory(id: String)

    @Query("DELETE FROM memories")
    suspend fun clearMemories()

    // Skills
    @Query("SELECT * FROM skills ORDER BY isBuiltIn DESC, name ASC")
    fun observeSkills(): Flow<List<SkillEntity>>

    @Query("SELECT * FROM skills")
    suspend fun getAllSkillsOnce(): List<SkillEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSkill(skill: SkillEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSkillsIgnore(skills: List<SkillEntity>)

    @Query("UPDATE skills SET isEnabled = :enabled WHERE id = :id")
    suspend fun setSkillEnabled(id: String, enabled: Boolean)

    @Query("DELETE FROM skills WHERE id = :id AND isBuiltIn = 0")
    suspend fun deleteCustomSkill(id: String)

    // Knowledge Base
    @Query("SELECT * FROM knowledge_docs ORDER BY addedAt DESC")
    fun observeKnowledgeDocs(): Flow<List<KnowledgeDocEntity>>

    @Query("SELECT * FROM knowledge_docs")
    suspend fun getAllKnowledgeDocsOnce(): List<KnowledgeDocEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertKnowledgeDoc(doc: KnowledgeDocEntity)

    @Query("DELETE FROM knowledge_docs WHERE id = :id")
    suspend fun deleteKnowledgeDoc(id: String)

    // Studio Artifacts
    @Query("SELECT * FROM studio_artifacts ORDER BY createdAt DESC")
    fun observeStudioArtifacts(): Flow<List<StudioArtifactEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertStudioArtifact(artifact: StudioArtifactEntity)

    @Query("DELETE FROM studio_artifacts WHERE id = :id")
    suspend fun deleteStudioArtifact(id: String)
}
