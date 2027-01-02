package eu.darken.entitlement.android

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.RecordStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException

/** A provider's history file: a Preferences DataStore file and the prefix of its keys. */
data class RecordFile(
    /** The Preferences DataStore file, `<name>.preferences_pb` in the app's `datastore` directory. */
    val name: String,
    /** The keys are `<keyPrefix>.lastProAt` and so on. */
    val keyPrefix: String,
    /** Moves every key of the SharedPreferences file of the same name into the DataStore on first read. */
    val sharedPrefsMigration: Boolean = false,
    /**
     * Whether the file stores the history's owner, for a provider whose reports name one. A file without owners neither
     * reads nor writes `<keyPrefix>.owner`, so the server's history needs it: rename [SERVER] with `SERVER.copy(name = ...)`.
     */
    val owned: Boolean = false,
) {
    init {
        // A path would let two names reach one file past the one-opener registry.
        require(name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name) {
            "not a plain file name: $name"
        }
        require(keyPrefix.isNotBlank()) { "no key prefix" }
    }

    companion object {
        val SERVER = RecordFile(name = "entitlement_server", keyPrefix = "server.cache", owned = true)
    }
}

interface RecordFileStorage : RecordStorage {
    /** When the file was last replaced because it couldn't be parsed (the history it held is gone), or null. */
    suspend fun recoveredAt(): Long?
}

object RecordStorages {
    /**
     * The history in [file], opened on first use. One DataStore per file name in the process: opening a name again
     * returns the first storage, with the first caller's [hooks], and a different [RecordFile] for the same name is
     * refused. A DataStore file is safe for one process only: use the storage in the app's main process, and read it
     * only when the store asks (creating it reads nothing). Each provider needs a file of its own.
     */
    fun dataStore(context: Context, hooks: EntitlementHooks, file: RecordFile = RecordFile.SERVER): RecordFileStorage =
        RecordDataStores.open(context, file, hooks, System::currentTimeMillis)
}

internal class StoredKeys(prefix: String, owned: Boolean) {
    val lastProAt = longPreferencesKey("$prefix.lastProAt")
    val lastProSku = stringPreferencesKey("$prefix.lastProSku")
    val lastAbsentAt = longPreferencesKey("$prefix.lastAbsentAt")
    val proUnconfirmedAt = longPreferencesKey("$prefix.proUnconfirmedAt")
    val owner = if (owned) stringPreferencesKey("$prefix.owner") else null

    /** When the corruption handler last replaced the file, for diagnostics: the history it held is gone. */
    val recoveredAt = longPreferencesKey("$prefix.recoveredAt")
}

