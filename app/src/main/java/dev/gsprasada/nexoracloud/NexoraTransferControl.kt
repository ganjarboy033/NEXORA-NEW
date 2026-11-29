package dev.gsprasada.nexoracloud

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import androidx.work.WorkManager
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/** Pengait jeda untuk unggahan chunk: bila [paused] true saat transfer dihentikan, chunk yang sudah terkirim dipertahankan untuk dilanjutkan. */
class NxResumeHook(val key: String, val paused: () -> Boolean)

// ====================================================================== Storage Access Framework

object NxSaf {
    private val illegal = Regex("[\\\\/:*?\"<>|]")

    fun safeSegment(name: String): String = name.replace(illegal, "_").trim().ifBlank { "folder" }

    /** Membuat (atau memakai) rantai subfolder [relative] ("a/b/c") di bawah [root]. Mengembalikan null bila gagal dibuat. */
    fun ensureDir(root: DocumentFile, relative: String): DocumentFile? {
        var current = root
        for (raw in relative.replace('\\', '/').split('/')) {
            val segment = raw.trim()
            if (segment.isEmpty() || segment == "." || segment == "..") continue
            val safe = safeSegment(segment)
            val existing = current.findFile(safe)
            current = if (existing != null && existing.isDirectory) existing else (current.createDirectory(safe) ?: return null)
        }
        return current
    }

    fun uniqueName(folder: DocumentFile, original: String): String {
        if (folder.findFile(original) == null) return original
        val base = original.substringBeforeLast('.', original)
        val ext = original.substringAfterLast('.', "")
        var n = 1
        while (true) {
            val candidate = if (ext.isBlank()) "$base ($n)" else "$base ($n).$ext"
            if (folder.findFile(candidate) == null) return candidate
            n++
        }
    }

    /** Label yang mudah dibaca dari URI pohon SAF (mis. "primary:Download" atau "1A2B-3C4D:Backup"). */
    fun label(uri: String?): String =
        uri?.let { runCatching { java.net.URLDecoder.decode(Uri.parse(it).lastPathSegment.orEmpty(), "UTF-8") }.getOrNull() }?.ifBlank { null } ?: "Belum dipilih"

    /** True bila izin tulis URI pohon masih berlaku. */
    fun canWrite(context: Context, uri: String?): Boolean =
        uri != null && runCatching { DocumentFile.fromTreeUri(context, Uri.parse(uri))?.canWrite() == true }.getOrDefault(false)

    /** Lokasi awal pemilih folder pada kartu SD / penyimpanan eksternal yang terpasang (Android 10+), atau null. */
    fun sdCardInitialUri(context: Context): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            val manager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            val volume = manager.storageVolumes.firstOrNull { it.isRemovable && !it.isPrimary && it.state == Environment.MEDIA_MOUNTED } ?: return null
            @Suppress("DEPRECATION")
            volume.createOpenDocumentTreeIntent().getParcelableExtra<Uri>(DocumentsContract.EXTRA_INITIAL_URI)
        } catch (e: Exception) { null }
    }
}

/** Folder tujuan custom (mis. Kartu SD) untuk "Pindahkan/Salin ke Cloud / Folder". Izin SAF disimpan permanen oleh Activity. */
object NxCustomFolder {
    val tick = MutableStateFlow(0)
    fun get(context: Context): String? =
        context.getSharedPreferences("nexora", Context.MODE_PRIVATE).getString("custom_folder_uri", null)?.takeIf { it.isNotBlank() }
    fun set(context: Context, uri: String) {
        context.getSharedPreferences("nexora", Context.MODE_PRIVATE).edit().putString("custom_folder_uri", uri).apply()
        tick.value = tick.value + 1
    }
}

// ====================================================================== Validasi sesi per layanan

sealed class NxSessionCheck {
    object Ready : NxSessionCheck()
    /** [page] = halaman yang membereskan masalah ("login" = layar login Telegram, selain itu id halaman Nexora). */
    class Missing(val label: String, val reason: String, val page: String) : NxSessionCheck()
}

/**
 * Pemeriksaan kredensial HANYA untuk layanan yang sedang dipilih. Tombol unggah tidak pernah dikunci oleh status login;
 * dialog login baru muncul bila kredensial layanan tujuan memang belum ada.
 */
object NxSessions {
    fun check(context: Context, provider: String): NxSessionCheck {
        val app = context.applicationContext
        return when (provider) {
            "tdlib" -> {
                if (TdClient.isReady) return NxSessionCheck.Ready
                if (TdClient.hasSavedSession(app)) { TdClient.start(app); return NxSessionCheck.Ready }
                val backend = BackendClient(app)
                if (backend.baseUrl().isNotBlank() && backend.apiKey().isNotBlank()) NxSessionCheck.Ready
                else NxSessionCheck.Missing("Telegram", "Belum ada sesi login Telegram (atau backend Nexora) di perangkat ini.", "login")
            }
            "github" -> {
                val store = GitHubStore(app)
                when {
                    store.isConnected() -> NxSessionCheck.Ready
                    SecretStore(app).get("github_pat").isNotBlank() || NexoraLink.hasTicket(app, "github") ->
                        NxSessionCheck.Missing("GitHub", "Token sudah ada, tetapi owner/repo tujuan belum dipilih.", "multicloud")
                    else -> NxSessionCheck.Missing("GitHub", "Token GitHub (PAT) atau login Nexora Link belum tersedia.", "multicloud")
                }
            }
            "gdrive", "gphotos" ->
                if (NexoraLink.hasTicket(app, "google")) NxSessionCheck.Ready
                else NxSessionCheck.Missing(if (provider == "gdrive") "Google Drive" else "Google Photos",
                    "Belum masuk dengan Google lewat Nexora Link (server Vercel).", "link")
            else -> NxSessionCheck.Ready
        }
    }
}

