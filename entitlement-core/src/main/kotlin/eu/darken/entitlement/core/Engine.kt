package eu.darken.entitlement.core

import eu.darken.entitlement.EntitlementView

data class EngineState<S>(val policy: PolicyState, val provider: S)

data class EngineStep<S>(val state: EngineState<S>, val effects: List<Effect>)

/**
 * One provider plus the policy, stepped together: a provider's updates reach the policy inside the same step, and
 * replies are built from the policy's view after all of them, so a Restore can't disagree with the gates.
 */
class Engine<S>(private val policy: Policy, private val provider: ProviderReducer<S>) {

    fun initial(): EngineState<S> = EngineState(PolicyState(), provider.initial())

    fun reduce(state: EngineState<S>, input: Input, now: Long): EngineStep<S> {
        val run = Run(state, now)
        if (input.isPolicyInput) run.toPolicy(input) else run.toProvider(input)
        return run.finish()
    }

    fun recover(state: EngineState<S>, now: Long): EngineStep<S> {
        val run = Run(state, now)
        run.apply(provider.recover(run.providerState, now))
        return run.finish()
    }

    fun derive(state: EngineState<S>, now: Long): EntitlementView = policy.derive(state.policy, now)

    fun graceStartsAt(state: EngineState<S>, now: Long): Long? = policy.graceStartsAt(state.policy, now)

    private inner class Run(state: EngineState<S>, private val now: Long) {
        var policyState = state.policy
        var providerState = state.provider
        private val effects = mutableListOf<Effect>()
        private val replies = mutableListOf<ProviderReply>()

        fun toPolicy(input: Input) {
            val step = policy.reduce(policyState, input, now)
            policyState = step.state
            step.effects.forEach { effect ->
                when (effect) {
                    Effect.StartProvider -> toProvider(Input.Start)
                    Effect.RevalidateProvider -> toProvider(Input.Foreground)
                    else -> effects += effect
                }
            }
        }

        fun toProvider(input: Input) = apply(provider.reduce(providerState, input, now))

        fun apply(step: ProviderStep<S>) {
            providerState = step.state
            step.updates.forEach {
                it.checkCoherent()
                toPolicy(Input.Update(it))
            }
            effects += step.effects
            replies += step.replies
        }

        fun finish(): EngineStep<S> {
            // The provider's final status is the one the view shows; it also carries changes without an answer
            // (a connection coming up, a pending payment).
            val status = provider.status(providerState)
            if (policyState.status != status) policyState = policyState.copy(status = status)
            val view = policy.derive(policyState, now)
            replies.forEach {
                effects += Effect.Reply(
                    it.requestId,
                    LookupReport(view, it.isComplete, it.failure, it.confirmedProducts, it.pendingProducts, it.detail),
                )
            }
            return EngineStep(EngineState(policyState, providerState), effects)
        }
    }
}
