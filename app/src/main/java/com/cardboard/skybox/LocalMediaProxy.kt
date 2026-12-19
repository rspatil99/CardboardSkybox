package com.cardboard.skybox

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Localhost HTTP Range proxy so Media3 ExoPlayer can stream & seek SFTP, FTP, and SMB videos
 * seamlessly without downloading the entire file first.
 */
class LocalMediaProxy {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null

    @Volatile
    private var currentConfig: NetConfig? = null
    @Volatile
    private var currentPath: String = ""
    @Volatile
    private var currentSize: Long = -1L

    fun startIfNeeded(): Int {
        serverSocket?.let { if (!it.isClosed) return it.localPort }
        val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        running.set(true)
        serverThread = Thread({
            while (running.get() && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    Thread({ handleClient(client) }, "ProxyClient").start()
                } catch (_: Exception) {
                }
            }
        }, "LocalMediaProxy").apply { start() }
        return ss.localPort
    }

    fun setTarget(cfg: NetConfig, remotePath: String, fileSize: Long): String {
        val port = startIfNeeded()
        currentConfig = cfg
        currentPath = remotePath
        currentSize = fileSize
        return "http://127.0.0.1:$port/stream.mp4"
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handleClient(sock: Socket) {
        try { handleClientInner(sock) } catch (_: Throwable) { /* client closed (seek/stop): ignore */ }
    }

    private fun handleClientInner(sock: Socket) {
        sock.use { s ->
            val cfg = currentConfig ?: return
            val path = currentPath
            val reader = s.getInputStream().bufferedReader()
            val reqLine = reader.readLine() ?: return
            val isHead = reqLine.startsWith("HEAD")
            var rangeStart = 0L
            var hasRange = false
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.lowercase().startsWith("range:")) {
                    val match = Regex("bytes=(\\d+)-").find(line)
                    if (match != null) {
                        rangeStart = match.groupValues[1].toLongOrNull() ?: 0L
                        hasRange = true
                    }
                }
            }

            val totalSize = if (currentSize > 0) currentSize else querySize(cfg, path)
            val out = BufferedOutputStream(s.getOutputStream(), 65536)

            val status = if (hasRange && totalSize > 0) "206 Partial Content" else "200 OK"
            val headers = buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: video/mp4\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (totalSize > 0) {
                    val remaining = (totalSize - rangeStart).coerceAtLeast(0L)
                    append("Content-Length: $remaining\r\n")
                    if (hasRange) {
                        append("Content-Range: bytes $rangeStart-${totalSize - 1}/$totalSize\r\n")
                    }
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray())
            out.flush()
            if (isHead) return

            streamRemote(cfg, path, rangeStart, out)
        }
    }

    private fun openSftpSession(cfg: NetConfig): com.jcraft.jsch.Session {
        val jsch = JSch()
        if (cfg.sshKey.isNotBlank()) {
            val passphrase = if (cfg.pass.isNotEmpty()) cfg.pass.toByteArray() else null
            jsch.addIdentity("sftp_key", cfg.sshKey.toByteArray(), null, passphrase)
        }
        val sess = jsch.getSession(cfg.user.ifEmpty { "ubuntu" }, cfg.host, cfg.port)
        if (cfg.sshKey.isBlank() && cfg.pass.isNotEmpty()) {
            sess.setPassword(cfg.pass)
        }
        sess.setConfig("StrictHostKeyChecking", "no")
        sess.connect(8000)
        return sess
    }

    private fun querySize(cfg: NetConfig, path: String): Long {
        return try {
            when (cfg.protocol) {
                NetProtocol.SFTP -> {
                    val sess = openSftpSession(cfg)
                    val ch = sess.openChannel("sftp") as ChannelSftp
                    ch.connect(8000)
                    val sz = ch.lstat(path).size
                    ch.disconnect()
                    sess.disconnect()
                    sz
                }
                else -> -1L
            }
        } catch (_: Exception) {
            -1L
        }
    }

    private fun streamRemote(cfg: NetConfig, path: String, offset: Long, out: BufferedOutputStream) {
        val buf = ByteArray(65536)
        when (cfg.protocol) {
            NetProtocol.SFTP -> {
                val sess = openSftpSession(cfg)
                val ch = sess.openChannel("sftp") as ChannelSftp
                ch.connect(8000)
                try {
                    val ins: InputStream = ch.get(path, null, offset)
                    ins.use { copyStream(it, out, buf) }
                } finally {
                    ch.disconnect()
                    sess.disconnect()
                }
            }
            NetProtocol.FTP -> {
                val ftp = FTPClient()
                ftp.connectTimeout = 8000
                ftp.connect(cfg.host, cfg.port)
                try {
                    ftp.login(cfg.user.ifEmpty { "anonymous" }, cfg.pass.ifEmpty { "anonymous@" })
                    ftp.enterLocalPassiveMode()
                    ftp.setFileType(FTP.BINARY_FILE_TYPE)
                    if (offset > 0) ftp.restartOffset = offset
                    val ins = ftp.retrieveFileStream(path) ?: return
                    ins.use { copyStream(it, out, buf) }
                } finally {
                    if (ftp.isConnected) ftp.disconnect()
                }
            }
            NetProtocol.SMB -> {
                val client = SMBClient()
                val conn = client.connect(cfg.host, cfg.port)
                try {
                    val auth = if (cfg.user.isEmpty()) AuthenticationContext.anonymous()
                    else AuthenticationContext(cfg.user, cfg.pass.toCharArray(), "")
                    val sess = conn.authenticate(auth)
                    val parts = path.trimStart('/', '\\').split('/', '\\', limit = 2)
                    val shareName = parts[0]
                    val relPath = parts.getOrElse(1) { "" }.replace('/', '\\')
                    val share = sess.connectShare(shareName) as DiskShare
                    try {
                        val file = share.openFile(
                            relPath,
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            SMB2ShareAccess.ALL,
                            SMB2CreateDisposition.FILE_OPEN,
                            null
                        )
                        try {
                            var pos = offset
                            while (true) {
                                val n = file.read(buf, pos)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                pos += n
                            }
                            out.flush()
                        } finally {
                            file.close()
                        }
                    } finally {
                        share.close()
                    }
                } finally {
                    conn.close()
                    client.close()
                }
            }
            NetProtocol.HTTP -> {}
        }
    }

    private fun copyStream(ins: InputStream, out: BufferedOutputStream, buf: ByteArray) {
        while (true) {
            val n = ins.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        out.flush()
    }
}
