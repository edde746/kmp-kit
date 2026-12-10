package dev.edde746.trackers

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * An RFC 8628 device code: the user enters [userCode] at [verificationUrl] (or scans [verificationUrlComplete] as a QR
 * code, where the service offers one); the app polls every [intervalSeconds] until [expiresInSeconds] pass.
 * [toString] leaves the codes out.
 */
public class DeviceCodeGrant(
    public val deviceCode: String,
    public val userCode: String,
    public val verificationUrl: String,
    public val verificationUrlComplete: String? = null,
    public val expiresInSeconds: Long,
    public val intervalSeconds: Long,
) {
    override fun equals(other: Any?): Boolean = other is DeviceCodeGrant && deviceCode == other.deviceCode &&
        userCode == other.userCode && verificationUrl == other.verificationUrl &&
        verificationUrlComplete == other.verificationUrlComplete && expiresInSeconds == other.expiresInSeconds &&
        intervalSeconds == other.intervalSeconds

    override fun hashCode(): Int = deviceCode.hashCode()

    override fun toString(): String = "DeviceCodeGrant(expiresIn=$expiresInSeconds, interval=$intervalSeconds)"
}

/** One poll of a device code's token endpoint. */
public sealed interface DevicePoll {
    /** The user hasn't approved yet. */
    public data object Pending : DevicePoll

    /**
     * Poll less often: the interval grows by [DeviceCodePoller.SLOW_DOWN_STEP] (RFC 8628 §3.5 `slow_down`, also after
     * a request that got no answer), and the next poll waits at least [retryAfter] where the service named one (an
     * HTTP 429's `Retry-After`).
     */
    public class SlowDown(public val retryAfter: Duration? = null) : DevicePoll {
        override fun toString(): String = "SlowDown(retryAfter=$retryAfter)"
    }

    public data object Denied : DevicePoll

    public data object Expired : DevicePoll

    /** Approved: the token endpoint's answer. */
    public class Success(public val token: JsonObject) : DevicePoll {
        override fun toString(): String = "Success"
    }
}

/** The RFC 8628 poll loop shared by the device-code services. */
public object DeviceCodePoller {
    public val SLOW_DOWN_STEP: Duration = 5.seconds

    /**
     * Waits [DeviceCodeGrant.intervalSeconds] and asks [probe], until it answers [DevicePoll.Success],
     * [DevicePoll.Denied] or [DevicePoll.Expired], or the code's lifetime is over ([DevicePoll.Expired]). Nothing is
     * asked once the code has expired: a wait that would end past the lifetime ends at it, and a probe still running
     * then is cancelled. Cancelling the caller stops it.
     */
    public suspend fun poll(grant: DeviceCodeGrant, timeSource: TimeSource = TimeSource.Monotonic, probe: suspend () -> DevicePoll): DevicePoll {
        var interval = grant.intervalSeconds.coerceAtLeast(1).seconds
        var wait = interval
        val deadline = timeSource.markNow() + grant.expiresInSeconds.seconds
        while (true) {
            val left = -deadline.elapsedNow()
            if (wait >= left) {
                if (left.isPositive()) delay(left)
                return DevicePoll.Expired
            }
            delay(wait)
            val event = withTimeoutOrNull(-deadline.elapsedNow()) { probe() } ?: return DevicePoll.Expired
            wait = when (event) {
                is DevicePoll.Success, DevicePoll.Denied, DevicePoll.Expired -> return event
                is DevicePoll.SlowDown -> {
                    interval += SLOW_DOWN_STEP
                    event.retryAfter?.takeIf { it > interval } ?: interval
                }
                DevicePoll.Pending -> interval
            }
        }
    }
}

/**
 * Where the OAuth relay sends the user: [url] shown as a QR code
 * and a link for another device, whose page asks to confirm; [browserUrl] for this device's own browser, which comes
 * back to the app with `state` = [browserState] (both null where the device has no browser to come back from).
 */
