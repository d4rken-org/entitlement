package eu.darken.entitlement.play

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

/** Where the Play history lives. The defaults are today's file. */
data class StorageOptions(
    /** The Preferences DataStore file, `<name>.preferences_pb` in the app's `datastore` directory. */
    val name: String = "settings_gplay",
    /** Moves every key of the SharedPreferences file of the same name into the DataStore on first read. */
    val sharedPrefsMigration: Boolean = false,
) {
    init {
        // A path would let two names reach one file past the one-opener registry.
        require(name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name) {
            "not a plain file name: $name"
        }
    }
}

internal object StoredKeys {
    val LAST_PRO_AT = longPreferencesKey("gplay.cache.lastProAt")
    val LAST_PRO_SKU = stringPreferencesKey("gplay.cache.lastProSku")
    val LAST_ABSENT_AT = longPreferencesKey("gplay.cache.lastAbsentAt")
    val PRO_UNCONFIRMED_AT = longPreferencesKey("gplay.cache.proUnconfirmedAt")

    /** When the corruption handler last replaced the file, for diagnostics: the history it held is gone. */
    val RECOVERED_AT = longPreferencesKey("gplay.cache.recoveredAt")
}

/** The [LegacyCodec] over a Preferences DataStore: one read, one `edit {}` transaction per write. */
internal class DataStoreRecordStorage(
    private val dataStore: DataStore<Preferences>,
    /** The scope [dataStore] was created with; a supervisor, so a failed read doesn't end it. */
    private val scope: CoroutineScope,
) : RecordStorage {
    override suspend fun read(): Record = LegacyCodec.decode(current().legacyKeys(strict = true))

    override suspend fun write(record: Record) {
        dataStore.edit { prefs ->
            val keys = LegacyCodec.encode(record, prefs.legacyKeys(strict = false))
            prefs[StoredKeys.LAST_PRO_AT] = keys.lastProAt
            prefs[StoredKeys.LAST_PRO_SKU] = keys.lastProSku
            prefs[StoredKeys.LAST_ABSENT_AT] = keys.lastAbsentAt
            prefs[StoredKeys.PRO_UNCONFIRMED_AT] = keys.proUnconfirmedAt
        }
    }

    /** When the file was last replaced because it couldn't be parsed, or null. */
    suspend fun recoveredAt(): Long? = (current().asMap()[StoredKeys.RECOVERED_AT] as? Long)?.takeIf { it > 0 }

    /**
     * DataStore 1.1 runs the first read, migrations included, under `withContext` on its own scope, which the
     * caller's timeout can't cancel; awaiting it from here can be. A read the caller gave up on finishes in the
     * background.
     */
    private suspend fun current(): Preferences = scope.async { dataStore.data.first() }.await()

    private companion object {
        /**
         * Strict (reads): a value of the wrong type under a key that decides the verdict or its window throws, so the
         * history counts as unreadable instead of as something it doesn't say (a lost absence would revive grace).
         * Lenient (writes): it counts as absent and is replaced, so the next successful write repairs the file.
         * The episode start only drives a hint and is never strict.
         */
        fun Preferences.legacyKeys(strict: Boolean): LegacyKeys {
            val raw = asMap()
            fun <T : Any> value(key: Preferences.Key<T>, type: Class<T>, absent: T, decisive: Boolean = true): T {
                val v = raw[key] ?: return absent
                @Suppress("UNCHECKED_CAST")
                if (type.isInstance(v)) return v as T
                if (strict && decisive) throw IOException("${key.name} holds a ${v::class.java.simpleName}")
                return absent
            }
            val long = Long::class.javaObjectType
            return LegacyKeys(
                lastProAt = value(StoredKeys.LAST_PRO_AT, long, 0L),
                lastProSku = value(StoredKeys.LAST_PRO_SKU, String::class.java, ""),
                lastAbsentAt = value(StoredKeys.LAST_ABSENT_AT, long, 0L),
                proUnconfirmedAt = value(StoredKeys.PRO_UNCONFIRMED_AT, long, 0L, decisive = false),
            )
        }
    }
}

/**
 * The record's DataStore. A file that can't be parsed is replaced with one holding only [StoredKeys.RECOVERED_AT]:
 * left in place it would fail every read for good, and Play re-confirms what it held. A file that can't be read (I/O)
 * is not replaced; the store keeps re-reading it.
 */
internal fun recordDataStore(
    produceFile: () -> File,
    migrations: List<DataMigration<Preferences>>,
    diagnostics: Diagnostics,
    clock: () -> Long,
    scope: CoroutineScope,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        diagnostics.log(LogPriority.WARN) { "billing history unreadable, replacing it: ${e::class.java.name}" }
        // 1 still marks the replacement when the clock fails or reads 0; a throwing handler would leave the file broken.
        val at = try {
            clock()
        } catch (_: Exception) {
            1L
        }
        preferencesOf(StoredKeys.RECOVERED_AT to at.coerceAtLeast(1L))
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
    private val open = HashMap<String, Pair<StorageOptions, T>>()

    @Synchronized
    fun obtain(options: StorageOptions, create: () -> T): T {
        open[options.name]?.let { (opened, instance) ->
            require(opened == options) { "${options.name} is already open with $opened" }
            return instance
        }
        return create().also { open[options.name] = options to it }
    }

    companion object {
        private val process = RecordDataStores<DataStoreRecordStorage>()

        fun open(context: Context, options: StorageOptions, hooks: EntitlementHooks, clock: () -> Long) =
            process.obtain(options) {
                val app = context.applicationContext
                val migrations = if (options.sharedPrefsMigration) {
                    listOf(SharedPreferencesMigration(app, options.name))
                } else {
                    emptyList()
                }
                val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
                val dataStore =
                    recordDataStore({ app.preferencesDataStoreFile(options.name) }, migrations, Diagnostics(hooks), clock, scope)
                DataStoreRecordStorage(dataStore, scope)
            }
    }
}
