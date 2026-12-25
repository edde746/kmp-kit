package dev.edde746.desktop

/**
 * Keeps the display awake on a desktop (Windows' execution state, Linux's idle or screen saver inhibition) while the app says
 * so (a video plays). Each instance is a holder of its own: the display stays awake while any holder wants it. Its
 * calls may come from any thread: each hands its work to the implementation's own thread, in order, and returns.
 */
public interface DisplayAwake : AutoCloseable {
    /** Holds this instance's request while [awake], releases it otherwise; a repeat changes nothing. */
    public fun keepAwake(awake: Boolean)

    /** Releases this instance's request for good; a second call changes nothing. */
    override fun close()
}
