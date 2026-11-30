package com.rumor.mesh.node

import com.rumor.mesh.node.main as nodeMain
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * O247: a detached node (stdin at EOF, main thread parked) is ended by a signal,
 * which runs only JVM shutdown hooks. Without the hook the HLC advance still
 * waiting in the 1 s debounce never reached disk.
 *
 * Windows cannot send SIGTERM to a child JVM, so the child ends itself with
 * System.exit, which runs the same hooks.
 */
class NodeShutdownHookTest {

    @Test
    fun `a node ended by the JVM shutdown path flushes its last HLC advance`() {
        val dataDir = Files.createTempDirectory("node-hook").toFile()
        try {
            val port = ServerSocket(0).use { it.localPort }
            val java = File(System.getProperty("java.home"), "bin/java").path
            val proc = ProcessBuilder(
                java, "-cp", System.getProperty("java.class.path"),
                ExitAfterBroadcast::class.java.name, dataDir.path, port.toString(),
            ).redirectErrorStream(true).start()
            proc.outputStream.close()   // stdin EOF: the node parks, as under systemd
            val out = StringBuilder()
            val reader = thread { proc.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }
            assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "child did not exit:\n$out")
            reader.join(5_000)

            val lines = out.lines()
            val before = lines.firstOrNull { it.startsWith("HLC_BEFORE=") }?.substringAfter('=')?.toLong()
            assertEquals(0, proc.exitValue(), "child failed:\n$out")
            assertTrue(before != null, "control: the child reached the broadcast:\n$out")
            val after = readHlc(dataDir)
            assertTrue(after > before, "the HLC advance from the broadcast was lost at exit ($after <= $before)")
        } finally {
            dataDir.deleteRecursively()
        }
    }
}

private fun readHlc(dataDir: File): Long {
    val f = File(dataDir, "hlc.properties")
    if (!f.exists()) return 0
    val p = Properties().apply { f.inputStream().use { load(it) } }
    return (p.getProperty("wallMs")?.toLong() ?: 0) * 1_000_000 + (p.getProperty("counter")?.toLong() ?: 0)
}

/** Child-JVM entry: run a real node, advance its HLC once, then exit through the shutdown path. */
object ExitAfterBroadcast {
    @JvmStatic
    fun main(args: Array<String>) {
        val (dir, port) = args
        thread(isDaemon = true) {
            nodeMain(arrayOf("--data", dir, "--http", port, "--bind", "127.0.0.1", "--no-mdns", "--quiet"))
        }
        val status = URI("http://127.0.0.1:$port/status").toURL()
        val deadline = System.currentTimeMillis() + 30_000
        while (runCatching { (status.openConnection() as HttpURLConnection).responseCode }.getOrNull() != 200) {
            check(System.currentTimeMillis() < deadline) { "status page never came up" }
            Thread.sleep(50)
        }
        // Let start-up writes (the first beacon's HLC) land past the debounce first.
        Thread.sleep(2_500)
        println("HLC_BEFORE=${readHlc(File(dir))}")
        val send = URI("http://127.0.0.1:$port/send").toURL().openConnection() as HttpURLConnection
        send.requestMethod = "POST"
        send.instanceFollowRedirects = false
        send.doOutput = true
        send.outputStream.use { it.write("text=hook".toByteArray()) }
        check(send.responseCode == 303) { "send returned ${send.responseCode}" }
        System.out.flush()
        // Well inside the 1 s debounce: only the shutdown hook can write this advance.
        exitProcess(0)
    }
}
