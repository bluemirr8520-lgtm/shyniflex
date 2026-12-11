package io.mirr.shynigsy

import android.net.Uri
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** The Plex orientation fixture serves only a local synthetic clip and synthetic metadata. */
internal class OrientationPlaybackFixture(private val video: ByteArray) : AutoCloseable {
    private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 200 }
    private val workers = Executors.newFixedThreadPool(4)
    private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    val origin get() = "http://127.0.0.1:${listener.localPort}"
    private val accept = thread(name = "orientation-loopback", isDaemon = true) {
        while (!listener.isClosed) try {
            val socket = listener.accept(); sockets += socket
            workers.execute { respond(socket) }
        } catch (_: SocketTimeoutException) { }
        catch (error: SocketException) { if (!listener.isClosed) throw error }
    }

    private fun respond(socket: Socket) {
        try {
            socket.use {
                it.soTimeout = 3_000
                val input = BufferedInputStream(it.getInputStream())
                val request = line(input)?.split(' ') ?: return
                if (request.size != 3) return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val row = line(input) ?: return
                    if (row.isEmpty()) break
                    val colon = row.indexOf(':')
                    if (colon <= 0 || headers.size >= 64) return
                    headers[row.substring(0, colon).lowercase()] = row.substring(colon + 1).trim()
                }
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                if (length !in 0..65_536) return
                repeat(length) { if (input.read() < 0) return }
                if (Uri.parse(request[1]).path == "/library/parts/1/fixture.mp4") {
                    stream(it, request[0], headers["range"])
                } else {
                    val body = if (Uri.parse(request[1]).path == "/library/metadata/1") METADATA
                        else "{\"ok\":true,\"MediaContainer\":{}}"
                    val bytes = body.toByteArray()
                    it.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes); flush()
                    }
                }
            }
        } catch (_: IOException) {
            // Playback restarts and test cleanup can cancel in-flight local requests.
        } finally { sockets -= socket }
    }

    private fun stream(socket: Socket, method: String, range: String?) {
        val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
        val start = match?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val end = match?.groupValues?.get(2)?.toIntOrNull()?.coerceAtMost(video.lastIndex) ?: video.lastIndex
        if (start !in video.indices || end < start) {
            socket.getOutputStream().apply {
                write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${video.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            return
        }
        val contentRange = if (match == null) "" else "Content-Range: bytes $start-$end/${video.size}\r\n"
        socket.getOutputStream().apply {
            write(("HTTP/1.1 ${if (match == null) "200 OK" else "206 Partial Content"}\r\n" +
                "Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\n" +
                contentRange + "Connection: close\r\n\r\n").toByteArray())
            if (method != "HEAD") write(video, start, end - start + 1)
            flush()
        }
    }

    private fun line(input: BufferedInputStream): String? {
        val data = ByteArrayOutputStream()
        while (data.size() < 8_192) {
            val value = input.read()
            if (value < 0) return null
            if (value == 10) return data.toString("UTF-8").trimEnd('\r')
            data.write(value)
        }
        return null
    }

    override fun close() {
        listener.close()
        synchronized(sockets) { sockets.toList().forEach { runCatching { it.close() } } }
        workers.shutdownNow()
        accept.join(1_000)
    }

    companion object {
        private val METADATA = """{"MediaContainer":{"Metadata":[{"ratingKey":"1","librarySectionID":"1","type":"movie",
            "title":"Synthetic orientation fixture","duration":6000,"Media":[{"container":"mp4","videoCodec":"h264",
            "width":160,"height":90,"Part":[{"id":1,"key":"/library/parts/1/fixture.mp4","container":"mp4","duration":6000,
            "Stream":[{"id":2,"streamType":1,"index":0,"codec":"h264","width":160,"height":90},
            {"id":3,"streamType":2,"index":1,"codec":"aac","channels":2}]}]}]}]}}"""
    }
}
