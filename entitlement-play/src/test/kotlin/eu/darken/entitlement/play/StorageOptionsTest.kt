package eu.darken.entitlement.play

import eu.darken.entitlement.android.RecordFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StorageOptionsTest {
    @Test
    fun `the file is today's settings_gplay with its gplay cache keys`() {
        assertEquals(RecordFile("settings_gplay", "gplay.cache"), StorageOptions().recordFile())
        assertEquals(RecordFile("settings_other", "gplay.cache", sharedPrefsMigration = true), StorageOptions("settings_other", true).recordFile())
    }

    @Test
    fun `a storage name is a plain file name`() {
        for (name in listOf("", ".", "..", "./settings_gplay", "../settings_gplay", "a/b", "a\\b")) {
            assertFailsWith<IllegalArgumentException>(name) { StorageOptions(name = name) }
        }
    }
}
