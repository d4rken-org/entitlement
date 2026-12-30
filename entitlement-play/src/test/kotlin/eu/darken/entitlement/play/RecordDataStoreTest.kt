package eu.darken.entitlement.play

import android.content.SharedPreferences
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.ProState
import eu.darken.entitlement.core.PolicyCatalog
import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.Verdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The record against real Preferences DataStore files on the JVM: present, absent, undecodable, unreadable, and the key
 * sets and SharedPreferences of earlier app versions. "Old app" is a plain DataStore with the pre-library reader and
 * writers ([LegacyApp]) and no corruption handler.
 */
class RecordDataStoreTest {
    @TempDir
    lateinit var dir: File

    private val now = 100 * DAY
    private val catalog = PolicyCatalog.from(CONFIG)
    private val hooks = SyncHooks()

    private fun file(name: String = "settings_gplay") = File(dir, "$name.preferences_pb")

    /** Real I/O on DataStore's own dispatcher; bounded so a wedged file fails the test instead of hanging it. */
    private fun io(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(30_000L) { block() } }

    /** The library's DataStore on [file], closed afterwards so the next opener may use the file. */
    private suspend fun <T> library(
        file: File,
        migrations: List<DataMigration<Preferences>> = emptyList(),
        clock: () -> Long = { now },
        block: suspend (DataStoreRecordStorage) -> T,
    ): T {
        val job = SupervisorJob()
        return try {
            block(DataStoreRecordStorage(recordDataStore({ file }, migrations, Diagnostics(hooks), clock, CoroutineScope(Dispatchers.IO + job))))
        } finally {
            job.cancelAndJoin()
        }
    }

