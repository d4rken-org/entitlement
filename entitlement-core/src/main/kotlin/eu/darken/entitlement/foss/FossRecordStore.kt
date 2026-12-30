package eu.darken.entitlement.foss

/** What the app's codec reads from its unlock record. */
sealed interface FossRecord {
    data class Present(val upgradedAtMs: Long) : FossRecord

    /** A record is stored but no longer decodes. Still an unlock: it was written by a real sponsor return. */
    data object Undecodable : FossRecord

    /** No record is stored. */
    data object Absent : FossRecord
}

/** The app's codec over its unlock record. */
interface FossRecordStore {
    /** [FossRecord.Undecodable] for a raw key that is present but doesn't decode. Throws on an I/O failure. */
    suspend fun read(): FossRecord

    /**
     * One atomic check-and-create on the raw key (one DataStore `edit`): an existing record, readable or not, is kept
     * and returned; otherwise a record dated [nowMs] is written and returned as `Present(nowMs)`, which is how the
     * library tells a new unlock from a kept one. If the existence check fails it throws and writes nothing.
     */
    suspend fun createIfAbsent(nowMs: Long): FossRecord
}
