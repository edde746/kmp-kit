package dev.edde746.trackers

import dev.edde746.trackers.anilist.AnilistProvider
import dev.edde746.trackers.client.TrackerHttp
import dev.edde746.trackers.mal.MalProvider
import dev.edde746.trackers.mdblist.MdblistProvider
import dev.edde746.trackers.simkl.SimklProvider
import dev.edde746.trackers.trakt.TraktProvider
import io.ktor.client.HttpClient

/**
 * One tracker service's implementation. Each service package provides one ([trackerProvider]). Every provider also
 * has a read side ([dev.edde746.trackers.catalog.TrackerCatalogProvider]) and publishes scores
 * ([dev.edde746.trackers.ratings.TrackerRatingsProvider]).
 */
public interface TrackerProvider {
    public val service: TrackerService

    public val signIn: TrackerSignIn

    /** `null` when the service's tokens don't refresh (AniList's last a year, then the user signs in again). */
    public val refresher: TokenRefresher?

    /**
     * The write side of the account behind [credentials]. A new instance per connection (see [Tracker]).
     *
     * @throws IllegalArgumentException when [credentials] are another service's account.
     */
    public fun tracker(credentials: TrackerCredentials): Tracker

    /** Revokes [session] at the service on disconnect, where it can be. Best effort: failures are logged, never thrown. */
    public suspend fun revoke(session: TrackerSession)

    /**
     * [session] comes from a sign-in the service is retiring (Simkl's AUTH V1): it keeps working, and the app can offer
     * the user to sign in again.
     */
    public fun isLegacy(session: TrackerSession): Boolean = false
}

/** How the app names itself to the services: Simkl's `app-name` and `app-version`, and the default user agent. */
public class TrackerApp(public val name: String, public val version: String) {
    override fun equals(other: Any?): Boolean = other is TrackerApp && name == other.name && version == other.version

    override fun hashCode(): Int = name.hashCode() * 31 + version.hashCode()

    override fun toString(): String = "TrackerApp(name=$name, version=$version)"
}

/**
 * What every provider shares: the app's Ktor [http] client (its engine, TLS and proxy; the library never closes it),
 * the [app] it names itself as, the cap on one answer's body ([maxBodyBytes]; a longer answer fails as
 * [TrackerException.Network]), the `User-Agent` every request carries ([userAgent], `null` to leave the client's own),
 * and where log lines go ([logger]).
 */
public class TrackerSetup(
    public val http: HttpClient,
    public val app: TrackerApp,
    public val maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,
    public val userAgent: String? = "${app.name}/${app.version}",
    public val logger: TrackerLogger = TrackerLogger.NONE,
) {
    internal fun http(service: TrackerService): TrackerHttp =
        TrackerHttp(http, service, maxBodyBytes = maxBodyBytes, userAgent = userAgent, log = Log(logger))

    public companion object {
        /** 32 MiB: far above the longest list a service sends whole (Simkl's plan-to-watch). */
        public const val DEFAULT_MAX_BODY_BYTES: Long = 32L * 1024 * 1024
    }
}

/**
 * [service]'s provider with the defaults of its options, registered with the service as [clientId]: required by every
 * service but AniList, which takes none. Trakt's client secret and Simkl's legacy registration go to the providers'
 * own constructors.
 *
 * @throws IllegalArgumentException when [clientId] is missing for a service that needs one, or [service] is unknown.
 */
public fun trackerProvider(setup: TrackerSetup, service: TrackerService, clientId: String? = null): TrackerProvider {
    fun id(): String = requireNotNull(clientId?.takeIf { it.isNotBlank() }) { "${service.id} needs a client id" }
    return when (service) {
        TrackerService.TRAKT -> TraktProvider(setup, id())
        TrackerService.SIMKL -> SimklProvider(setup, id())
        TrackerService.MDBLIST -> MdblistProvider(setup, id())
        TrackerService.MYANIMELIST -> MalProvider(setup, id())
        TrackerService.ANILIST -> AnilistProvider(setup)
        else -> throw IllegalArgumentException("no provider for ${service.id}")
    }
}
