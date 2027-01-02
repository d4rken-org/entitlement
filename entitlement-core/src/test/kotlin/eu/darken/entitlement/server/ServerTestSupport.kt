package eu.darken.entitlement.server

import eu.darken.entitlement.EntitlementConfig
import eu.darken.entitlement.ProProduct
import eu.darken.entitlement.ProductType
import eu.darken.entitlement.core.Input
import eu.darken.entitlement.core.Record
import eu.darken.entitlement.core.RecordStorage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal const val FEEDER = "feeder"
internal const val SUBSCRIBER = "subscriber"

internal val SERVER_CONFIG = EntitlementConfig(
    listOf(ProProduct(FEEDER, ProductType.SUBSCRIPTION), ProProduct(SUBSCRIBER, ProductType.SUBSCRIPTION)),
)

internal fun grants(vararg ids: String) = ServerOutcome.Grants(ids.toList())
internal val TEMPORARY = ServerOutcome.Failed(FailureKind.TEMPORARY, "server_unavailable")
internal val NOT_READY = ServerOutcome.Failed(FailureKind.NOT_READY)
internal val REVOKED = ServerOutcome.Failed(FailureKind.REVOKED, "installation_revoked")

internal fun reported(attemptId: Long, outcome: ServerOutcome, owner: String? = "A"): Input =
    ServerInput.Reported(ServerReport(attemptId, owner, outcome))

/** Records what the provider asks for. [floor] is what the next demand returns; [demandFails] makes it throw. */
internal class FakeSource(var floor: Long = 0L, var demandFails: Boolean = false) : ServerSource {
    val revalidations = AtomicInteger()
    val demands = AtomicInteger()

    override fun revalidate() {
        revalidations.incrementAndGet()
    }

    override fun demandFresh(): Long {
        demands.incrementAndGet()
        if (demandFails) throw IllegalStateException("source down")
        return floor
    }
}

/** A history store whose reads run [read]; every write is kept. */
internal class FakeStorage(private val onRead: suspend () -> Record = { Record() }) : RecordStorage {
    val writes = CopyOnWriteArrayList<Record>()
    override suspend fun read(): Record = onRead()
    override suspend fun write(record: Record) {
        writes += record
    }
}
