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
import kotlinx.coroutines.flow.first
import java.io.File

/** Where the Play history lives. */
internal data class StorageOptions(
    /** The Preferences DataStore file, `<name>.preferences_pb` in the app's `datastore` directory. */
    val name: String = "settings_gplay",
    /** Moves the keys of the SharedPreferences file of the same name into the DataStore on first read. */
    val sharedPrefsMigration: Boolean = false,
)

internal object StoredKeys {
    val LAST_PRO_AT = longPreferencesKey("gplay.cache.lastProAt")
    val LAST_PRO_SKU = stringPreferencesKey("gplay.cache.lastProSku")
    val LAST_ABSENT_AT = longPreferencesKey("gplay.cache.lastAbsentAt")
    val PRO_UNCONFIRMED_AT = longPreferencesKey("gplay.cache.proUnconfirmedAt")

    /** When the corruption handler replaced the file: an empty history after it is not a never-bought install. */
    val RECOVERED_AT = longPreferencesKey("gplay.cache.recoveredAt")
}

/** The [LegacyCodec] over a Preferences DataStore: one read, one `edit {}` transaction per write. */
internal class DataStoreRecordStorage(private val dataStore: DataStore<Preferences>) : RecordStorage {

    override suspend fun read(): Record = LegacyCodec.decode(dataStore.data.first().legacyKeys())

    override suspend fun write(record: Record) {
        dataStore.edit { prefs ->
            val keys = LegacyCodec.encode(record, prefs.legacyKeys())
            prefs[StoredKeys.LAST_PRO_AT] = keys.lastProAt
            prefs[StoredKeys.LAST_PRO_SKU] = keys.lastProSku
            prefs[StoredKeys.LAST_ABSENT_AT] = keys.lastAbsentAt
            prefs[StoredKeys.PRO_UNCONFIRMED_AT] = keys.proUnconfirmedAt
        }
    }

    /** When the file was last replaced because it couldn't be parsed, or null. For the debug-log header. */
    suspend fun recoveredAt(): Long? = (dataStore.data.first().asMap()[StoredKeys.RECOVERED_AT] as? Long)?.takeIf { it > 0 }

    private companion object {
        /**
         * A value of the wrong type reads as absent instead of throwing, so the next write replaces it. Throwing would
         * fail every read and every write of this file for good, like a corrupt file without the handler.
         */
        fun Preferences.legacyKeys(): LegacyKeys {
            val raw = asMap()
            fun long(key: Preferences.Key<Long>) = raw[key] as? Long ?: 0L
            return LegacyKeys(
                lastProAt = long(StoredKeys.LAST_PRO_AT),
                lastProSku = raw[StoredKeys.LAST_PRO_SKU] as? String ?: "",
                lastAbsentAt = long(StoredKeys.LAST_ABSENT_AT),
                proUnconfirmedAt = long(StoredKeys.PRO_UNCONFIRMED_AT),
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
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        diagnostics.log(LogPriority.WARN) { "billing history unreadable, replacing it: ${e::class.java.name}" }
        // 1 still marks the replacement when the clock fails; a throwing handler would leave the file broken.
        val at = try {
            clock()
        } catch (_: Exception) {
            1L
        }
        preferencesOf(StoredKeys.RECOVERED_AT to at)
    },
    migrations = migrations,
    scope = scope,
    produceFile = produceFile,
)

/**
 * One DataStore per file name in the process. DataStore fails every access of a second instance on the same file
 * ("There are multiple DataStores active for the same file", DataStore 1.1), so a second opener's store would never
 * read its history.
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
                DataStoreRecordStorage(
                    recordDataStore({ app.preferencesDataStoreFile(options.name) }, migrations, Diagnostics(hooks), clock),
                )
            }
    }
}
