# entitlement

Pro entitlement for d4rken-org apps: one policy core that decides whether the user has Pro, a Google Play Billing
provider with its purchase flow, a FOSS provider for sponsor unlocks, and a server provider for apps whose server
decides Pro.

## Modules

| Artifact | Platform | Contents |
|---|---|---|
| `entitlement-core` | JVM | Policy core, the store, display and decision APIs, the FOSS and server adapters, test fakes |
| `entitlement-android` | Android | Main-process check, foreground re-checks, DataStore history storage, `FossEntitlements.create(context, ...)`, `ServerEntitlements.create(context, ...)` |
| `entitlement-play` | Android | Play Billing provider: connection, lookups, acknowledgements and their WorkManager safety net, purchase flow |

A FOSS build depends on `entitlement-android` only (it brings `entitlement-core`) and resolves no Play artifact.

## Installation

Published through [JitPack](https://jitpack.io). Pin a release tag.

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.d4rken-org.entitlement") }
        }
    }
}

// build.gradle.kts
dependencies {
    "gplayImplementation"("com.github.d4rken-org.entitlement:entitlement-play:<tag>")
    "fossImplementation"("com.github.d4rken-org.entitlement:entitlement-android:<tag>")
}
```

Consumers need at least Kotlin 2.2.10, minSdk 23, compileSdk 36, JVM target 17, coroutines 1.10, lifecycle-process
2.8.3, DataStore 1.1 and WorkManager 2.8.1. The Play module uses Play Billing 8.3.

## Play flavor

Build the instance once, in the app's DI graph:

```kotlin
val billing = PlayBilling.create(
    context = app,
    appScope = appScope,                  // lives as long as the process
    config = EntitlementConfig(
        products = listOf(
            ProProduct("upgrade.pro", ProductType.SUBSCRIPTION, offers = listOf(Offer("base"), Offer("base", "trial"))),
            ProProduct("app.iap.upgrade.pro", ProductType.ONE_TIME),
        ),
    ),
    hooks = hooks,                        // logging, bug reports, Pro-state history
    storage = StorageOptions(),           // settings_gplay; sharedPrefsMigration for apps that used SharedPreferences
    ackWorker = PurchaseAckWorker::class.java,
)
```

`products` lists every product that grants Pro, legacy ids included. Outside the main process `create()` returns an
inert instance that connects to nothing and never grants.

The app keeps its acknowledgement worker at its current class name; WorkManager stores that name with enqueued work.
Its `doWork()` delegates:

```kotlin
override suspend fun doWork(): Result = billing.runAckWork(inputData, runAttemptCount)
```

By default the library also schedules the worker at a 12-hour interval while the install's last Pro confirmation is
at most 90 days old, for purchases a recent buyer makes outside the app (e.g. resubscribing in the Play Store after
the subscription expired). Play refunds a new purchase that isn't acknowledged within 3 days of completing
([Notify Google the purchase was processed](https://developer.android.com/google/play/billing/integrate#notifying-google)),
and the user may not open the app in that time. A first purchase made outside the app (e.g. a promo code) isn't
covered. The sweep needs a network connection, and Doze and app standby can delay it
([Optimize for Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby)).

The library checks this when the history changes, when Play first answers, every hour and after each run of the
worker. It cancels the sweep once the last confirmation is more than 90 days old or the record has none, but only after
the first billing check in that process completed or failed and no worker run is still waiting for its own, since
either may bring a new confirmation. While the stored history can't be read,
it leaves the sweep as it is unless Pro is confirmed in the meantime. `periodicAckSweep = false` in `EntitlementConfig`
turns the sweep off; the next start cancels it.

An app that sets its own WorkManager configuration (e.g. for a worker factory) implements `Configuration.Provider` and
removes WorkManager's default initializer from its manifest, or the configuration doesn't take effect
([Custom WorkManager configuration](https://developer.android.com/develop/background-work/background-tasks/persistent/configuration/custom-configuration)).
Inside `<application>`, with `xmlns:tools="http://schemas.android.com/tools"` declared on `<manifest>`:

```xml
<provider
    android:name="androidx.startup.InitializationProvider"
    android:authorities="${applicationId}.androidx-startup"
    android:exported="false"
    tools:node="merge">
    <meta-data
        android:name="androidx.work.WorkManagerInitializer"
        android:value="androidx.startup"
        tools:node="remove" />
