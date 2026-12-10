package com.edde746.trackers

import kotlinx.serialization.Serializable

/**
 * One tracker account's tokens as the service issued them: what a sign-in returns and a [TokenRefresher] renews. The
 * library keeps none; the app stores them where it chooses. [toString] leaves the tokens out, so a session can be
 * logged.
 *
 * @param expiresAt epoch seconds; `null` when the token doesn't expire.
 * @param createdAt epoch seconds.
 * @param username the account's name as the service shows it.
 */
@Serializable
data class TrackerSession(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAt: Long? = null,
    val username: String? = null,
    val createdAt: Long,
) {
    /** The access token expires within [REFRESH_WINDOW_SECONDS] of [nowEpochSeconds]: refresh before handing it out. */
    fun needsRefresh(nowEpochSeconds: Long): Boolean = expiresAt != null && nowEpochSeconds >= expiresAt - REFRESH_WINDOW_SECONDS

    override fun toString(): String =
        "TrackerSession(expiresAt=$expiresAt, username=$username, createdAt=$createdAt, refreshable=${refreshToken != null})"

    companion object {
        const val REFRESH_WINDOW_SECONDS: Long = 300
    }
}

/**
 * Exchanges a session's refresh token for a new session (the service's token endpoint). Services whose tokens don't
 * refresh (AniList) have none.
 */
fun interface TokenRefresher {
    /**
     * The refreshed session; it keeps [session]'s username. Refresh tokens may rotate (Trakt): the old one is spent
     * once this returns.
     *
     * @throws TrackerException.Auth with `permanent = true` when the service refused (Trakt: 400/401/403; a missing
     *   refresh token), `false` when the endpoint misbehaved (5xx); [TrackerException.Network] when unreachable.
     */
    suspend fun refresh(session: TrackerSession): TrackerSession
}

/**
 * The token source of one connected account, for a tracker's requests: the app implements it over wherever it keeps
 * the account's tokens. The library asks it before every request and never keeps a token itself.
 */
interface TrackerCredentials {
    val service: TrackerService

    /**
     * The access token for the next request.
     *
     * @throws TrackerException.Auth (permanent) when the connection is gone; [TrackerException.Credentials] when no
     *   usable token can be had now.
     */
    suspend fun accessToken(): String

    /**
     * A request sent with [rejected] got a 401: refresh the token once for every caller at a time, and return the new
     * one (without refreshing when [rejected] was already replaced). The request is retried once with it.
     *
     * @throws TrackerException.Auth permanent when the connection is gone (the service refused its refresh);
     *   [TrackerException.Credentials] when the refresh couldn't be done now or its token couldn't be kept.
     */
    suspend fun refreshAfterUnauthorized(rejected: String): String

    /** The service declared the session behind [rejected] dead (a 401 where tokens don't refresh, AniList): drop it. */
    suspend fun invalidate(rejected: String)
}