/** The [LegacyCodec] over a Preferences DataStore: one read, one `edit {}` transaction per write. */
internal class DataStoreRecordStorage(
    private val dataStore: DataStore<Preferences>,
    /** The scope [dataStore] was created with; a supervisor, so a failed read doesn't end it. */
    private val scope: CoroutineScope,
    private val keys: StoredKeys,
) : RecordFileStorage {
    override suspend fun read(): Record = LegacyCodec.decode(current().legacyKeys(strict = true))

    override suspend fun write(record: Record) {
        dataStore.edit { prefs ->
            val legacy = LegacyCodec.encode(record, prefs.legacyKeys(strict = false))
            prefs[keys.lastProAt] = legacy.lastProAt
            prefs[keys.lastProSku] = legacy.lastProSku
            prefs[keys.lastAbsentAt] = legacy.lastAbsentAt
            prefs[keys.proUnconfirmedAt] = legacy.proUnconfirmedAt
            keys.owner?.let { key -> if (legacy.owner != null) prefs[key] = legacy.owner else prefs.remove(key) }
        }
    }

    override suspend fun recoveredAt(): Long? = (current().asMap()[keys.recoveredAt] as? Long)?.takeIf { it > 0 }

    /**
     * DataStore 1.1 runs the first read, migrations included, under `withContext` on its own scope, which the
     * caller's timeout can't cancel; awaiting it from here can be. A read the caller gave up on finishes in the
     * background.
     */
    private suspend fun current(): Preferences = scope.async { dataStore.data.first() }.await()

    /**
     * Strict (reads): a value of the wrong type under a key that decides the verdict, its window or its owner throws, so
     * the history counts as unreadable instead of as something it doesn't say (a lost absence would revive grace).
     * Lenient (writes): it counts as absent and is replaced, so the next successful write repairs the file.
     * The episode start only drives a hint and is never strict.
     */
    private fun Preferences.legacyKeys(strict: Boolean): LegacyKeys {
        val raw = asMap()
        fun <T : Any> value(key: Preferences.Key<T>, type: Class<T>, decisive: Boolean = true): T? {
            val v = raw[key] ?: return null
            @Suppress("UNCHECKED_CAST")
            if (type.isInstance(v)) return v as T
            if (strict && decisive) throw IOException("${key.name} holds a ${v::class.java.simpleName}")
            return null
        }
        val long = Long::class.javaObjectType
        return LegacyKeys(
            lastProAt = value(keys.lastProAt, long) ?: 0L,
            lastProSku = value(keys.lastProSku, String::class.java) ?: "",
            lastAbsentAt = value(keys.lastAbsentAt, long) ?: 0L,
            proUnconfirmedAt = value(keys.proUnconfirmedAt, long, decisive = false) ?: 0L,
            owner = keys.owner?.let { value(it, String::class.java) },
        )
    }
}

/**
 * The record's DataStore. A file that can't be parsed is replaced with one holding only [StoredKeys.recoveredAt]: left
 * in place it would fail every read for good, and the provider re-confirms what it held. A file that can't be read
 * (I/O) is not replaced; the store keeps re-reading it.
 */
internal fun recordDataStore(
    produceFile: () -> File,
    keys: StoredKeys,
    migrations: List<DataMigration<Preferences>>,
    hooks: EntitlementHooks,
    clock: () -> Long,
    scope: CoroutineScope,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        // A throwing hook must not keep the file from being replaced.
        try {
            hooks.log(LogPriority.WARN, TAG) { "history unreadable, replacing it: ${e::class.java.name}" }
        } catch (_: Exception) {
        }
        // 1 still marks the replacement when the clock fails or reads 0; a throwing handler would leave the file broken.
        val at = try {
            clock()
        } catch (_: Exception) {
            1L
        }
        preferencesOf(keys.recoveredAt to at.coerceAtLeast(1L))
    },
    migrations = migrations,
    scope = scope,
    produceFile = produceFile,
)

/**
 * One DataStore per file name in the process. DataStore fails every access of a second instance on the same file
 * ("There are multiple DataStores active for the same file", DataStore 1.1), so a second opener's store would never
 * read its history. The first opener's hooks and clock stay with the file.
 */
internal class RecordDataStores<T : Any> {
    private val open = HashMap<String, Pair<RecordFile, T>>()

    @Synchronized
    fun obtain(file: RecordFile, create: () -> T): T {
        open[file.name]?.let { (opened, instance) ->
            require(opened == file) { "${file.name} is already open with $opened" }
            return instance
        }
        return create().also { open[file.name] = file to it }
    }

    companion object {
        private val process = RecordDataStores<DataStoreRecordStorage>()

        fun open(context: Context, file: RecordFile, hooks: EntitlementHooks, clock: () -> Long) =
            process.obtain(file) {
                val app = context.applicationContext
                val migrations = if (file.sharedPrefsMigration) {
                    listOf(SharedPreferencesMigration(app, file.name))
                } else {
                    emptyList()
                }
                val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                val keys = StoredKeys(file.keyPrefix, file.owned)
                val dataStore = recordDataStore({ app.preferencesDataStoreFile(file.name) }, keys, migrations, hooks, clock, scope)
                DataStoreRecordStorage(dataStore, scope, keys)
            }
    }
}

private const val TAG = "Entitlement"