</provider>
```

On WorkManager 2.8.x, use `override fun getWorkManagerConfiguration()`: `Configuration.Provider` is a Java interface
there, and the `workManagerConfiguration` property form only compiles from 2.9 on.

### Display and decisions

- Rendering (badges, locked rows, the upgrade screen, themes, widgets) reads `ProDisplay`: `views`, `snapshot()`,
  `firstFrame()`. A display read never allows an action.
- Actions ask `ProGate`: `allows()` for ordinary Pro behavior, `decide()` where the free rule destroys or overwrites
  something. `decide()` can return `Unresolved`; never destroy data on it.

### Purchase flow

For the upgrade screen: `revalidate()` when it opens, `offers()` for prices, `purchaseStatus(target)` to explain a
locked button, `launch(activity, target, offer)` to buy (it runs the purchase check itself and returns a sealed
result), `restore()`, `purchaseOutcomes` for how a sheet ended without a purchase, and `busy` to pause purchase actions
while a launch runs, or while the library silently restores a product Play called already owned after the sheet
opened. Errors arrive as `BillingFailure`; the app maps them to its own messages.

The purchase check blocks a one-time product while any configured one-time product is owned, a legacy id included, and
a subscription while any configured product is owned. A subscription that no longer renews doesn't block a one-time
product; anything that still renews blocks both.

A sheet that Play ends with "already owned" reports its outcome once the library's silent lookup for the product
finished: `PurchaseOutcome.Kind.AlreadyOwned` if it was found (owned or pending), else `Kind.Failed` with
`BillingFailure.OwnershipMismatch` (Play's account owns it, the lookup didn't see it: typically another Google account)
or why the lookup failed.

`offers()` fails at once with `BillingFailure.Unavailable` while the connection's last failure was BILLING_UNAVAILABLE,
instead of waiting out its timeout. It still asks for a new connection, which a later call can use once it's up.

`PurchaseOutcome.Kind.PaymentDeclined` is BILLING_UNAVAILABLE ending a purchase attempt. It isn't a `BillingFailure`
and doesn't mark billing unavailable. Play may already have told the user, as with its "Declined" sheet for a declined
card.

A `RestoreResult.Inconclusive` with `partial = true` means the lookup replied and some product type answered without a
Pro purchase while another failed with `cause`. It's `false` when nothing answered, or when the call's own deadline ran
out first (`cause` is `Timeout`).

A `PurchaseOutcome`'s `launchId` is the open sheet's launch, or the latest sheet that opened in this process when the
library processed the callback. It's null if no sheet had opened yet. Apps can filter outcomes by the launch they're
waiting for, but Play's callbacks don't identify a launch, so a matching id isn't proof of origin.

## FOSS flavor

The app keeps its unlock record and plugs its codec in as a `FossRecordStore`:

```kotlin
val entitlements = FossEntitlements.create(app, appScope, EntitlementConfig(products = emptyList()), hooks, recordStore)
entitlements.persistUpgrade() // Created, AlreadyUnlocked or NotConfirmed
```

## Server provider

For an app whose server is the only Pro authority. The app keeps its HTTP client, session and request scheduling and
implements `ServerSource`; the library never calls the network:

```kotlin
val entitlements = ServerEntitlements.create(
    context = app,
    appScope = appScope,                  // lives as long as the process
    config = EntitlementConfig(
        products = listOf(ProProduct("feeder", ProductType.SUBSCRIPTION), ProProduct("subscriber", ProductType.SUBSCRIPTION)),
    ),
    hooks = hooks,
    source = source,                      // revalidate(), demandFresh()
    storage = storage,                    // see below
)

