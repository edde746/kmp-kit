package consumer.linux

import dev.edde746.desktop.linux.LinuxMediaControls
import dev.edde746.desktop.secrets.LinuxSecretStore
import dev.edde746.desktop.secrets.SecretServiceUnavailableException
import dev.edde746.desktop.secrets.SecretStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.Executor

/** A session without a Secret Service: the store keeps its secrets in its file. */
private object NoSecretService : SecretStore {
    override suspend fun get(key: String): ByteArray? = throw SecretServiceUnavailableException("none")
    override suspend fun put(key: String, value: ByteArray) = throw SecretServiceUnavailableException("none")
    override suspend fun delete(key: String) = throw SecretServiceUnavailableException("none")
    override suspend fun deleteAll(prefix: String) = throw SecretServiceUnavailableException("none")
}

fun main() = runBlocking {
    // The feature brings dbus-java and its unix socket transport.
    Class.forName("org.freedesktop.dbus.connections.impl.DBusConnection")
    Class.forName("org.freedesktop.dbus.transport.jre.NativeTransportProvider")
    val folder = Files.createTempDirectory("consumer-secrets")
    val store = LinuxSecretStore(NoSecretService, folder.resolve("secrets.properties"), log = { _, _, _, _ -> })
    store.put("session", "token".encodeToByteArray())
    check(store.get("session")?.decodeToString() == "token")
    store.deleteAll("")
    check(store.get("session") == null)
    LinuxMediaControls("org.example.consumer", "Consumer", loader = { _, _ -> null }, raise = {}, dispatcher = Executor(Runnable::run)).close()
    folder.toFile().deleteRecursively()
    println("desktop-platform's linux feature stands alone")
}
