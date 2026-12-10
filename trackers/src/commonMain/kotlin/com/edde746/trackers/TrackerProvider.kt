package com.edde746.trackers

import com.edde746.trackers.anilist.AnilistProvider
import com.edde746.trackers.mal.MalProvider
import com.edde746.trackers.mdblist.MdblistProvider
import com.edde746.trackers.simkl.SimklProvider
import com.edde746.trackers.trakt.TraktProvider
import io.ktor.client.HttpClient

/**
 * One tracker service's implementation. Each service package provides one ([trackerProvider]). Every provider also
 * has a read side ([com.edde746.trackers.catalog.TrackerCatalogProvider]) and publishes scores
 * ([com.edde746.trackers.ratings.TrackerRatingsProvider]).
 */
interface TrackerProvider {
    val service: TrackerService

    val signIn: TrackerSignIn

    /** `null` when the service's tokens don't refresh (AniList's last a year, then the user signs in again). */
    val refresher: TokenRefresher?

    /** The write side of the account behind [credentials]. A new instance per connection (see [Tracker]). */
    fun tracker(credentials: TrackerCredentials): Tracker

    /** Revokes [session] at the service on disconnect. Best effort: failures are logged, never thrown. */
    suspend fun revoke(session: TrackerSession)
}

/** How the app names itself to a service that asks every request to (Simkl's `app-name` and `app-version`). */
data class TrackerApp(val name: String, val version: String)

/**
 * [service]'s provider as the app [app], registered with the service as [clientId] (ignored for AniList, which takes
 * none). An answer whose body is longer than [maxBodyBytes] fails as [TrackerException.Network].
 */
fun trackerProvider(http: HttpClient, service: TrackerService, clientId: String, app: TrackerApp, maxBodyBytes: Long): TrackerProvider =
    when (service) {
        TrackerService.TRAKT -> TraktProvider(http, clientId, maxBodyBytes)
        TrackerService.SIMKL -> SimklProvider(http, clientId, app, maxBodyBytes)
        TrackerService.MDBLIST -> MdblistProvider(http, clientId, maxBodyBytes)
        TrackerService.MYANIMELIST -> MalProvider(http, clientId, maxBodyBytes)
        TrackerService.ANILIST -> AnilistProvider(http, maxBodyBytes)
    }
