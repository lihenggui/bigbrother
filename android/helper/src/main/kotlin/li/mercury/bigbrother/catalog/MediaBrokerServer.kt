/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.catalog

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val CLIENT_TIMEOUT_MS = 5_000
private const val SOCKET_MODE_OWNER_ONLY = 0x180 // 0600
private const val WORKER_THREADS = 4
private const val WORKER_QUEUE_CAPACITY = 16
private const val SCAN_QUEUE_CAPACITY = 1024
private const val SHUTDOWN_WAIT_SECONDS = 2L
private val ERROR_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30)

/**
 * Root-only Unix domain socket server exposing [MediaBrokerHandler] to `bbd mediafs`.
 *
 * Binds a filesystem socket with mode `0600` and additionally verifies
 * `SO_PEERCRED` (`uid == 0`) on every accepted connection before serving any request.
 */
internal class MediaBrokerServer(
    private val socketPath: String,
    private val handler: MediaBrokerHandler<ParcelFileDescriptor>,
) {
    private val lastErrorLogNanos = AtomicLong(0L)
    private val workers = executor(WORKER_THREADS, WORKER_QUEUE_CAPACITY, "media-broker-worker")

    /** A large folder takes long to go through, and the photos an app opens must not wait for it. */
    private val scanner = executor(1, SCAN_QUEUE_CAPACITY, "media-broker-scanner")

    fun run(onReady: () -> Unit = {}) {
        val (server, ownedFd) = bindFilesystemSocket(socketPath)
        try {
            onReady()
            while (true) {
                val client = server.accept()
                try {
                    workers.execute { handleClient(client) }
                } catch (_: RejectedExecutionException) {
                    closeQuietly(client)
                }
            }
        } finally {
            closeServer(server, ownedFd)
            shutdownWorkers()
        }
    }

    private fun handleClient(client: LocalSocket) {
        try {
            client.use { socket ->
                socket.soTimeout = CLIENT_TIMEOUT_MS
                if (socket.peerCredentials.uid != 0) return
                val line = readBoundedLine(socket.inputStream, MediaBrokerProtocol.MAX_REQUEST_BYTES) ?: return
                val request = MediaBrokerProtocol.parseRequest(line)
                if (request == null) {
                    writeResponse(socket, "ERR\n")
                    return
                }
                when (request) {
                    is MediaRequest.ListMedia -> serveList(socket, request)
                    is MediaRequest.OpenMedia -> serveFile(socket, handler.openMedia(request))
                    is MediaRequest.OpenShared -> serveFile(socket, handler.openShared(request))
                    is MediaRequest.Scan -> writeResponse(socket, if (scanLater(request)) "END\n" else "ERR\n")
                }
            }
        } catch (e: Throwable) {
            logRateLimited(e)
            try {
                writeResponse(client, "ERR\n")
            } catch (_: Throwable) {
                // Socket may already be closed or disconnected.
            }
        }
    }

    /** Whether there is room for it. */
    private fun scanLater(request: MediaRequest.Scan): Boolean = try {
        scanner.execute {
            try {
                handler.scan(request)
            } catch (e: Throwable) {
                logRateLimited(e)
            }
        }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun serveList(socket: LocalSocket, request: MediaRequest.ListMedia) {
        val out = BufferedOutputStream(socket.outputStream)
        handler.listMedia(request) { entry ->
            val formatted = MediaBrokerProtocol.formatMediaLine(entry) ?: return@listMedia
            out.write(formatted.toByteArray(Charsets.UTF_8))
            out.write('\n'.code)
        }
        out.write("END\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun serveFile(socket: LocalSocket, pfd: ParcelFileDescriptor?) {
        if (pfd == null) {
            writeResponse(socket, "ERR\n")
            return
        }
        pfd.use { descriptor ->
            socket.setFileDescriptorsForSend(arrayOf(descriptor.fileDescriptor))
            writeResponse(socket, "FD\n")
        }
    }

    private fun writeResponse(socket: LocalSocket, text: String) {
        val out = socket.outputStream
        out.write(text.toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun readBoundedLine(input: InputStream, maxBytes: Int): String? {
        val buffer = ByteArray(maxBytes)
        var count = 0
        while (true) {
            val byte = input.read()
            if (byte == -1) return if (count == 0) null else String(buffer, 0, count, Charsets.UTF_8)
            if (byte == '\n'.code) return String(buffer, 0, count, Charsets.UTF_8)
            if (count >= maxBytes) return null
            buffer[count++] = byte.toByte()
        }
    }

    private fun bindFilesystemSocket(path: String): Pair<LocalServerSocket, FileDescriptor> {
        val file = File(path)
        if (file.exists() && !file.delete()) {
            throw java.io.IOException("cannot replace existing media broker socket")
        }
        val bound = LocalSocket(LocalSocket.SOCKET_STREAM)
        var serverFd: FileDescriptor? = null
        try {
            bound.bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            Os.chmod(path, SOCKET_MODE_OWNER_ONLY)
            // Duplicate the bound fd because closing `bound` closes its own fd, while
            // LocalServerSocket(FileDescriptor) calls listen() without taking close ownership.
            serverFd = Os.dup(bound.fileDescriptor)
            val server = LocalServerSocket(serverFd)
            return server to serverFd
        } catch (error: Throwable) {
            if (serverFd != null) closeFdQuietly(serverFd, error)
            throw error
        } finally {
            closeQuietly(bound)
        }
    }

    private fun closeServer(server: LocalServerSocket, ownedFd: FileDescriptor) {
        try {
            server.close()
        } catch (_: Throwable) {
            // Shutdown continues to close the underlying listening descriptor.
        }
        closeFdQuietly(ownedFd, null)
    }

    private fun shutdownWorkers() {
        workers.shutdownNow()
        scanner.shutdownNow()
        try {
            workers.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun executor(threads: Int, capacity: Int, name: String) = ThreadPoolExecutor(
        threads,
        threads,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(capacity),
    ) { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    private fun closeQuietly(socket: LocalSocket) {
        try {
            socket.close()
        } catch (_: Throwable) {
            // Best-effort cleanup of a rejected or temporary socket.
        }
    }

    private fun closeFdQuietly(fd: FileDescriptor, primary: Throwable?) {
        try {
            Os.close(fd)
        } catch (suppressed: Throwable) {
            primary?.addSuppressed(suppressed)
        }
    }

    private fun logRateLimited(error: Throwable) {
        val now = System.nanoTime()
        val prev = lastErrorLogNanos.get()
        if (prev == 0L || now - prev >= ERROR_LOG_INTERVAL_NANOS) {
            if (lastErrorLogNanos.compareAndSet(prev, now)) {
                System.err.println("media broker request failed: ${describeFailure(error)}")
            }
        }
    }
}
