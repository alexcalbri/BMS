package com.ideasdeveloper.bms.server.platform

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant

/**
 * What the daily backup (scripts/ubuntu/backup.sh, bms-backup) leaves for the server to read: when the last one ended, whether
 * it went well and the name of its copy. Never a path with secrets nor the copy itself (the copies are root only).
 */
@Serializable
data class BackupStatusFile(val finishedAt: String? = null, val ok: Boolean? = null, val copy: String? = null, val offsite: Boolean? = null)

/**
 * Reads the backup status file [path] (null: not configured). Anything unreadable is "no status". What protects it is the
 * directory: only root writes there (Core 0.28.2, [DefaultPath]). The checks only add to that: the file itself is not followed
 * through a link (NOFOLLOW covers the last component only, not the directories above), it must be a regular file when checked,
 * and at most [MaxBytes] are read from what is opened (a bigger file swapped in cannot flood the server). A FIFO swapped in
 * between the check and the open could still block the read: only someone who already writes as root could do that.
 */
class BackupStatusReader(private val path: Path?, private val clock: () -> Instant = Instant::now) {
    fun read(): JsonObject {
        val status = path?.let(::contents)?.let { runCatching { Json { ignoreUnknownKeys = true }.decodeFromString(BackupStatusFile.serializer(), it) }.getOrNull() }
        val finished = status?.finishedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return buildJsonObject {
            put("known", finished != null)
            if (finished == null) {
                put("note", "No hay estado del respaldo diario: no ha corrido todavia o este servidor no lo tiene instalado (SELF_HOSTING.md, respaldos).")
                return@buildJsonObject
            }
            val hours = Duration.between(finished, clock()).toHours()
            put("finishedAt", finished.toString())
            put("hoursAgo", hours)
            put("ok", status.ok == true)
            status.copy?.takeIf { CopyName.matches(it) }?.let { put("copy", it) }
            status.offsite?.let { put("offsiteConfigured", it) }
            if (hours > StaleHours) put("staleWarning", "El ultimo respaldo termino hace mas de $StaleHours horas: revisa bms-backup.timer.")
            if (status.ok != true) put("failedWarning", "El ultimo respaldo termino con errores: revisa /var/log/bms-backup.log en el servidor.")
        }
    }

    // The text of [file], or null: not a regular file when checked (a link, a directory, a FIFO), bigger than MaxBytes, or unreadable.
    private fun contents(file: Path): String? = try {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attributes.isRegularFile || attributes.size() > MaxBytes) null
        else Files.newByteChannel(file, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use { channel ->
            val buffer = ByteBuffer.allocate(MaxBytes.toInt() + 1)
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) Unit
            if (buffer.position() > MaxBytes) null else String(buffer.array(), 0, buffer.position(), Charsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }

    companion object {
        // A directory of its own, root's (755), out of /var/log (group syslog may write there) and of /var/lib/bms (700).
        const val DefaultPath = "/var/lib/bms-status/backup.json"
        private const val MaxBytes = 4_096L
        private const val StaleHours = 36L
        private val CopyName = Regex("^[0-9]{8}T[0-9]{6}Z$")
    }
}