// ====================================================================== Jeda / lanjut

object NxTransferControl {
    private val pauseRequested: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    fun isPauseRequested(id: Long): Boolean = id in pauseRequested
    fun markPaused(id: Long) { pauseRequested.add(id) }
    fun clearPause(id: Long) { pauseRequested.remove(id) }

    fun isActive(r: TransferRecord) = r.status == "Menunggu" || r.status == "Berjalan"
    fun isPaused(r: TransferRecord) = r.status == "Dijeda"

    /** Menjeda satu transfer: status disimpan, worker dihentikan (aliran dibatalkan). Unggahan chunk & unduhan Telegram mempertahankan kemajuan. */
    fun pause(context: Context, db: LocalFileDatabase, record: TransferRecord): Boolean {
        if (!isActive(record)) return false
        if (!NxTransferEngine.canRetry(context, record)) return false // tanpa spesifikasi tersimpan, transfer tidak bisa dilanjutkan
        pauseRequested.add(record.id)
        val note = if (record.direction.contains("nggah", true) && !isChunkable(record)) "Dijeda • akan diulang dari awal saat dilanjutkan" else "Dijeda • ${record.progress}% tersimpan"
        db.updateTransfer(record.id, "Dijeda", note)
        db.workId(record.id)?.let { runCatching { WorkManager.getInstance(context).cancelWorkById(UUID.fromString(it)) } }
        return true
    }

    private fun isChunkable(record: TransferRecord) = record.bytesTotal > TdCloud.CHUNK_BYTES / 2

    /** Melanjutkan transfer yang dijeda dengan ID yang sama. */
    fun resume(context: Context, db: LocalFileDatabase, record: TransferRecord): Boolean {
        if (!isPaused(record)) return false
        val spec = NxTransferEngine.spec(context, record.id) ?: return false
        pauseRequested.remove(record.id)
        db.resumeTransfer(record.id)
        val ok = NxTransferEngine.dispatch(context, db, spec, record.direction, record.id)
        if (!ok) db.updateTransfer(record.id, "Gagal", "Tidak dapat dilanjutkan: berkas sumber sudah tidak tersedia. Mulai ulang dari awal.")
        return ok
    }

    fun pauseAll(context: Context, db: LocalFileDatabase, records: List<TransferRecord>): Int = records.count { pause(context, db, it) }
    fun resumeAll(context: Context, db: LocalFileDatabase, records: List<TransferRecord>): Int = records.count { resume(context, db, it) }

    // ------------------------------------------------------------ pesan galat rinci

    /** Mengubah exception menjadi penjelasan penyebab berbahasa Indonesia, disertai detail teknis singkat. */
    fun describeError(e: Throwable): String {
        val raw = (e.localizedMessage ?: e.javaClass.simpleName).replace('\n', ' ').trim()
        val lower = raw.lowercase()
        val cause = when {
            e is UnknownHostException -> "Tidak ada koneksi internet atau server tidak ditemukan."
            e is SocketTimeoutException || "timeout" in lower || "timed out" in lower -> "Koneksi terlalu lambat (timeout). Periksa sinyal."
            e is javax.net.ssl.SSLException -> "Koneksi aman (SSL/TLS) terputus atau gagal."
            e is SecurityException || "permission denied" in lower || "eacces" in lower -> "Izin akses ditolak. Pilih ulang folder tujuan dan beri izin tulis."
            "enospc" in lower || "no space left" in lower -> "Penyimpanan penuh di perangkat/folder tujuan."
            "http 401" in lower || "unauthorized" in lower -> "Sesi login ditolak/kedaluwarsa (401). Login ulang layanan terkait."
            "http 403" in lower -> "Akses ditolak atau kuota/limit tercapai (403). Periksa izin token."
            "http 404" in lower || "tidak ditemukan" in lower -> "Berkas atau folder tidak ditemukan (sudah dihapus/dipindah)."
            "http 429" in lower || "flood" in lower -> "Terlalu banyak permintaan (rate limit). Coba lagi beberapa menit lagi."
            Regex("http 5\\d\\d").containsMatchIn(lower) -> "Server layanan sedang bermasalah (5xx). Coba lagi nanti."
            e is IOException -> "Gangguan jaringan atau I/O."
            else -> "Terjadi kesalahan tak terduga."
        }
        return "$cause [${raw.take(220)}]"
    }
}