    private suspend fun <T> oldApp(file: File, block: suspend (DataStore<Preferences>) -> T): T {
        val job = SupervisorJob()
        return try {
            block(PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job), produceFile = { file }))
        } finally {
            job.cancelAndJoin()
        }
    }

    /** The bytes of a valid file the old app wrote, for putting in place while another DataStore holds the path. */
    private suspend fun oldAppBytes(write: suspend (DataStore<Preferences>) -> Unit): ByteArray {
        val scratch = file("scratch-${System.nanoTime()}")
        oldApp(scratch) { write(it) }
        return scratch.readBytes()
    }

    private fun graceNow(r: Record) = (r.verdict as? Verdict.Confirmed)?.let { now - it.at < catalog.graceMs(it.productId) } == true

    @Test
    fun `no file reads as no history, and the first write creates a file the old app reads`() = io {
        val f = file()
        library(f) { storage ->
            assertEquals(Record(), storage.read())
            assertNull(storage.recoveredAt())
            storage.write(Record(Verdict.Confirmed(now, IAP_ID)))
        }
        assertTrue(f.isFile)
        assertEquals(LegacyKeys(now, IAP_ID), oldApp(f) { LegacyApp.read(it) })
    }

    @Test
    fun `every pair of verdicts through the file decodes to the last one, and the old reader agrees`() = io {
        val verdicts = verdictsWithClockJumps(now)
        var i = 0
        for (first in verdicts) for (second in verdicts) {
            val f = file("pair-${i++}")
            library(f) {
                it.write(Record(first))
                it.write(Record(second))
            }
            val onDisk = oldApp(f) { LegacyApp.read(it) }
            assertEquals(LegacyCodec.encode(Record(second), LegacyCodec.encode(Record(first), LegacyKeys())), onDisk, "$first then $second")
            val decoded = library(f) { it.read() }
            when (second) {
                is Verdict.Confirmed -> assertEquals(second, decoded.verdict, "$first then $second")
                else -> assertIs<Verdict.Absent>(decoded.verdict, "$first then $second")
            }
            assertEquals(graceNow(decoded), LegacyApp.grace(onDisk, now), "$first then $second")
        }
    }

    @Test
    fun `the old writer after the library and the library after the old writer, through the file`() = io {
        val absentByLibrary = file("a")
        library(absentByLibrary) {
            it.write(Record(Verdict.Confirmed(now - DAY, SUB_ID)))
            it.write(Record(Verdict.Absent(now)))
        }
        oldApp(absentByLibrary) { LegacyApp.confirm(it, SUB_ID, now + DAY) }
        assertEquals(Verdict.Confirmed(now + DAY, SUB_ID), library(absentByLibrary) { it.read() }.verdict)

        val confirmedByLibrary = file("b")
        library(confirmedByLibrary) { it.write(Record(Verdict.Confirmed(now, IAP_ID))) }
        oldApp(confirmedByLibrary) { LegacyApp.absent(it, now + DAY) }
        assertIs<Verdict.Absent>(library(confirmedByLibrary) { it.read() }.verdict)

        val absentByOld = file("c")
        oldApp(absentByOld) {
            LegacyApp.confirm(it, SUB_ID, now - DAY)
            LegacyApp.absent(it, now)
        }
        library(absentByOld) { it.write(Record(Verdict.Confirmed(now + 1, SUB_ID))) }
        val keys = oldApp(absentByOld) { LegacyApp.read(it) }
        assertTrue(LegacyApp.grace(keys, now + 1))
        assertEquals(Verdict.Confirmed(now + 1, SUB_ID), library(absentByOld) { it.read() }.verdict)
    }

    @Test
    fun `the unconfirmed episode and the purchase date survive the trip both ways`() = io {
        val f = file()
        oldApp(f) {
            LegacyApp.confirm(it, SUB_ID, now - 2 * DAY)
            it.edit { prefs -> prefs[StoredKeys.PRO_UNCONFIRMED_AT] = now - DAY }
        }
        val read = library(f) { it.read() }
        assertEquals(Record(Verdict.Confirmed(now - 2 * DAY, SUB_ID), unconfirmedSince = now - DAY, everProAt = now - 2 * DAY), read)

        library(f) { it.write(Record(Verdict.Absent(now), unconfirmedSince = 0L, everProAt = now - 2 * DAY)) }
        assertEquals(LegacyKeys(now - 2 * DAY, SUB_ID, lastAbsentAt = now, proUnconfirmedAt = 0L), oldApp(f) { LegacyApp.read(it) })
    }

    @Test
    fun `the key sets of earlier app versions decode`() = io {
        // Only lastProAt: the schema before the SKU and the episode were stored.
        val proAtOnly = file("a")
        oldApp(proAtOnly) { it.edit { prefs -> prefs[StoredKeys.LAST_PRO_AT] = now - DAY } }
        assertEquals(Record(Verdict.Confirmed(now - DAY, ""), everProAt = now - DAY), library(proAtOnly) { it.read() })

        // No lastAbsentAt: a confirmation stays live until it expires.
        val noAbsence = file("b")
        oldApp(noAbsence) {
            it.edit { prefs ->
                prefs[StoredKeys.LAST_PRO_AT] = now - DAY
                prefs[StoredKeys.LAST_PRO_SKU] = IAP_ID
                prefs[StoredKeys.PRO_UNCONFIRMED_AT] = now - 1
            }
        }
        assertEquals(Record(Verdict.Confirmed(now - DAY, IAP_ID), now - 1, now - DAY), library(noAbsence) { it.read() })

        // A recovery marker from an app's own corruption handler, and keys nobody knows, are left alone.
        val marked = file("c")
        val other = stringPreferencesKey("somebody.else")
        oldApp(marked) {
            LegacyApp.confirm(it, SUB_ID, now - DAY)
            it.edit { prefs ->
                prefs[StoredKeys.RECOVERED_AT] = 1_234L
                prefs[other] = "kept"
            }
        }
        library(marked) {
            assertEquals(Verdict.Confirmed(now - DAY, SUB_ID), it.read().verdict)
            assertEquals(1_234L, it.recoveredAt())
            it.write(Record(Verdict.Absent(now), everProAt = now - DAY))
            assertEquals(1_234L, it.recoveredAt())
        }
        oldApp(marked) { assertEquals("kept", it.data.first()[other]) }
    }

    @Test
    fun `history in SharedPreferences from before DataStore moves into the file`() = io {
        val proAtOnly = FakeSharedPreferences(mutableMapOf("gplay.cache.lastProAt" to now - DAY))
        val f = file("a")
        library(f, listOf(SharedPreferencesMigration({ proAtOnly }))) {
            assertEquals(Verdict.Confirmed(now - DAY, ""), it.read().verdict)
        }
        assertTrue(proAtOnly.values.isEmpty())
        assertEquals(LegacyKeys(now - DAY), oldApp(f) { LegacyApp.read(it) })

        val threeKeys = FakeSharedPreferences(
            mutableMapOf(
                "gplay.cache.lastProAt" to now - DAY,
                "gplay.cache.lastProSku" to SUB_ID,
                "gplay.cache.proUnconfirmedAt" to now - 1,
            ),
        )
        library(file("b"), listOf(SharedPreferencesMigration({ threeKeys }))) {
            assertEquals(Record(Verdict.Confirmed(now - DAY, SUB_ID), now - 1, now - DAY), it.read())
        }
    }

    @Test
    fun `a file that can't be parsed is replaced with the recovery marker, and the replacement stands on its own`() = io {
        val f = file().apply { writeBytes(byteArrayOf(-1, -1, -1, -1, -1) + " not a proto".toByteArray()) }
        library(f, clock = { 1_234L }) {
            assertEquals(Record(), it.read())
            assertEquals(1_234L, it.recoveredAt())
            it.write(Record(Verdict.Confirmed(now, SUB_ID)))
        }
        assertTrue(hooks.logs.any { it.first == LogPriority.WARN && "replacing" in it.second && "CorruptionException" in it.second })
        // No handler: the file must be valid by itself.
        oldApp(f) {
            assertEquals(LegacyKeys(now, SUB_ID), LegacyApp.read(it))
            assertEquals(1_234L, it.data.first()[StoredKeys.RECOVERED_AT])
        }
    }

    @Test
    fun `a failing clock still lets the corruption handler replace the file`() = io {
        val f = file().apply { writeBytes(byteArrayOf(-1, -1, -1, -1, -1)) }
        library(f, clock = { throw IllegalStateException("clock") }) {
            assertEquals(Record(), it.read())
            assertEquals(1L, it.recoveredAt())
        }
    }

    @Test
    fun `a value of the wrong type reads as absent, and the next write replaces it`() = io {
        val f = file()
        oldApp(f) {
            it.edit { prefs ->
                prefs[stringPreferencesKey("gplay.cache.lastProAt")] = "garbage"
                prefs[longPreferencesKey("gplay.cache.lastProSku")] = 3L
                prefs[StoredKeys.LAST_ABSENT_AT] = now - 2 * DAY
            }
        }
        library(f) {
            assertEquals(Record(Verdict.Absent(now - 2 * DAY)), it.read())
            it.write(Record(Verdict.Confirmed(now, IAP_ID)))
        }
        assertEquals(LegacyKeys(now, IAP_ID, lastAbsentAt = now - 2 * DAY), oldApp(f) { LegacyApp.read(it) })
    }

    @Test
    fun `a file that can't be read is left in place, and a later read finds the history`() = io {
        val f = file().apply { mkdirs() } // exists, can't be opened as a file: an I/O failure, not corruption
        val valid = oldAppBytes { LegacyApp.confirm(it, SUB_ID, now - DAY) }
        library(f) { storage ->
            assertFailsWith<IOException> { storage.read() }
            assertTrue(f.isDirectory)
            assertNull(hooks.logs.firstOrNull { "replacing" in it.second })

            f.delete()
            f.writeBytes(valid)
            assertEquals(Verdict.Confirmed(now - DAY, SUB_ID), storage.read().verdict)
        }
    }

    @Test
    fun `a write that fails changes nothing, and a later write lands`() = io {
        val f = file()
        library(f) { storage ->
            storage.write(Record(Verdict.Confirmed(now - DAY, SUB_ID)))
            val blocker = File(dir, "settings_gplay.preferences_pb.tmp").apply { mkdirs() }
            assertFailsWith<IOException> { storage.write(Record(Verdict.Absent(now))) }
            assertEquals(Verdict.Confirmed(now - DAY, SUB_ID), storage.read().verdict)

            blocker.delete()
            storage.write(Record(Verdict.Absent(now), everProAt = now - DAY))
            assertIs<Verdict.Absent>(storage.read().verdict)
        }
        assertEquals(now, oldApp(f) { LegacyApp.read(it) }.lastAbsentAt)
    }

    @Test
    fun `the store re-reads a file it couldn't read and applies the history once it can`() = io {
        val f = file().apply { mkdirs() }
        val valid = oldAppBytes { LegacyApp.confirm(it, SUB_ID, now - DAY) }
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + job)
        try {
            val storage = DataStoreRecordStorage(recordDataStore({ f }, emptyList(), Diagnostics(hooks), { now }, CoroutineScope(Dispatchers.IO + job)))
            val stack = PlayStack(
                scope, CONFIG, FakePort(scope), storage, clock = { now }, hooks, FakeScheduler(),
                hydrationRetriesMs = List(50) { 100L }, dispatcher = Dispatchers.Default,
            )
            stack.start()
            while (hooks.logs.none { "operation failed" in it.second }) delay(10)
            assertTrue(!stack.store.snapshot().entitlement.isPro)

            f.delete()
            f.writeBytes(valid)
            val recovered = stack.store.views.first { it.entitlement.isPro }
            assertEquals(Entitlement.Pro(ProBasis.Grace(now - DAY + catalog.graceMs(SUB_ID))), recovered.entitlement)
            assertTrue(recovered.historyKnown)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun `one DataStore per file name in the process`() {
        val opener = RecordDataStores<Any>()
        val first = opener.obtain(StorageOptions()) { Any() }
        assertSame(first, opener.obtain(StorageOptions()) { error("opened twice") })
        assertFailsWith<IllegalArgumentException> { opener.obtain(StorageOptions(sharedPrefsMigration = true)) { Any() } }
        val other = opener.obtain(StorageOptions(name = "settings_other")) { Any() }
        assertTrue(other !== first)
    }
}

