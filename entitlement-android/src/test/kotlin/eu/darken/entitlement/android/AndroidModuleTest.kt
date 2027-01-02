package eu.darken.entitlement.android

import eu.darken.entitlement.Entitlement
import eu.darken.entitlement.EntitlementHooks
import eu.darken.entitlement.EntitlementView
import eu.darken.entitlement.FreeBasis
import eu.darken.entitlement.LogPriority
import eu.darken.entitlement.ProBasis
import eu.darken.entitlement.ProDecision
import eu.darken.entitlement.ProDisplay
import eu.darken.entitlement.ProGate
import eu.darken.entitlement.Source
import eu.darken.entitlement.foss.FossEntitlements
import eu.darken.entitlement.foss.FossUnlockResult
import eu.darken.entitlement.server.FailureKind
import eu.darken.entitlement.server.RecheckResult
import eu.darken.entitlement.server.ServerEntitlements
import eu.darken.entitlement.server.ServerOutcome
import eu.darken.entitlement.server.ServerReport
import eu.darken.entitlement.testing.FakeProDisplay
import eu.darken.entitlement.testing.FakeProGate
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AndroidModuleTest {
    @Test
    fun `the main process is the one with the app's process name`() {
        assertEquals(ProcessCheck.MAIN, MainProcess.check(APP, listOf { APP }))
        assertEquals(ProcessCheck.SECONDARY, MainProcess.check(APP, listOf { "$APP:isolated" }))
    }

    @Test
    fun `a source that throws or answers blank is skipped for the next one`() {
        assertEquals(ProcessCheck.SECONDARY, MainProcess.check(APP, listOf({ throw SecurityException("no access") }, { "$APP:isolated" })))
        assertEquals(ProcessCheck.MAIN, MainProcess.check(APP, listOf({ " " }, { null }, { APP })))
    }

    @Test
    fun `a process no source can name is unknown`() {
        assertEquals(ProcessCheck.UNKNOWN, MainProcess.check(APP, listOf({ null }, { throw IllegalStateException() })))
        assertEquals(ProcessCheck.UNKNOWN, MainProcess.check(APP, emptyList()))
    }

    @Test
    fun `outside the main process the FOSS flavor is inert and writes nothing`() = runTest {
        val logs = mutableListOf<LogPriority>()
        val hooks = object : EntitlementHooks {
            override fun log(priority: LogPriority, tag: String, message: () -> String) {
                logs += priority
            }

            override fun reportBug(error: Throwable) {}
        }
        val foss = fossEntitlements(isMain = false, hooks) { error("no store outside the main process") }
        assertIs<ProDecision.Unresolved>(foss.decide())
        assertEquals(FossUnlockResult.NotConfirmed, foss.persistUpgrade())
        assertEquals(listOf(LogPriority.WARN), logs)
    }

    @Test
    fun `in the main process the FOSS flavor is the real one`() {
        val real = object : FossEntitlements, ProDisplay by FakeProDisplay(VIEW),
            ProGate by FakeProGate(ProDecision.Granted(VIEW)) {
            override suspend fun persistUpgrade() = FossUnlockResult.Created
        }
        val hooks = object : EntitlementHooks {
            override fun log(priority: LogPriority, tag: String, message: () -> String) {}
            override fun reportBug(error: Throwable) {}
        }
        assertSame(real, fossEntitlements(isMain = true, hooks) { real })
    }

    @Test
    fun `outside the main process the server provider is inert, asks nothing and answers at once`() = runTest {
        val logs = mutableListOf<LogPriority>()
        val hooks = object : EntitlementHooks {
            override fun log(priority: LogPriority, tag: String, message: () -> String) {
                logs += priority
            }

            override fun reportBug(error: Throwable) {}
        }
        val server = serverEntitlements(isMain = false, Source("server"), hooks) { error("no store outside the main process") }
        assertIs<ProDecision.Unresolved>(server.decide())
        server.report(ServerReport(1, "installation-a", ServerOutcome.Grants(listOf("subscriber"))))
        server.demand()
        server.revalidate()
        val recheck = server.recheck()
        assertIs<RecheckResult.Failed>(recheck)
        assertEquals(FailureKind.NOT_READY, recheck.kind)
        assertEquals(Entitlement.Free(FreeBasis.NoHistory), server.snapshot().entitlement)
        assertEquals(Source("server"), server.snapshot().source)
        assertTrue("inert" in server.diagnostics())
        assertEquals(listOf(LogPriority.WARN), logs)
    }

    @Test
    fun `in the main process the server provider is the real one`() {
        val real = object : ServerEntitlements, ProDisplay by FakeProDisplay(VIEW),
            ProGate by FakeProGate(ProDecision.Granted(VIEW)) {
            override fun revalidate() {}
            override suspend fun recheck(timeoutMs: Long) = RecheckResult.Answered(VIEW)
            override fun demand() {}
            override fun report(report: ServerReport) {}
            override suspend fun diagnostics() = ""
        }
        val hooks = object : EntitlementHooks {
            override fun log(priority: LogPriority, tag: String, message: () -> String) {}
            override fun reportBug(error: Throwable) {}
        }
        assertSame(real, serverEntitlements(isMain = true, Source("server"), hooks) { real })
    }

    private companion object {
        const val APP = "eu.darken.app"

        val VIEW = EntitlementView(
            entitlement = Entitlement.Pro(ProBasis.Unlocked),
            settled = true,
            historyKnown = true,
            source = Source.FOSS,
        )
    }
}
