package eu.darken.entitlement.android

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
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.ProState
import eu.darken.entitlement.Source
import eu.darken.entitlement.core.Attempt
import eu.darken.entitlement.core.Effect
import eu.darken.entitlement.core.Engine
import eu.darken.entitlement.core.EntitlementStore
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.Policy
import eu.darken.entitlement.core.PolicyCatalog
import eu.darken.entitlement.core.ProviderDriver
import eu.darken.entitlement.core.ProviderReducer
import eu.darken.entitlement.core.ProviderStatus
import eu.darken.entitlement.core.ProviderStep
import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.RecordStorage
import eu.darken.entitlement.core.Verdict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The record against real Preferences DataStore files on the JVM: present, absent, undecodable, unreadable, older key
 * sets and SharedPreferences. "Old app" is a plain DataStore with [LegacyApp]'s reader and writers and no corruption
 * handler.
 */
class RecordDataStoreTest {
    @TempDir
    lateinit var dir: File

    private val now = 100 * DAY
    private val catalog = PolicyCatalog.from(CONFIG)
    private val hooks = SyncHooks()

    private fun file(name: String = "settings_gplay") = File(dir, "$name.preferences_pb")

    /** Real file I/O on Dispatchers.IO; bounded so a wedged file fails the test instead of hanging it. */
    private fun io(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(30_000L) { block() } }

    private fun storage(
        file: File,
        scope: CoroutineScope,
        migrations: List<DataMigration<Preferences>> = emptyList(),
        clock: () -> Long = { now },
        format: RecordFile = PLAY_FILE,
    ): DataStoreRecordStorage {
        val keys = StoredKeys(format.keyPrefix, format.owned)
        return DataStoreRecordStorage(recordDataStore({ file }, keys, migrations, hooks, clock, scope), scope, keys)
    }

    /** The library's DataStore on [file], closed afterwards so the next opener may use the file. */
    private suspend fun <T> library(
        file: File,
        migrations: List<DataMigration<Preferences>> = emptyList(),
        clock: () -> Long = { now },
        format: RecordFile = PLAY_FILE,
        block: suspend (DataStoreRecordStorage) -> T,
    ): T {
        val job = SupervisorJob()
        return try {
            block(storage(file, CoroutineScope(Dispatchers.IO + job), migrations, clock, format))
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

    /** A migration that hangs on first read until [release]; [entered] tells when it started. */
    private fun hangingMigration(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) =
        object : DataMigration<Preferences> {
            override suspend fun shouldMigrate(currentData: Preferences) = true
            override suspend fun migrate(currentData: Preferences): Preferences {
                entered.complete(Unit)
                release.await()
                return currentData
            }

            override suspend fun cleanUp() {}
        }

    /** A store whose provider does nothing but say that it started, which it does only once hydration was applied. */
    private fun store(scope: CoroutineScope, storage: RecordStorage, started: CompletableDeferred<Unit>, retriesMs: List<Long>) =
        EntitlementStore(
            scope,
            Engine(Policy(catalog, Source("test")), StartOnly),
            object : ProviderDriver<Boolean> {
                override fun run(effect: Effect, state: Boolean, post: (Input) -> Unit, scope: CoroutineScope, attempt: Attempt) =
                    (effect == Started).also { if (it) started.complete(Unit) }
            },
            storage,
            clock = { now },
            hooks,
            hydrationRetriesMs = retriesMs,
            dispatcher = Dispatchers.Default,
        )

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
            it.edit { prefs -> prefs[LegacyApp.PRO_UNCONFIRMED_AT] = now - DAY }
        }
        val read = library(f) { it.read() }
        assertEquals(Record(Verdict.Confirmed(now - 2 * DAY, SUB_ID), unconfirmedSince = now - DAY, everProAt = now - 2 * DAY), read)

        library(f) { it.write(Record(Verdict.Absent(now), unconfirmedSince = 0L, everProAt = now - 2 * DAY)) }
        assertEquals(LegacyKeys(now - 2 * DAY, SUB_ID, lastAbsentAt = now, proUnconfirmedAt = 0L), oldApp(f) { LegacyApp.read(it) })
    }

