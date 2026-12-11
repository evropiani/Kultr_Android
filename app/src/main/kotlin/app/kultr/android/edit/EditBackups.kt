package app.kultr.android.edit

import android.content.Context
import app.kultr.core.api.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** A song's file as it was before an edit, kept on this phone for a week so the edit can be undone. */
@Serializable
data class EditBackup(
    val id: String,
    val profileId: String,
    val songId: String,
    val title: String,
    val artist: String? = null,
    /** Where the file is: a path on the file connection, or the file's address on this phone for music on the phone. */
    val remotePath: String,
    val local: Boolean,
    val fileName: String,
    /** When it was kept, in milliseconds. */
    val date: Long,
    val size: Long,
) {
    val expiry: Long get() = date + EditBackups.KEEP_DAYS * 24L * 3600 * 1000
}

/** The originals of edited songs. Each is deleted after [KEEP_DAYS] days. */
class EditBackups(context: Context) {
    private val directory = File(context.filesDir, "edit-backups").apply { mkdirs() }
    private val listFile = File(directory, "backups.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(EditBackup.serializer())

    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<EditBackup>> = _items.asStateFlow()

    private fun load(): List<EditBackup> =
        runCatching { json.decodeFromString(serializer, listFile.readText()) }.getOrDefault(emptyList())

    @Synchronized
    private fun persist(list: List<EditBackup>) {
        _items.value = list
        runCatching {
            val temp = File(directory, "backups.json.tmp")
            temp.writeText(json.encodeToString(serializer, list))
            temp.renameTo(listFile)
        }
    }

    fun fileFor(backup: EditBackup): File = File(directory, backup.fileName)

    /** Keeps a copy of [original] (a file that is about to be replaced). */
    @Synchronized
    fun add(original: File, song: Song, profileId: String, remotePath: String, local: Boolean): EditBackup {
        purge()
        val id = UUID.randomUUID().toString()
        val name = "$id.${original.extension.ifEmpty { "bin" }}"
        val target = File(directory, name)
        original.copyTo(target, overwrite = true)
        val backup = EditBackup(
            id = id,
            profileId = profileId,
            songId = song.id,
            title = song.title,
            artist = song.artist,
            remotePath = remotePath,
            local = local,
            fileName = name,
            date = System.currentTimeMillis(),
            size = target.length(),
        )
        persist(listOf(backup) + _items.value)
        return backup
    }

    @Synchronized
    fun remove(backup: EditBackup) {
        fileFor(backup).delete()
        persist(_items.value.filter { it.id != backup.id })
    }

    /** Deletes the copies older than a week (and files the list no longer knows). */
    @Synchronized
    fun purge() {
        val now = System.currentTimeMillis()
        val (expired, kept) = _items.value.partition { it.expiry < now }
        expired.forEach { fileFor(it).delete() }
        val known = kept.map { it.fileName }.toSet() + listFile.name
        directory.listFiles()?.forEach { if (it.name !in known) it.delete() }
        persist(kept)
    }

    val totalBytes: Long get() = _items.value.sumOf { it.size }

    companion object {
        const val KEEP_DAYS = 7
    }
}