public class RelayStart(
    public val session: String,
    public val url: String,
    public val browserUrl: String? = null,
    public val browserState: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is RelayStart && session == other.session && url == other.url &&
        browserUrl == other.browserUrl && browserState == other.browserState

    override fun hashCode(): Int = ((session.hashCode() * 31 + url.hashCode()) * 31 + browserUrl.hashCode()) * 31 + browserState.hashCode()

    override fun toString(): String = "RelayStart"
}

/** The relay's answer once the user authorized. [toString] leaves the tokens out. */
public class RelayResult(public val accessToken: String, public val refreshToken: String? = null, public val expiresInSeconds: Long? = null) {
    override fun equals(other: Any?): Boolean = other is RelayResult && accessToken == other.accessToken &&
        refreshToken == other.refreshToken && expiresInSeconds == other.expiresInSeconds

    override fun hashCode(): Int = (accessToken.hashCode() * 31 + refreshToken.hashCode()) * 31 + expiresInSeconds.hashCode()

    override fun toString(): String = "RelayResult(expiresIn=$expiresInSeconds)"
}

/** The OAuth relay's client, for MyAnimeList and AniList, whose secrets only the relay holds. */
public interface OAuthRelay {
    /**
     * Opens a relay session for [service]; with [redirectUri] (this device's browser comes back there) its start has
     * [RelayStart.browserUrl]. @throws TrackerException.SignIn when the relay can't serve it.
     */
    public suspend fun start(service: TrackerService, redirectUri: String?): RelayStart

    /**
     * Long-polls [session] (opened for [service]) until the user authorized on another device and confirmed there (the
     * tokens), declined (`null`), or the session ended ([TrackerException.SignIn]). Transient failures are retried
     * inside; cancelling the caller stops it.
     */
    public suspend fun poll(service: TrackerService, session: String): RelayResult?

    /**
     * The tokens of [session] for the [proof] this device's own browser came back with.
     * @throws TrackerException.SignIn when the relay has none for it.
     */
    public suspend fun collect(service: TrackerService, session: String, proof: String): RelayResult
}

/**
 * The account a session signs in as, as the service names it: its display name and its stable [id], either unknown.
 * The id tells a sign-in to another account from a reconnect of the same one; a service that has none for apps leaves
 * it `null`.
 */
public class SignedInAccount(public val username: String?, public val id: String?) {
    override fun equals(other: Any?): Boolean = other is SignedInAccount && username == other.username && id == other.id

    override fun hashCode(): Int = username.hashCode() * 31 + id.hashCode()

    override fun toString(): String = "SignedInAccount(username=$username, id=$id)"
}

/** How a service's account connects. A later version may add ways: a `when` over them needs an `else` branch. */
public sealed interface TrackerSignIn {
    /** Device code, direct with the service (Trakt, Simkl, MDBList). */
    public interface DeviceCode : TrackerSignIn {
        /** @throws TrackerException.SignIn when the service refused to issue a code (its status only). */
        public suspend fun requestCode(): DeviceCodeGrant

        /** One poll of the token endpoint for [grant]; a request that got no answer is [DevicePoll.SlowDown]. */
        public suspend fun probe(grant: DeviceCodeGrant): DevicePoll

        /**
         * The session from the approved [token] answer, with the account's username looked up (best effort).
         *
         * @throws TrackerException.SignIn when the answer can't make a session (no refresh token, no expiry), or the
         *   grant can't do what the app asked it for (Simkl: a read-only grant).
         */
        public suspend fun session(token: JsonObject): TrackerSession

        /**
         * Who [session] signs in as, looked up at the service. Best effort: `null` when the lookup failed or the
         * service names nobody.
         */
        public suspend fun account(session: TrackerSession): SignedInAccount? = null
    }

    /** Through the [OAuthRelay] (MyAnimeList with PKCE, AniList). */
    public interface Relay : TrackerSignIn {
        /** The session from the relay's [result], with the account's username looked up. */
        public suspend fun session(result: RelayResult): TrackerSession
    }
}