    @Test
    fun `an absence keeps the latest confirmation date not after it, and a restart reads that one`() = io {
        val hour = 60 * 60 * 1000L
        // A confirmation dated tomorrow in the file (the clock was ahead when it was written). This process confirmed
        // an hour ago without that write landing, then got a complete no-purchase answer.
        val f = file()
        oldApp(f) { LegacyApp.confirm(it, SUB_ID, now + DAY) }
        library(f) { it.write(Record(Verdict.Absent(now), everProAt = now - hour)) }
        val keys = oldApp(f) { LegacyApp.read(it) }
        assertEquals(now - hour, keys.lastProAt)
        assertEquals(false, LegacyApp.grace(keys, now))

        // The restart: the last confirmation it sees is the real one, not tomorrow.
        val job = SupervisorJob()
        try {
            val started = CompletableDeferred<Unit>()
            val restarted = store(CoroutineScope(Dispatchers.Default + job), storage(f, CoroutineScope(Dispatchers.IO + job)), started, emptyList())
            restarted.start()
            assertEquals(now - hour, restarted.knownEverProAt.first { it != null })
            assertEquals(Entitlement.Free(FreeBasis.ConfirmedAbsent), restarted.views.first { it.historyKnown }.entitlement)
        } finally {
            job.cancelAndJoin()
        }

        // What the merge keeps: the stored date for a record that never read it, the record's own when its
        // confirmation's write was conflated away.
        val unread = file("unread")
        oldApp(unread) { LegacyApp.confirm(it, SUB_ID, now - 10 * DAY) }
        library(unread) { it.write(Record(Verdict.Absent(now))) }
        assertEquals(now - 10 * DAY, library(unread) { it.read() }.everProAt)

        val conflated = file("conflated")
        oldApp(conflated) { LegacyApp.confirm(it, SUB_ID, now - 10 * DAY) }
        library(conflated) { it.write(Record(Verdict.Absent(now), everProAt = now - hour)) }
        assertEquals(now - hour, library(conflated) { it.read() }.everProAt)

        // Only dates after the absence: its own time keeps the bit.
        val onlyLater = file("only-later")
        oldApp(onlyLater) { LegacyApp.confirm(it, SUB_ID, now + DAY) }
        library(onlyLater) { it.write(Record(Verdict.Absent(now))) }
        val read = library(onlyLater) { it.read() }
        assertIs<Verdict.Absent>(read.verdict)
        assertEquals(now, read.everProAt)
    }

