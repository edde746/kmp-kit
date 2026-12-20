package dev.edde746.desktop.linux

import dev.edde746.desktop.FileDialogs
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The Linux classes in an app built without the `linux` feature: they fail as documented, never with a linkage error. */
class MissingDBusJavaTest {
    /** This module and the libraries it needs, without dbus-java. */
    private val withoutDBusJava = URLClassLoader(
        System.getProperty("java.class.path").split(File.pathSeparator)
            .filterNot { "dbus-java" in File(it).name }
            .map { File(it).toURI().toURL() }
            .toTypedArray(),
        ClassLoader.getPlatformClassLoader(),
    )

    private fun type(name: String): Class<*> = Class.forName(name, true, withoutDBusJava)

    /** Any interface of the filtered loader, its methods answering null. */
    private fun stub(name: String): Any = type(name).let { Proxy.newProxyInstance(withoutDBusJava, arrayOf(it)) { _, _, _ -> null } }

    private fun failureOf(className: String, vararg args: Any): Throwable {
        val constructor = type(className).constructors.single { it.parameterCount == args.size && !it.isSynthetic }
        val failure = runCatching { constructor.newInstance(*args) }.exceptionOrNull()
        return assertIs<InvocationTargetException>(failure, "construction fails").targetException
    }

    @Test
    fun theMediaControlsNameTheMissingFeature() {
        val failure = failureOf(
            "dev.edde746.desktop.linux.LinuxMediaControls",
            "org.example.app", "Example", stub("dev.edde746.desktop.ArtworkLoader"), stub("kotlin.jvm.functions.Function0"),
            Executor(Runnable::run), stub("dev.edde746.desktop.DesktopLog"),
        )
        assertIs<IllegalStateException>(failure, failure.toString())
        assertTrue("dev.edde746:desktop-platform-linux" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun theDisplayAwakeNamesTheMissingFeature() {
        val failure = failureOf("dev.edde746.desktop.linux.LinuxDisplayAwake", "Example", "Playing", stub("dev.edde746.desktop.DesktopLog"))
        assertIs<IllegalStateException>(failure, failure.toString())
        assertTrue("dev.edde746:desktop-platform-linux" in failure.message.orEmpty(), failure.message)
    }

    /** A dialog out of reach answers with a failure, through the app's executor, never not at all. */
    @Test
    fun aPortalOutOfReachAnswersWithAFailure() {
        val failed = CompletableFuture<IOException>()
        val answers = Executor { task -> Thread(task, "answers").start() }
        FileDialogs(answers, log = { _, _, _, _ -> }).onOwnThread(
            answered = { failed.completeExceptionally(AssertionError("answered $it")) },
            failed = {
                if (Thread.currentThread().name == "answers") failed.complete(it)
                else failed.completeExceptionally(AssertionError("answered on ${Thread.currentThread().name}"))
            },
        ) { throw NoClassDefFoundError("org/freedesktop/dbus/exceptions/DBusException") }
        assertIs<NoClassDefFoundError>(failed.get(5, TimeUnit.SECONDS).cause)
    }

    @Test
    fun aFailingDialogAnswersWithAFailure() {
        val failed = CompletableFuture<IOException>()
        FileDialogs(Executor(Runnable::run), log = { _, _, _, _ -> }).onOwnThread(
            answered = { failed.completeExceptionally(AssertionError("answered $it")) },
            failed = { failed.complete(it) },
        ) { throw IllegalStateException("the compositor sent no handle for the export") }
        assertIs<IllegalStateException>(failed.get(5, TimeUnit.SECONDS).cause)
    }
}
