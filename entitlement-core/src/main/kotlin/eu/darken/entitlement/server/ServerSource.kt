package eu.darken.entitlement.server

/**
 * The app's side of the server provider. It owns HTTP, the session, retries, backoff and the spacing of requests; the
 * provider never calls the network and has no request timers. Both calls must return quickly and may come from any
 * thread.
 */
interface ServerSource {
    /** Re-check if the source's own rules say so (answer age, a waiting retry). Never bypasses a retry hold. */
    fun revalidate()

    /**
     * Guarantees an attempt that starts after this call, even if nobody waits for it, and returns N: that attempt's id
     * is greater than N, and so is only the id of an attempt that started after this call. E.g. the newest id allocated
     * before the call, 0 if none. Reports that arrive while it runs are applied after it returns.
     */
    fun demandFresh(): Long
}

/** One finished attempt. The source reports each attempt exactly once, an exception as [FailureKind.TEMPORARY]. */
data class ServerReport(
    /** Allocated when the attempt starts; strictly increasing within the process. The newest attempt wins. */
    val attemptId: Long,
    /** Whom the request was made as (the installation of the credentials used); null before one exists. */
    val owner: String?,
    val outcome: ServerOutcome,
)

sealed interface ServerOutcome {
    /**
     * A complete answer: the product ids the server grants now. Ids that aren't configured products grant nothing;
     * empty, or only unknown ids, is Free and ends grace.
     */
    data class Grants(val grants: List<String>) : ServerOutcome

    /** No answer this time. [code] is the server's error code, for diagnostics. */
    data class Failed(val kind: FailureKind, val code: String? = null) : ServerOutcome
}

enum class FailureKind {
    /** Network, server errors, rate limits, a failing session refresh: grace applies. */
    TEMPORARY,

    /** The source can't ask yet (no installation, privacy not accepted, deletion running): grace applies. */
    NOT_READY,

    /**
     * The installation is revoked: Free at once. It is stored as a complete Free answer, so grace ends for good and a
     * restart reads it as such; until a [ServerOutcome.Grants] report, this process shows it as unavailable.
     */
    REVOKED,
}
