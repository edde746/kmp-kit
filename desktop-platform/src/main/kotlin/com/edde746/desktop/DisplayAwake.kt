package com.edde746.desktop

/**
 * Keeps the display awake on a desktop (Windows' execution state, Linux's screen saver inhibition) while the app says
 * so (a video plays). Each instance is a holder of its own: the display stays awake while any holder wants it.
 */
public interface DisplayAwake : AutoCloseable {
    /** Holds this instance's request while [awake], releases it otherwise; a repeat changes nothing. On the event thread. */
    public fun keepAwake(awake: Boolean)

    /** Releases this instance's request for good; a second call changes nothing. */
    override fun close()
}
