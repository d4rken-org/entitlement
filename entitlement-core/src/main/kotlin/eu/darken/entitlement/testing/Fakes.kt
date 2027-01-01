package eu.darken.entitlement.testing

import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** For the apps' unit tests: answers every [decide] with [decision]. */
class FakeProGate(decision: ProDecision) : ProGate {
    /** Set from the test, read wherever [decide] runs. */
    @Volatile
    var decision: ProDecision = decision


    override suspend fun decide(): ProDecision = decision
}

/** For the apps' unit tests: [view] is what every display read returns; setting it publishes it on [views]. */
class FakeProDisplay(view: EntitlementView) : ProDisplay {
    private val state = MutableStateFlow(view)

    var view: EntitlementView
        get() = state.value
        set(value) {
            state.value = value
        }

    override val views: StateFlow<EntitlementView> = state
    override fun snapshot(): EntitlementView = state.value
    override suspend fun firstFrame(): EntitlementView = state.value
}
