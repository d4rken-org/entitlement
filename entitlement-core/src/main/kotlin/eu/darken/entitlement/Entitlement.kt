package eu.darken.entitlement

/** The one answer every gate reads. */
sealed interface Entitlement {
    val isPro: Boolean

    data class Pro(val basis: ProBasis) : Entitlement {
        override val isPro = true
    }

    data class Free(val basis: FreeBasis) : Entitlement {
        override val isPro = false
    }
}

sealed interface ProBasis {
    /** A known Pro product is in the provider's current answer. */
    data class Confirmed(val productIds: List<String>) : ProBasis

    /** No current answer, but a confirmation within the grace window. Free again at [untilMs]. */
    data class Grace(val untilMs: Long) : ProBasis

    /** A confirmation that doesn't expire: the FOSS unlock record, current or remembered. */
    data object Unlocked : ProBasis
}

enum class FreeBasis {
    /** No current answer: the stored history hasn't been read yet, or deriving the answer failed. */
    Loading,
    NoHistory,
    HistoryExpired,
    ConfirmedAbsent,
    Unavailable,
}
