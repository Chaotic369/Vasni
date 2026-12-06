package com.vani.app.data

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

val AppJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

@Entity(tableName = "apps") data class AppRow(@PrimaryKey val packageName: String, val label: String, val manual: Boolean)
@Entity(tableName = "actions") data class ActionRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val packageName: String, val name: String,
    val stepsJson: String, val phrasesJson: String, val createdAt: Long,
)
@Entity(tableName = "aliases") data class AliasRow(@PrimaryKey val alias: String, val contactName: String, val number: String)
@Entity(tableName = "runs") data class RunRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val at: Long, val title: String, val ok: Boolean, val detail: String,
)

@Dao interface VaniDao {
    @Query("SELECT * FROM apps ORDER BY label COLLATE NOCASE") fun apps(): Flow<List<AppRow>>
    @Query("SELECT * FROM apps") suspend fun appsNow(): List<AppRow>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putApp(a: AppRow)
    @Query("DELETE FROM apps WHERE packageName=:p") suspend fun delApp(p: String)
    @Query("DELETE FROM actions WHERE packageName=:p") suspend fun delActionsOf(p: String)
    @Query("SELECT * FROM actions ORDER BY name COLLATE NOCASE") fun actions(): Flow<List<ActionRow>>
    @Query("SELECT * FROM actions") suspend fun actionsNow(): List<ActionRow>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putAction(a: ActionRow): Long
    @Query("DELETE FROM actions WHERE id=:id") suspend fun delAction(id: Long)
    @Query("SELECT * FROM aliases ORDER BY alias") fun aliases(): Flow<List<AliasRow>>
    @Query("SELECT * FROM aliases") suspend fun aliasesNow(): List<AliasRow>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putAlias(a: AliasRow)
    @Query("DELETE FROM aliases WHERE alias=:a") suspend fun delAlias(a: String)
    @Query("SELECT * FROM runs ORDER BY at DESC LIMIT 30") fun runs(): Flow<List<RunRow>>
    @Insert suspend fun putRun(r: RunRow)
    @Query("DELETE FROM runs") suspend fun clearRuns()
}

@Database(entities = [AppRow::class, ActionRow::class, AliasRow::class, RunRow::class], version = 1, exportSchema = false)
abstract class VaniDb : RoomDatabase() {
    abstract fun dao(): VaniDao
    companion object { fun build(c: Context) = Room.databaseBuilder(c, VaniDb::class.java, "vani.db").build() }
}

fun ActionRow.toDef() = ActionDef(
    id, packageName, name,
    runCatching { AppJson.decodeFromString<List<Step>>(stepsJson) }.getOrDefault(emptyList()),
    runCatching { AppJson.decodeFromString<List<String>>(phrasesJson) }.getOrDefault(emptyList()),
)
fun ActionDef.toRow() = ActionRow(id, packageName, name, AppJson.encodeToString(steps), AppJson.encodeToString(phrases), System.currentTimeMillis())
