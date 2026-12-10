package com.edde746.desktop

/**
 * Keeps the display awake on a desktop (Windows' execution state, Linux's screen saver inhibition) while the app says
 * so (a video plays); released when the app closes.
 */
interface DisplayAwake : AutoCloseable {
    /** Holds the one assertion while [awake], releases it otherwise; a repeat changes nothing. On the event thread. */
    fun keepAwake(awake: Boolean)
}
