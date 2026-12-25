package dev.edde746.trackers.client

import dev.edde746.trackers.TrackerException

/**
 * For a service whose 403 can be a block of the caller, or of everyone, rather than an answer about the request: one
 * [isBlock] says so of fails as [TrackerException.RateLimited], with a wait long enough not to feed the block.
 */
internal class BlockedByForbidden(private val isBlock: (TrackerHttp.Response) -> Boolean) : TrackerHttp.Gate {
    override fun after(request: TrackerHttp.Request, bearer: String?, response: TrackerHttp.Response) {
        if (response.status == 403 && isBlock(response)) {
            throw TrackerException.RateLimited(response.service, TrackerHttp.retryAfterSeconds(response.headers) ?: WAIT_SECONDS)
        }
    }

    private companion object {
        const val WAIT_SECONDS = 15L * 60
    }
}