    @Test
    fun `partial key sets decode`() = io {
        // Only lastProAt: an unknown product, so the shorter window.
        val proAtOnly = file("a")
        oldApp(proAtOnly) { it.edit { prefs -> prefs[LegacyApp.LAST_PRO_AT] = now - DAY } }
        assertEquals(Record(Verdict.Confirmed(now - DAY, ""), everProAt = now - DAY), library(proAtOnly) { it.read() })

        // No lastAbsentAt: a confirmation stays live until it expires.
        val noAbsence = file("b")
        oldApp(noAbsence) {
            it.edit { prefs ->
                prefs[LegacyApp.LAST_PRO_AT] = now - DAY
                prefs[LegacyApp.LAST_PRO_SKU] = IAP_ID
                prefs[LegacyApp.PRO_UNCONFIRMED_AT] = now - 1
            }
        }
        assertEquals(Record(Verdict.Confirmed(now - DAY, IAP_ID), now - 1, now - DAY), library(noAbsence) { it.read() })

        // A recovery marker already in the file, and keys nobody knows, are left alone.
        val marked = file("c")
        val other = stringPreferencesKey("somebody.else")
        oldApp(marked) {
            LegacyApp.confirm(it, SUB_ID, now - DAY)
            it.edit { prefs ->
                prefs[LegacyApp.RECOVERED_AT] = 1_234L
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
            assertEquals(1_234L, it.data.first()[LegacyApp.RECOVERED_AT])
        }
    }

    @Test
    fun `a clock that fails or reads 0 still marks the replacement`() = io {
        for ((name, clock) in listOf<Pair<String, () -> Long>>("throws" to { throw IllegalStateException("clock") }, "zero" to { 0L })) {
            val f = file(name).apply { writeBytes(byteArrayOf(-1, -1, -1, -1, -1)) }
            library(f, clock = clock) {
                assertEquals(Record(), it.read(), name)
                assertEquals(1L, it.recoveredAt(), name)
            }
        }
    }

    @Test
    fun `an absence of the wrong type makes the history unreadable, and the next write repairs it`() = io {
        // Read as absent, it would revive the spent confirmation.
        val f = file()
        oldApp(f) {
            LegacyApp.confirm(it, SUB_ID, now - DAY)
            it.edit { prefs -> prefs[stringPreferencesKey("gplay.cache.lastAbsentAt")] = "garbage" }
        }
        library(f) {
            assertFailsWith<IOException> { it.read() }
            it.write(Record(Verdict.Absent(now), everProAt = now - DAY))
            assertIs<Verdict.Absent>(it.read().verdict)
        }
        val keys = oldApp(f) { LegacyApp.read(it) }
        assertEquals(now, keys.lastAbsentAt)
        assertTrue(!LegacyApp.grace(keys, now))
    }

    @Test
    fun `a confirmation or product of the wrong type makes the history unreadable`() = io {
        val stamps = file("a")
        oldApp(stamps) { it.edit { prefs -> prefs[stringPreferencesKey("gplay.cache.lastProAt")] = "garbage" } }
        library(stamps) {
            assertFailsWith<IOException> { it.read() }
            it.write(Record(Verdict.Confirmed(now, IAP_ID)))
            assertEquals(Verdict.Confirmed(now, IAP_ID), it.read().verdict)
        }
        assertEquals(LegacyKeys(now, IAP_ID), oldApp(stamps) { LegacyApp.read(it) })

        val product = file("b")
        oldApp(product) {
            it.edit { prefs ->
                prefs[LegacyApp.LAST_PRO_AT] = now - DAY
                prefs[longPreferencesKey("gplay.cache.lastProSku")] = 3L
            }
        }
        library(product) { assertFailsWith<IOException> { it.read() } }
    }

    @Test
    fun `an episode start of the wrong type reads as none`() = io {
        val f = file()
        oldApp(f) {
            LegacyApp.confirm(it, SUB_ID, now - DAY)
            it.edit { prefs -> prefs[stringPreferencesKey("gplay.cache.proUnconfirmedAt")] = "garbage" }
        }
        assertEquals(Record(Verdict.Confirmed(now - DAY, SUB_ID), everProAt = now - DAY), library(f) { it.read() })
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
    fun `a first read that hangs doesn't hold the caller past its bound, and finishes later`() = io {
        val f = file()
        oldApp(f) { LegacyApp.confirm(it, SUB_ID, now - DAY) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        library(f, listOf(hangingMigration(entered, release))) { storage ->
            try {
                val bounded = async { withTimeoutOrNull(200L) { storage.read() } }
                entered.await()
                assertNull(withTimeout(5_000L) { bounded.await() })
            } finally {
                release.complete(Unit)
            }
            assertEquals(Verdict.Confirmed(now - DAY, SUB_ID), storage.read().verdict)
        }
    }

    @Test
    fun `a first read that hangs doesn't hold back the provider`() = io {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + job)
        try {
            val storage = storage(file(), CoroutineScope(Dispatchers.IO + job), listOf(hangingMigration(entered, release)))
            val store = store(scope, storage, started, retriesMs = listOf(60_000L))
            store.start()
            entered.await()
            withTimeout(10_000L) { started.await() } // after the store's 2 s bound on the read
            assertTrue(!release.isCompleted) // the read still hangs
            assertTrue(!store.snapshot().historyKnown)
        } finally {
            release.complete(Unit)
            job.cancelAndJoin()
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
            val real = storage(f, CoroutineScope(Dispatchers.IO + job))
            val firstReadFailed = CompletableDeferred<Unit>()
            val retry = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            // Retries wait for the test, so none sees the file half replaced.
            val gated = object : RecordStorage {
                override suspend fun read(): Record {
                    if (reads.incrementAndGet() > 1) {
                        retry.await()
                        return real.read()
                    }
                    try {
                        return real.read()
                    } catch (e: IOException) {
                        firstReadFailed.complete(Unit)
                        throw e
                    }
                }

                override suspend fun write(record: Record) = real.write(record)
            }
            val started = CompletableDeferred<Unit>()
            val store = store(scope, gated, started, retriesMs = List(5) { 100L })
            store.start()
            firstReadFailed.await()
            started.await()
            assertTrue(!store.snapshot().historyKnown)

            f.delete()
            f.writeBytes(valid)
            retry.complete(Unit)
            val recovered = store.views.first { it.entitlement.isPro }
            assertEquals(Entitlement.Pro(ProBasis.Grace(now - DAY + catalog.graceMs(SUB_ID))), recovered.entitlement)
            assertTrue(recovered.historyKnown)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun `the server's history and owner live under its own keys, and a Play file's keys mean nothing to it`() = io {
        val f = file(RecordFile.SERVER.name)
        val record = Record(Verdict.Confirmed(now, "subscriber"), everProAt = now, owner = "installation-a")
        library(f, format = RecordFile.SERVER) {
            it.write(record)
            assertEquals(record, it.read())
        }
        oldApp(f) {
            val raw = it.data.first().asMap().mapKeys { (key, _) -> key.name }
            assertEquals("installation-a", raw["server.cache.owner"])
            assertEquals(now, raw["server.cache.lastProAt"])
            assertTrue(raw.keys.none { key -> key.startsWith("gplay.") })
        }

        val playHistory = file("restored")
        oldApp(playHistory) { LegacyApp.confirm(it, SUB_ID, now - DAY) }
        assertEquals(Record(), library(playHistory, format = RecordFile.SERVER) { it.read() })
    }

    @Test
    fun `the server's default file`() {
        assertEquals(RecordFile("entitlement_server", "server.cache", owned = true), RecordFile.SERVER)
    }

    @Test
    fun `a corrupt server file gets the server's recovery marker`() = io {
        val f = file(RecordFile.SERVER.name).apply { writeBytes(byteArrayOf(-1, -1, -1, -1, -1)) }
        library(f, clock = { 1_234L }, format = RecordFile.SERVER) {
            assertEquals(Record(), it.read())
            assertEquals(1_234L, it.recoveredAt())
            it.write(Record(Verdict.Confirmed(now, "subscriber"), everProAt = now, owner = "installation-a"))
        }
        oldApp(f) { assertEquals(1_234L, it.data.first()[longPreferencesKey("server.cache.recoveredAt")]) }
        assertEquals("installation-a", library(f, format = RecordFile.SERVER) { it.read() }.owner)
    }

    @Test
    fun `a corruption handler whose hook throws still replaces the file`() = io {
        val f = file().apply { writeBytes(byteArrayOf(-1, -1, -1, -1, -1)) }
        val throwing = object : EntitlementHooks {
            override fun log(priority: LogPriority, tag: String, message: () -> String) = throw IllegalStateException("hook")
            override fun reportBug(error: Throwable) {}
        }
        val job = SupervisorJob()
        try {
            val scope = CoroutineScope(Dispatchers.IO + job)
            val keys = StoredKeys(PLAY_PREFIX, owned = false)
            val storage = DataStoreRecordStorage(recordDataStore({ f }, keys, emptyList(), throwing, { 1_234L }, scope), scope, keys)
            assertEquals(Record(), storage.read())
            assertEquals(1_234L, storage.recoveredAt())
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun `a Play file neither reads nor touches a key named like an owner`() = io {
        for (value in listOf<Any>("someone", 3L)) {
            val f = file("owner-$value")
            oldApp(f) {
                LegacyApp.confirm(it, SUB_ID, now - DAY)
                it.edit { prefs ->
                    when (value) {
                        is String -> prefs[stringPreferencesKey("gplay.cache.owner")] = value
                        else -> prefs[longPreferencesKey("gplay.cache.owner")] = value as Long
                    }
                }
            }
            library(f) {
                assertEquals(Record(Verdict.Confirmed(now - DAY, SUB_ID), everProAt = now - DAY), it.read())
                it.write(Record(Verdict.Absent(now), everProAt = now - DAY))
            }
            oldApp(f) { assertEquals(value, it.data.first().asMap().entries.single { e -> e.key.name == "gplay.cache.owner" }.value) }
        }
    }

    @Test
    fun `a Play file never gets an owner key`() = io {
        val f = file()
        library(f) {
            it.write(Record(Verdict.Confirmed(now - DAY, SUB_ID)))
            it.write(Record(Verdict.Absent(now), everProAt = now - DAY))
        }
        oldApp(f) { assertTrue(it.data.first().asMap().keys.none { key -> key.name.endsWith(".owner") }) }
    }

    @Test
    fun `a new owner's record keeps nothing of the previous owner's history`() = io {
        val f = file(RecordFile.SERVER.name)
        library(f, format = RecordFile.SERVER) {
            it.write(Record(Verdict.Confirmed(now - DAY, "subscriber"), everProAt = now - DAY, owner = "installation-a"))
            it.write(Record(owner = "installation-b"))
            assertEquals(Record(owner = "installation-b"), it.read())
        }
    }

    @Test
    fun `a server file under another name keeps the owner like the default one`() = io {
        val custom = RecordFile.SERVER.copy(name = "custom_server")
        val record = Record(Verdict.Confirmed(now, "subscriber"), everProAt = now, owner = "installation-a")
        val f = file(custom.name)
        library(f, format = custom) { it.write(record) }
        assertEquals(record, library(f, format = custom) { it.read() })
    }

    @Test
    fun `an owner's reset whose earlier write never landed leaves no older confirmation behind`() = io {
        // A confirmed, then reset to B (that write conflated away), then reset back to A: only the last write lands.
        val f = file(RecordFile.SERVER.name)
        library(f, format = RecordFile.SERVER) {
            it.write(Record(Verdict.Confirmed(now - DAY, "subscriber"), everProAt = now - DAY, owner = "installation-a"))
            it.write(Record(owner = "installation-a"))
            assertEquals(Record(owner = "installation-a"), it.read())
        }
    }

    @Test
    fun `a record without an owner adds to the stored owner's history`() = io {
        val f = file(RecordFile.SERVER.name)
        library(f, format = RecordFile.SERVER) {
            it.write(Record(Verdict.Confirmed(now - DAY, "subscriber"), everProAt = now - DAY, owner = "installation-a"))
            it.write(Record(Verdict.Absent(now)))
            assertEquals(Record(Verdict.Absent(now), everProAt = now - DAY, owner = "installation-a"), it.read())
        }
    }

    @Test
    fun `an owner of the wrong type makes the history unreadable, and the next write repairs it`() = io {
        val f = file(RecordFile.SERVER.name)
        oldApp(f) {
            it.edit { prefs ->
                prefs[longPreferencesKey("server.cache.lastProAt")] = now - DAY
                prefs[longPreferencesKey("server.cache.owner")] = 3L
            }
        }
        library(f, format = RecordFile.SERVER) {
            assertFailsWith<IOException> { it.read() }
            it.write(Record(owner = "installation-b"))
            assertEquals(Record(owner = "installation-b"), it.read())
        }
    }

    @Test
    fun `one DataStore per file name in the process`() {
        val opener = RecordDataStores<Any>()
        val first = opener.obtain(PLAY_FILE) { Any() }
        assertSame(first, opener.obtain(PLAY_FILE) { error("opened twice") })
        assertFailsWith<IllegalArgumentException> { opener.obtain(PLAY_FILE.copy(sharedPrefsMigration = true)) { Any() } }
        assertFailsWith<IllegalArgumentException> { opener.obtain(PLAY_FILE.copy(keyPrefix = RecordFile.SERVER.keyPrefix)) { Any() } }
        assertFailsWith<IllegalArgumentException> { opener.obtain(PLAY_FILE.copy(owned = true)) { Any() } }
        val other = opener.obtain(RecordFile.SERVER) { Any() }
        assertTrue(other !== first)
    }

    @Test
    fun `a storage name is a plain file name`() {
        for (name in listOf("", ".", "..", "./settings_gplay", "../settings_gplay", "a/b", "a\\b")) {
            assertFailsWith<IllegalArgumentException>(name) { RecordFile(name = name, keyPrefix = PLAY_PREFIX) }
        }
        for (prefix in listOf("", " ")) {
            assertFailsWith<IllegalArgumentException>("prefix '$prefix'") { RecordFile(name = "settings_x", keyPrefix = prefix) }
        }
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