/** Hooks that tolerate DataStore's and the store's threads. */
private class SyncHooks : EntitlementHooks {
    val logs = CopyOnWriteArrayList<Pair<LogPriority, String>>()
    override fun log(priority: LogPriority, tag: String, message: () -> String) {
        logs += priority to message()
    }

    override fun reportBug(error: Throwable) {
        logs += LogPriority.ERROR to "bug: ${error::class.java.name}"
    }

    override fun onProStateChanged(state: ProState) {}
}

/** A map-backed SharedPreferences: the migration's source. */
private class FakeSharedPreferences(val values: MutableMap<String, Any?>) : SharedPreferences {
    override fun getAll(): Map<String, *> = values.toMap()
    override fun getString(key: String, defValue: String?) = values[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: Set<String>?) = values[key] as? Set<String> ?: defValues
    override fun getInt(key: String, defValue: Int) = values[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as? Boolean ?: defValue
    override fun contains(key: String) = key in values
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {}
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {}

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = mutableListOf<(MutableMap<String, Any?>) -> Unit>()
        private fun change(block: (MutableMap<String, Any?>) -> Unit) = apply { changes += block }
        override fun putString(key: String, value: String?) = change { it[key] = value }
        override fun putStringSet(key: String, values: Set<String>?) = change { it[key] = values }
        override fun putInt(key: String, value: Int) = change { it[key] = value }
        override fun putLong(key: String, value: Long) = change { it[key] = value }
        override fun putFloat(key: String, value: Float) = change { it[key] = value }
        override fun putBoolean(key: String, value: Boolean) = change { it[key] = value }
        override fun remove(key: String) = change { it.remove(key) }
        override fun clear() = change { it.clear() }
        override fun commit(): Boolean {
            changes.forEach { it(values) }
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