// In the source, once per finished attempt, in a finally:
entitlements.report(ServerReport(attemptId, owner = installationId, ServerOutcome.Grants(listOf("subscriber"))))
```

- `attemptId` is allocated when an attempt starts and increases within the process; the newest attempt wins, whatever
  order reports arrive in.
- `owner` is the installation the request was made as. A report for another owner than the stored history's starts
  an empty history, so a new installation gets no grace from an old one once it reports. Until then the stored history
  counts, so the storage should read another installation's history as empty. A report without an owner keeps the
  stored history.
- A `Grants` report without a configured product is Free and ends grace. `Failed(TEMPORARY)` and `Failed(NOT_READY)`
  withdraw the live answer: grace applies for the configured window after the last confirmation, and not while that
  confirmation is dated after the device's clock. `Failed(REVOKED)` is
  Free at once and is stored as a complete Free answer; until a `Grants` report, the process shows it as unavailable.
- `demandFresh()` returns N such that the attempt it guarantees, and only attempts that started after the call, have
  an id above N. `recheck()` waits for that attempt; `demand()` asks for it without waiting. Both leave the attempt to
  the source, also when the caller stops waiting.
- The store may call the source before `create()` returns, from another thread, so the source reaches the instance
  lazily (e.g. through a DI `Provider`).
- `ServerEntitlements.create(context, ...)` is in `entitlement-android`: call it once. Outside the main process it
  returns an inert instance that never calls the source or reads the storage. The pure JVM `create(scope, ...)` in
  `entitlement-core` takes any `RecordStorage`.
- `RecordStorages.dataStore(app, hooks)` is the history file, `entitlement_server` with `server.cache.*` keys and the
  owner. For another file name, use `RecordFile.SERVER.copy(name = ...)` so the owner is kept. Passed as it is, it counts a stored history until the first report names the current owner. If the app's
  installation can change while its data stays (a lost device key), wrap it in a `RecordStorage` that reads another
  installation's history as empty. The file is safe for one process only: use it, and any wrapper, in the main process,
  and read it only when the store asks. Exclude it from backup, since a restored device is a new installation.

## Tests in apps

`eu.darken.entitlement.testing` has `FakeProGate` and `FakeProDisplay` for the apps' unit tests.

`eu.darken.entitlement.play.testing.AckWorkFixture` builds the acknowledgement work the library enqueues (launch
watch, rescue, periodic sweep) through the library's own scheduler, given the app's ack worker class, its package name
and optionally a clock. It only builds the work. An app test initializes a test WorkManager with
`WorkManagerTestInitHelper` from `androidx.work:work-testing`, enqueues the request and satisfies its delay and
constraints with `TestDriver`. To check rollback compatibility, a test `WorkerFactory` resolves the persisted worker
class name to the previous release's implementation, and the test verifies that it runs the work.

Periodic work can survive a rollback: on a device with a recent Pro confirmation, a release from before the library
may leave it scheduled. Its input sets `purchase.ack.mode` to `periodic` and has no `purchase.ack.expiresAt` deadline,
so a worker that requires the deadline fails each run without sweeping. Check the fixture's `periodicSweep()` request
against the previous release's worker too.

```kotlin
val work = AckWorkFixture(PurchaseAckWorker::class.java, context.packageName)
    .rescue(System.currentTimeMillis() + 24 * 60 * 60_000L)
WorkManager.getInstance(context).enqueueUniqueWork(work.uniqueName, work.policy, work.request).result.get()
```

## R8

`entitlement-play` ships a consumer rule that keeps the names of all `ListenableWorker` subclasses, including the
non-public ones WorkManager's own rules leave out. Work already enqueued refers to the worker's name in the release that
enqueued it, so keep the ack worker's class and package name, and check the R8 mapping of the previous release if that
one was obfuscated.

`entitlement-play` also keeps the no-arg constructor of every `RoomDatabase` subclass, the app's own included: Room
creates WorkManager's database through that constructor by reflection, and the consumer rule of room-runtime 2.5.0
(pulled in by WorkManager 2.8.1) doesn't keep it.

## Building

JDK 21 and the Android SDK (compileSdk 36):

```sh
./gradlew :entitlement-core:build :entitlement-android:testDebugUnitTest :entitlement-play:testDebugUnitTest
```

## License

GPLv3, see [LICENSE](LICENSE).
