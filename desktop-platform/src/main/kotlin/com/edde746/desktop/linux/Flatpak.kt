package com.edde746.desktop.linux

import java.io.File

/** Flatpak's sandbox. */
public object Flatpak {
    /**
     * The app runs inside a Flatpak's sandbox: Flatpak puts `/.flatpak-info` at the root of every sandbox it starts.
     * There the home folder lives in memory and only what the manifest shares persists, the file dialogs are the
     * desktop portal's ([FileChooserPortal], which [com.edde746.desktop.FileDialogs] uses there), and host programs are
     * out of sight.
     */
    public val sandboxed: Boolean = File("/.flatpak-info").exists()
}
