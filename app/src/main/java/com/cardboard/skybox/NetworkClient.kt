package com.cardboard.skybox

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import java.net.HttpURLConnection
import java.net.URL
import java.util.EnumSet

enum class NetProtocol(val defaultPort: Int, val label: String) {
    SFTP(22, "SFTP"),
    FTP(21, "FTP"),
    SMB(445, "SMB"),
    HTTP(8080, "LAN HTTP")
}

data class NetConfig(
    val protocol: NetProtocol,
    val host: String,
    val port: Int,
    val user: String,
    val pass: String,
    val path: String,
    val sshKey: String = ""
)

data class NetEntry(
    val name: String,
    val fullPath: String,
    val isDir: Boolean,
    val size: Long = 0L
)

object NetworkClient {

    private val videoExts = setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "m3u8")

    private fun isVideoFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in videoExts
    }

    fun listDirectory(cfg: NetConfig): List<NetEntry> {
        return when (cfg.protocol) {
            NetProtocol.SFTP -> listSftp(cfg)
            NetProtocol.FTP -> listFtp(cfg)
            NetProtocol.SMB -> listSmb(cfg)
            NetProtocol.HTTP -> listHttp(cfg)
        }
    }

    private fun listSftp(cfg: NetConfig): List<NetEntry> {
        val jsch = JSch()
        if (cfg.sshKey.isNotBlank()) {
            val passphrase = if (cfg.pass.isNotEmpty()) cfg.pass.toByteArray() else null
            jsch.addIdentity("sftp_key", cfg.sshKey.toByteArray(), null, passphrase)
        }
        val session = jsch.getSession(cfg.user.ifEmpty { "ubuntu" }, cfg.host, cfg.port)
        if (cfg.sshKey.isBlank() && cfg.pass.isNotEmpty()) {
            session.setPassword(cfg.pass)
        }
        session.setConfig("StrictHostKeyChecking", "no")
        session.connect(8000)
        val channel = session.openChannel("sftp") as ChannelSftp
        channel.connect(8000)
        try {
            val dir = cfg.path.ifEmpty { "." }
            val entries = ArrayList<NetEntry>()
            @Suppress("UNCHECKED_CAST")
            val raw = channel.ls(dir) as java.util.Vector<ChannelSftp.LsEntry>
            for (item in raw) {
                val name = item.filename
                if (name == "." || name == "..") continue
                val isDir = item.attrs.isDir
                if (!isDir && !isVideoFile(name)) continue
                val full = if (dir == ".") name else "${dir.trimEnd('/')}/$name"
                entries.add(NetEntry(name, full, isDir, item.attrs.size))
            }
            return entries.sortedWith(compareBy<NetEntry> { !it.isDir }.thenBy { it.name.lowercase() })
        } finally {
            channel.disconnect()
            session.disconnect()
        }
    }

    private fun listFtp(cfg: NetConfig): List<NetEntry> {
        val ftp = FTPClient()
        ftp.connectTimeout = 8000
        ftp.connect(cfg.host, cfg.port)
        try {
            val u = cfg.user.ifEmpty { "anonymous" }
            val p = cfg.pass.ifEmpty { "anonymous@" }
            if (!ftp.login(u, p)) throw IllegalStateException("FTP login failed")
            ftp.enterLocalPassiveMode()
            ftp.setFileType(FTP.BINARY_FILE_TYPE)
            val dir = cfg.path.ifEmpty { "/" }
            val files = ftp.listFiles(dir)
            val entries = ArrayList<NetEntry>()
            for (f in files) {
                val name = f.name ?: continue
                if (name == "." || name == "..") continue
                val isDir = f.isDirectory
                if (!isDir && !isVideoFile(name)) continue
                val full = "${dir.trimEnd('/')}/$name"
                entries.add(NetEntry(name, full, isDir, f.size))
            }
            return entries.sortedWith(compareBy<NetEntry> { !it.isDir }.thenBy { it.name.lowercase() })
        } finally {
            if (ftp.isConnected) {
                try { ftp.logout() } catch (_: Exception) {}
                ftp.disconnect()
            }
        }
    }

    private fun listSmb(cfg: NetConfig): List<NetEntry> {
        val client = SMBClient()
        val conn = client.connect(cfg.host, cfg.port)
        try {
            val auth = if (cfg.user.isEmpty()) {
                AuthenticationContext.anonymous()
            } else {
                AuthenticationContext(cfg.user, cfg.pass.toCharArray(), "")
            }
            val session = conn.authenticate(auth)
            val cleaned = cfg.path.trim().trimStart('/', '\\')
            val parts = cleaned.split('/', '\\', limit = 2)
            val shareName = parts.getOrNull(0).orEmpty()
            if (shareName.isEmpty()) {
                throw IllegalArgumentException("Enter SMB share name in Path (e.g. /Videos)")
            }
            val subPath = parts.getOrNull(1).orEmpty().replace('/', '\\')
            val share = session.connectShare(shareName) as DiskShare
            try {
                val entries = ArrayList<NetEntry>()
                for (info in share.list(subPath)) {
                    val name = info.fileName
                    if (name == "." || name == "..") continue
                    val isDir = (info.fileAttributes and 0x10L) != 0L
                    if (!isDir && !isVideoFile(name)) continue
                    val rel = if (subPath.isEmpty()) name else "$subPath\\$name"
                    val full = "/$shareName/${rel.replace('\\', '/')}"
                    entries.add(NetEntry(name, full, isDir, info.endOfFile))
                }
                return entries.sortedWith(compareBy<NetEntry> { !it.isDir }.thenBy { it.name.lowercase() })
            } finally {
                share.close()
            }
        } finally {
            conn.close()
            client.close()
        }
    }

    private fun listHttp(cfg: NetConfig): List<NetEntry> {
        val cleanPath = cfg.path.trim().let { if (it.startsWith("/")) it else "/$it" }
        val baseUrl = "http://${cfg.host}:${cfg.port}$cleanPath".let { if (it.endsWith("/")) it else "$it/" }
        val conn = (URL(baseUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 6000
        }
        val html = conn.inputStream.bufferedReader().readText()
        val entries = ArrayList<NetEntry>()
        val regex = Regex("""href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (m in regex.findAll(html)) {
            val href = m.groupValues[1]
            if (href.startsWith("?") || href.startsWith("#") || href == "../" || href == "/") continue
            val isDir = href.endsWith("/")
            val name = java.net.URLDecoder.decode(href.trimEnd('/').substringAfterLast('/'), "UTF-8")
            if (name.isEmpty()) continue
            if (!isDir && !isVideoFile(name)) continue
            val targetUrl = URL(URL(baseUrl), href).toString()
            entries.add(NetEntry(name, targetUrl, isDir))
        }
        return entries.distinctBy { it.fullPath }
            .sortedWith(compareBy<NetEntry> { !it.isDir }.thenBy { it.name.lowercase() })
    }
}
