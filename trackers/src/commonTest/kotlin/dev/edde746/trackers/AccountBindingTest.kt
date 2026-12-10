package dev.edde746.trackers

import dev.edde746.trackers.anilist.AnilistProvider
import dev.edde746.trackers.catalog.TrackerCatalogProvider
import dev.edde746.trackers.client.ScriptedService
import dev.edde746.trackers.mal.MalProvider
import dev.edde746.trackers.mdblist.MdblistProvider
import dev.edde746.trackers.ratings.TrackerRatingsProvider
import dev.edde746.trackers.simkl.SimklProvider
import dev.edde746.trackers.trakt.TraktProvider
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/** An account binds only to its own service's provider: another service's would send its token to the wrong service. */
class AccountBindingTest {
    /** An account of [service] whose token must never be asked for. */
    private class Account(override val service: TrackerService) : TrackerCredentials {
        override suspend fun accessToken(): String = error("token asked for")

        override suspend fun refreshAfterUnauthorized(rejected: String): String = error("token asked for")

        override suspend fun invalidate(rejected: String) = error("token asked for")
    }

    @Test
    fun everyAccountFactoryRefusesAnotherServicesAccount() = runTest {
        val service = ScriptedService(this) { error("no request expected") }
        val now = { 1_790_000_000L }
        val trakt = TraktProvider(service.http(TrackerService.TRAKT), "client-id", null, now)
        val simkl = SimklProvider(service.http(TrackerService.SIMKL), "client-id", null, TrackerApp("app", "1"), Duration.ZERO, now)
        val mdblist = MdblistProvider(service.http(TrackerService.MDBLIST), "client-id", now)
        val mal = MalProvider(service.http(TrackerService.MYANIMELIST), "client-id", now)
        val anilist = AnilistProvider(service.http(TrackerService.ANILIST), now)
        val clients: Map<TrackerProvider, (TrackerCredentials) -> Any> = mapOf(
            trakt to trakt::client,
            simkl to simkl::client,
            mdblist to mdblist::client,
            mal to mal::client,
            anilist to anilist::client,
        )
        for ((provider, client) in clients) {
            for (other in TrackerService.entries - provider.service) {
                val account = Account(other)
                val factories = listOf<Pair<String, () -> Any>>(
                    "tracker" to { provider.tracker(account) },
                    "catalog" to { (provider as TrackerCatalogProvider).catalog(account) },
                    "ratings" to { (provider as TrackerRatingsProvider).ratings(account) },
                    "client" to { client(account) },
                )
                for ((name, factory) in factories) {
                    val refused = assertFailsWith<IllegalArgumentException>("${provider.service.id} $name with a ${other.id} account") { factory() }
                    assertEquals("a ${other.id} account can't be used with ${provider.service.id}", refused.message)
                }
            }
            // Its own service's account binds, still without asking for a token.
            val own = Account(provider.service)
            provider.tracker(own)
            client(own)
        }
        assertEquals(emptyList(), service.requests)
    }
}
