package com.dongpiandi.kuaishoutv.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.dongpiandi.kuaishoutv.CardItem
import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.ShortVideo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
internal data class LocalCreator(
    val id: String,
    val name: String,
    val updatedAt: Long,
    val videos: List<ShortVideo> = emptyList(),
    val room: LiveRoom? = null,
    val addedAt: Long = updatedAt,
    val source: String = if (room != null) "live" else "video",
    val avatarUrl: String? = if (source == "live") room?.ownerAvatarUrl else videos.firstOrNull()?.authorAvatarUrl,
) {
    val lastVideoId: String? get() = videos.firstOrNull()?.id
}

internal class LocalFollowStore(context: Context) {
    private val legacy = context.getSharedPreferences("kuaishou_tv_local_follows", Context.MODE_PRIVATE)
    private val format = ListSerializer(LocalCreator.serializer())
    private val videoFormat = ListSerializer(ShortVideo.serializer())
    private val lock = Any()
    private val database = AuthorDatabase(context.applicationContext)
    private val mutableCreators = MutableStateFlow(readCreators())
    val creators = mutableCreators.asStateFlow()

    fun canFollow(card: CardItem) = creatorId(card) != null
    fun isFollowing(card: CardItem) = mutableCreators.value.any { it.id == creatorId(card) }

    fun toggle(card: CardItem): Boolean? = synchronized(lock) {
        val id = creatorId(card) ?: return@synchronized null
        val current = mutableCreators.value
        if (current.any { it.id == id }) {
            remove(id)
            false
        } else {
            val creator = LocalCreator(
                id, card.author.ifBlank { id }, System.currentTimeMillis(),
                videos = listOfNotNull(card.video), room = card.liveRoom,
            )
            database.writableDatabase.insertOrThrow("followed_author", null, creator.values())
            mutableCreators.value = listOf(creator) + current
            true
        }
    }

    fun remove(creatorId: String) = synchronized(lock) {
        val current = mutableCreators.value
        if (current.any { it.id == creatorId }) {
            database.writableDatabase.delete("followed_author", "authorId = ?", arrayOf(creatorId))
            mutableCreators.value = current.filterNot { it.id == creatorId }
        }
    }

    fun observeVideos(videos: List<ShortVideo>) = synchronized(lock) {
        if (videos.isEmpty() || mutableCreators.value.isEmpty()) return@synchronized
        val byCreator = videos.groupBy { it.creatorId() }
        val now = System.currentTimeMillis()
        val current = mutableCreators.value
        val next = current.map { creator ->
            val incoming = byCreator[creator.id].orEmpty()
            if (incoming.isEmpty()) creator
            else {
                val existingIds = creator.videos.mapTo(HashSet()) { it.id }
                val fresh = incoming.filter { existingIds.add(it.id) }
                val newerById = incoming.associateBy { it.id }
                val recent = (fresh + creator.videos.map { newerById[it.id] ?: it }).take(6)
                creator.copy(
                    name = incoming.first().authorName.ifBlank { creator.name },
                    videos = recent,
                    updatedAt = if (fresh.isEmpty()) creator.updatedAt else now,
                    avatarUrl = if (creator.source == "video") incoming.first().authorAvatarUrl ?: creator.avatarUrl
                        else creator.avatarUrl,
                )
            }
        }
        publishChanges(current, next)
    }

    fun observeRooms(rooms: List<LiveRoom>) = synchronized(lock) {
        val current = mutableCreators.value
        if (rooms.isEmpty() || current.none { it.source == "live" }) return@synchronized
        val byCreator = rooms.filter { it.webRid.isNotBlank() }.associateBy { it.webRid }
        val now = System.currentTimeMillis()
        val next = current.map { creator ->
            val room = byCreator[creator.id]
            if (creator.source != "live" || room == null) creator else creator.copy(
                name = room.ownerName.ifBlank { creator.name },
                room = room,
                updatedAt = if (creator.room?.id != room.id) now else creator.updatedAt,
                avatarUrl = room.ownerAvatarUrl ?: creator.avatarUrl,
            )
        }
        publishChanges(current, next)
    }

    private fun publishChanges(previous: List<LocalCreator>, next: List<LocalCreator>) {
        val changes = next.filterIndexed { index, creator -> creator != previous[index] }
        if (changes.isEmpty()) return
        database.writableDatabase.inTransaction {
            changes.forEach { update("followed_author", it.values(), "authorId = ?", arrayOf(it.id)) }
        }
        mutableCreators.value = next.sortedByDescending { it.updatedAt }
    }

    private fun readCreators(): List<LocalCreator> {
        val db = database.writableDatabase
        legacy.getString("creators", null)?.let { snapshot ->
            val previous = runCatching { Json.decodeFromString(format, snapshot) }.getOrNull()
            if (previous != null) {
                db.inTransaction {
                    previous.forEach {
                        insertWithOnConflict("followed_author", null, it.values(), SQLiteDatabase.CONFLICT_IGNORE)
                    }
                }
                legacy.edit().remove("creators").commit()
            }
        }
        return db.query("followed_author",
            arrayOf("authorId", "authorName", "authorAvatarUrl", "source", "lastSeenAt", "addedAt", "videos", "room"),
            null, null, null, null, "lastSeenAt DESC, addedAt DESC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val videos = runCatching { Json.decodeFromString(videoFormat, cursor.getString(6)) }.getOrDefault(emptyList())
                    val room = cursor.getString(7)?.let { runCatching { Json.decodeFromString<LiveRoom>(it) }.getOrNull() }
                    add(LocalCreator(cursor.getString(0), cursor.getString(1), cursor.getLong(4), videos, room,
                        cursor.getLong(5), cursor.getString(3), cursor.getString(2)))
                }
            }
        }
    }

    private fun LocalCreator.values() = ContentValues().apply {
        put("authorId", id)
        put("authorName", name)
        put("authorAvatarUrl", avatarUrl)
        put("source", source)
        put("lastVideoId", lastVideoId)
        put("lastSeenAt", updatedAt)
        put("addedAt", addedAt)
        put("videos", Json.encodeToString(videoFormat, videos))
        put("room", room?.let { Json.encodeToString(LiveRoom.serializer(), it) })
    }

    private fun creatorId(card: CardItem) = card.video?.creatorId()
        ?: card.liveRoom?.webRid?.takeIf(String::isNotBlank)

    companion object {
        fun ShortVideo.creatorId() = authorSecUid.ifBlank { authorUid }.takeIf(String::isNotBlank)
    }
}

private class AuthorDatabase(context: Context) : SQLiteOpenHelper(context, "local_follow.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE followed_author (
                authorId TEXT PRIMARY KEY NOT NULL,
                authorName TEXT NOT NULL,
                authorAvatarUrl TEXT,
                source TEXT NOT NULL CHECK(source IN ('video', 'live')),
                lastVideoId TEXT,
                lastSeenAt INTEGER NOT NULL,
                addedAt INTEGER NOT NULL,
                videos TEXT NOT NULL,
                room TEXT
            )""".trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}

private inline fun SQLiteDatabase.inTransaction(action: SQLiteDatabase.() -> Unit) {
    beginTransaction()
    try {
        action()
        setTransactionSuccessful()
    } finally {
        endTransaction()
    }
}
