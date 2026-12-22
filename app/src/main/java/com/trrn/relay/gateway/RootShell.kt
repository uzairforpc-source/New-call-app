package com.trrn.relay.gateway

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class RootCommandResult(
    val exitCode: Int,
    val output: String
) {
    val ok: Boolean get() = exitCode == 0
}

/**
 * Single persistent interactive `su` session for the entire app lifetime.
 *
 * Spawning `ProcessBuilder("su", "-c", ...)` repeatedly makes Magisk/KernelSU/APatch
 * display the "granted Superuser rights" toast on every command (every second during calls,
 * every 15 seconds while idle). Keeping ONE shell open prevents repeated toasts and makes
 * root commands significantly faster.
 */
object RootShell {
    private val lock = ReentrantLock()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    private val rootVerified = AtomicBoolean(false)
    @Volatile private var lastAttemptMs: Long = 0L
    @Volatile private var lastResultGranted: Boolean = false
    @Volatile private var deniedBackoffUntilMs: Long = 0L

    /**
     * Checks whether root is granted. Uses the cached result after the first check so
     * dashboard refreshes never spawn extra `su` processes or trigger Magisk toasts.
     */
    fun hasRoot(forceRecheck: Boolean = false): Boolean {
        if (!forceRecheck && rootVerified.get()) {
            return process?.isAlive == true || lastResultGranted
        }
        val now = System.currentTimeMillis()
        if (!forceRecheck && !lastResultGranted && now < deniedBackoffUntilMs) {
            return false
        }
        return lock.withLock {
            if (!forceRecheck && rootVerified.get() && (process?.isAlive == true || lastResultGranted)) {
                return@withLock true
            }
            val nowInner = System.currentTimeMillis()
            if (!forceRecheck && !lastResultGranted && nowInner < deniedBackoffUntilMs) {
                return@withLock false
            }
            val res = execLocked("id", timeoutMs = 6_000L)
            val granted = res.ok && res.output.contains("uid=0")
            lastResultGranted = granted
            if (granted) {
                rootVerified.set(true)
                deniedBackoffUntilMs = 0L
            } else {
                rootVerified.set(false)
                // Back off for 20s after denial so we never spam the user with root dialogs/toasts
                deniedBackoffUntilMs = nowInner + 20_000L
            }
            granted
        }
    }

    /**
     * Executes a shell command inside the persistent root session.
     * Falls back cleanly to an error result if root is denied or unavailable.
     */
    fun exec(command: String, timeoutMs: Long = 10_000L): RootCommandResult {
        if (command.isBlank()) return RootCommandResult(0, "")
        val now = System.currentTimeMillis()
        if (!lastResultGranted && now < deniedBackoffUntilMs) {
            return RootCommandResult(-1, "Root permission unavailable")
        }
        return lock.withLock {
            execLocked(command, timeoutMs)
        }
    }

    private fun execLocked(command: String, timeoutMs: Long): RootCommandResult {
        if (!ensureShellLocked()) {
            return RootCommandResult(-1, "Could not start root shell")
        }
        val w = writer ?: return RootCommandResult(-1, "Root shell stdin unavailable")
        val r = reader ?: return RootCommandResult(-1, "Root shell stdout unavailable")
        val marker = "__TRRN_END_${UUID.randomUUID().toString().replace("-", "")}__"

        return runCatching {
            // Redirect stderr to stdout per command so errors are captured cleanly without blocking
            val script = "{\n$command\n} 2>&1\n__trrn_rc=\$?\necho \"${marker}:\$__trrn_rc\"\n"
            w.write(script)
            w.flush()

            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            var exitCode = -1

            while (System.currentTimeMillis() < deadline) {
                if (r.ready()) {
                    val line = r.readLine() ?: break
                    if (line.startsWith("$marker:")) {
                        exitCode = line.substringAfter("$marker:").trim().toIntOrNull() ?: 0
                        break
                    }
                    if (sb.length < 1_048_576) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(line)
                    }
                } else {
                    if (process?.isAlive != true) {
                        resetShellLocked()
                        break
                    }
                    Thread.sleep(10L)
                }
            }

            if (exitCode == -1 && process?.isAlive == true && System.currentTimeMillis() >= deadline) {
                // Command timed out — recycle the shell so the next command starts cleanly
                resetShellLocked()
                return@runCatching RootCommandResult(-2, "Root command timed out")
            }

            if (exitCode != -1) {
                lastResultGranted = true
                rootVerified.set(true)
            }
            RootCommandResult(exitCode, sb.toString())
        }.getOrElse { err ->
            resetShellLocked()
            RootCommandResult(-1, err.message ?: "Root command failed")
        }
    }

    private fun ensureShellLocked(): Boolean {
        if (process?.isAlive == true && writer != null && reader != null) {
            return true
        }
        val now = System.currentTimeMillis()
        // Prevent rapid reconnect loops that trigger repeated Magisk toasts
        if (now - lastAttemptMs < 3_000L && !rootVerified.get()) {
            return false
        }
        lastAttemptMs = now
        resetShellLocked()
        return runCatching {
            val proc = ProcessBuilder("su")
                .redirectErrorStream(true)
                .start()
            val outWriter = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            val inReader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            // Verify shell responds promptly and actually has uid=0
            val probeMarker = "__TRRN_INIT_${UUID.randomUUID().toString().replace("-", "")}__"
            outWriter.write("id; echo $probeMarker\n")
            outWriter.flush()

            val deadline = System.currentTimeMillis() + 5_000L
            var sawUid0 = false
            var sawMarker = false
            while (System.currentTimeMillis() < deadline) {
                if (inReader.ready()) {
                    val line = inReader.readLine() ?: break
                    if (line.contains("uid=0")) sawUid0 = true
                    if (line.contains(probeMarker)) {
                        sawMarker = true
                        break
                    }
                } else {
                    if (!proc.isAlive) break
                    Thread.sleep(15L)
                }
            }
            if (!sawMarker || !sawUid0) {
                runCatching { proc.destroyForcibly() }
                lastResultGranted = false
                rootVerified.set(false)
                deniedBackoffUntilMs = System.currentTimeMillis() + 20_000L
                return@runCatching false
            }
            process = proc
            writer = outWriter
            reader = inReader
            lastResultGranted = true
            rootVerified.set(true)
            deniedBackoffUntilMs = 0L
            true
        }.getOrElse {
            resetShellLocked()
            lastResultGranted = false
            deniedBackoffUntilMs = System.currentTimeMillis() + 20_000L
            false
        }
    }

    private fun resetShellLocked() {
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        runCatching {
            val p = process
            if (p != null && p.isAlive) {
                p.destroy()
                if (!p.waitFor(300L, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            }
        }
        writer = null
        reader = null
        process = null
    }
}
