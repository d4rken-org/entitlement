package eu.darken.entitlement.play

import eu.darken.entitlement.android.RecordFile

/** Where the Play history lives. The defaults are today's file. */
data class StorageOptions(
    /** The Preferences DataStore file, `<name>.preferences_pb` in the app's `datastore` directory. */
    val name: String = "settings_gplay",
    /** Moves every key of the SharedPreferences file of the same name into the DataStore on first read. */
    val sharedPrefsMigration: Boolean = false,
) {
    internal val file: RecordFile = RecordFile(name, keyPrefix = "gplay.cache", sharedPrefsMigration = sharedPrefsMigration)
}
