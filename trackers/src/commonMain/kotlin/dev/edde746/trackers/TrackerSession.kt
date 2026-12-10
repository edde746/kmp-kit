package dev.edde746.trackers

import kotlinx.serialization.Serializable

/**
 * One tracker account's tokens as the service issued them: what a sign-in returns and a [TokenRefresher] renews. The
 * library keeps none; the app stores them where it chooses (its serial form's field names are the properties' and
 * stay). [toString] leaves the tokens out, so a session can be logged.
 *
 * @param expiresAt epoch seconds; `null` when the token doesn't expire.
 * @param createdAt epoch seconds.
 * @param username the account's name as the service shows it.
 */
@Serializable
public class TrackerSession(
    public val accessToken: String,
    public val refreshToken: String? = null,
    public val expiresAt: Long? = null,
    public val username: String? = null,
    public val createdAt: Long,
) {
    /** The access token expires within [REFRESH_WINDOW_SECONDS] of [nowEpochSeconds]: refresh before handing it out. */
    public fun needsRefresh(nowEpochSeconds: Long): Boolean = expiresAt != null && nowEpochSeconds >= expiresAt - REFRESH_WINDOW_SECONDS

    /** The access token has expired at [nowEpochSeconds]; one without an expiry never does. */
    public fun expired(nowEpochSeconds: Long): Boolean = expiresAt != null && nowEpochSeconds >= expiresAt

    public fun copy(
        accessToken: String = this.accessToken,
        refreshToken: String? = this.refreshToken,
        expiresAt: Long? = this.expiresAt,
        username: String? = this.username,
        createdAt: Long = this.createdAt,
    ): TrackerSession = TrackerSession(accessToken, refreshToken, expiresAt, username, createdAt)

    override fun equals(other: Any?): Boolean = other is TrackerSession && accessToken == other.accessToken &&
        refreshToken == other.refreshToken && expiresAt == other.expiresAt && username == other.username && createdAt == other.createdAt

    override fun hashCode(): Int = accessToken.hashCode()

    override fun toString(): String =
        "TrackerSession(expiresAt=$expiresAt, username=$username, createdAt=$createdAt, refreshable=${refreshToken != null})"

    public companion object {
        public const val REFRESH_WINDOW_SECONDS: Long = 300
    }
}

/**
 * Exchanges a session's refresh token for a new session (the service's token endpoint). Services whose tokens don't
 * refresh (AniList) have none.
 */
public fun interface TokenRefresher {
    /**
     * The refreshed session; it keeps [session]'s username. Refresh tokens may rotate (Trakt): the old one is spent
     * once this returns.
     *
     * @throws TrackerException.Auth with `permanent = true` when the service refused (Trakt: 400/401/403; a missing
     *   refresh token), `false` when the endpoint misbehaved (5xx); [TrackerException.Network] when unreachable.
     */
    public suspend fun refresh(session: TrackerSession): TrackerSession
}

/**
 * The token source of one connected account, for a tracker's requests: the app implements it over wherever it keeps
 * the account's tokens. The library asks it before every request and never keeps a token itself.
 */
public interface TrackerCredentials {
    public val service: TrackerService

    /**
     * The access token for the next request.
     *
     * @throws TrackerException.Auth (permanent) when the connection is gone; [TrackerException.Credentials] when no
     *   usable token can be had now.
     */
    public suspend fun accessToken(): String

    /**
     * A request sent with [rejected] got a 401: refresh the token once for every caller at a time, and return the new
     * one (without refreshing when [rejected] was already replaced). The request is retried once with it.
     *
     * @throws TrackerException.Auth permanent when the connection is gone (the service refused its refresh);
     *   [TrackerException.Credentials] when the refresh couldn't be done now or its token couldn't be kept.
     */
    public suspend fun refreshAfterUnauthorized(rejected: String): String

    /** The service declared the session behind [rejected] dead (a 401 where tokens don't refresh): drop it. */
    public suspend fun invalidate(rejected: String)
}
