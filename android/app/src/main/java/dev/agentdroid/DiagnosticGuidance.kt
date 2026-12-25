package dev.agentdroid

data class GuidanceEntry(
    val title: String,
    val explanation: String,
    val recovery: String,
    val code: DiagCode?,
    val compactLine: String,
)

/**
 * Maps allowlisted `LocalDiagnostics` enum tokens to plain Indonesian explanations and recovery
 * instructions without retaining untrusted text or leaking screen content.
 */
object DiagnosticGuidance {

    private val CODE_BY_NAME: Map<String, DiagCode> =
        DiagCode.values().associateBy { it.name }
    private val STAGE_BY_TOKEN: Map<String, ApiKeyTimeoutStage> =
        ApiKeyTimeoutStage.values().associateBy { it.wireToken }

    private val TOKEN_REGEX = Regex("""^(?:PRE|CAP|POST|STEP|CONF|DISP|STOP):([A-Z0-9_]+)""")
    private val PLAIN_SID_REGEX = Regex("""^(?:None|Running) \(sid=([0-9]{1,12})\)$""")
    private val SID_TOKEN_REGEX = Regex("""(?:^|\s)sid=([0-9]{1,12})(?:\s|$)""")
    private val ST_TOKEN_REGEX = Regex("""(?:^|\s)st=([0-9]{1,3})(?:\s|$)""")
    private val TX_TOKEN_REGEX = Regex("""(?:^|\s)tx=([0-9]{1,3})(?:\s|$)""")
    private val RX_TOKEN_REGEX = Regex("""(?:^|\s)rx=([0-9]{1,3})(?:\s|$)""")
    private val HTTP_TOKEN_REGEX = Regex("""(?:^|\s)http=([0-9]{3})(?:\s|$)""")
    private val STG_TOKEN_REGEX = Regex("""(?:^|\s)stg=([A-Z_]+)(?:\s|$)""")
    private val MS_TOKEN_REGEX = Regex("""(?:^|\s)ms=([0-9]{1,6})(?:\s|$)""")

    fun isNoPausePlaceholder(rawSummary: String): Boolean {
        val clean = rawSummary.trim()
        return clean.isEmpty() ||
            clean == "None" ||
            clean == "None (current session)" ||
            (clean.startsWith("None ") && PLAIN_SID_REGEX.matches(clean))
    }

    fun isRunningPlaceholder(rawSummary: String): Boolean {
        val clean = rawSummary.trim()
        return clean == "Running" || (clean.startsWith("Running ") && PLAIN_SID_REGEX.matches(clean))
    }

    fun extractSessionId(rawSummary: String): Long? {
        val clean = rawSummary.trim()
        PLAIN_SID_REGEX.find(clean)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        val head = clean.substringBefore(" — ")
        return SID_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
    }

    /**
     * Prevents a stale pause recorded by an older session from appearing under a newer session.
     * Legacy entries without `sid` stay correlated only when `endRaw` also lacks `sid`.
     */
    fun isPauseCorrelatedWithEnd(pauseRaw: String, endRaw: String): Boolean {
        val pauseSid = extractSessionId(pauseRaw)
        val endSid = extractSessionId(endRaw)
        return when {
            pauseSid != null && endSid != null -> pauseSid == endSid
            endSid != null && pauseSid == null -> false
            else -> true
        }
    }

    fun parseTelemetry(rawSummary: String): SessionDiagTelemetry? {
        val clean = rawSummary.trim()
        val head = clean.substringBefore(" — ")
        val sid = extractSessionId(clean)
        val st = ST_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..999 }
        val tx = TX_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..999 }
        val rx = RX_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..999 }
        val http = HTTP_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 100..599 }
        val stage = STG_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.let { STAGE_BY_TOKEN[it] }
        val ms = MS_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it in 0L..600_000L }
        if (sid == null && st == null && tx == null && rx == null && http == null && stage == null && ms == null) {
            return null
        }
        return SessionDiagTelemetry(
            sessionId = sid,
            stepAttempts = st,
            postsSent = tx,
            httpReplies = rx,
            httpStatus = http,
            timeoutStage = stage,
            elapsedMs = ms,
        )
    }

    private val RW_TOKEN_REGEX = Regex("""(?:^|\s)rw=([01])(?:\s|$)""")
    private val RC_TOKEN_REGEX = Regex("""(?:^|\s)rc=([01])(?:\s|$)""")
    private val APP_TOKEN_REGEX = Regex("""(?:^|\s)app=([0-9]{1,3})(?:\s|$)""")
    private val OVL_TOKEN_REGEX = Regex("""(?:^|\s)ovl=([0-9]{1,3})(?:\s|$)""")
    private val SYS_TOKEN_REGEX = Regex("""(?:^|\s)sys=([0-9]{1,3})(?:\s|$)""")
    private val N_TOKEN_REGEX = Regex("""(?:^|\s)n=([0-9]{1,5})(?:\s|$)""")
    private val FRM_TOKEN_REGEX = Regex("""(?:^|\s)frm=([A-Z]{2,6})(?:\s|$)""")
    private val FRAME_TAGS: Set<String> = DiagFrameStatus.values().map { it.tag }.toSet()

    private fun buildCompactSanitizedLine(
        prefix: String,
        code: DiagCode,
        cleanRaw: String,
        telemetry: SessionDiagTelemetry?,
    ): String {
        val head = cleanRaw.substringBefore(" — ")
        return buildString {
            append(prefix)
            append(':')
            append(code.name)
            RW_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.let { append(" rw=").append(it) }
            RC_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.let { append(" rc=").append(it) }
            APP_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.let { append(" app=").append(it) }
            OVL_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.let { append(" ovl=").append(it) }
            SYS_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.let { append(" sys=").append(it) }
            N_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.let { append(" n=").append(it) }
            FRM_TOKEN_REGEX.find(head)?.groupValues?.get(1)?.takeIf { it in FRAME_TAGS }?.let {
                append(" frm=").append(it)
            }
            telemetry?.sessionId?.let { append(" sid=").append(it) }
            telemetry?.stepAttempts?.let { append(" st=").append(it) }
            telemetry?.postsSent?.let { append(" tx=").append(it) }
            telemetry?.httpReplies?.let { append(" rx=").append(it) }
            telemetry?.httpStatus?.let { append(" http=").append(it) }
            telemetry?.timeoutStage?.let { append(" stg=").append(it.wireToken) }
            telemetry?.elapsedMs?.let { append(" ms=").append(it) }
        }
    }

    private fun timeoutStageLabel(stage: ApiKeyTimeoutStage): String = when (stage) {
        ApiKeyTimeoutStage.DNS -> "resolusi DNS"
        ApiKeyTimeoutStage.TCP_CONNECT -> "koneksi TCP"
        ApiKeyTimeoutStage.TLS_HANDSHAKE -> "jabat tangan HTTPS/TLS"
        ApiKeyTimeoutStage.REQUEST_WRITE -> "pengiriman permintaan"
        ApiKeyTimeoutStage.FIRST_BYTE -> "menunggu byte pertama dari server"
        ApiKeyTimeoutStage.RESPONSE_HEADERS -> "membaca header HTTP"
        ApiKeyTimeoutStage.RESPONSE_BODY -> "membaca isi respons HTTP"
        ApiKeyTimeoutStage.CHUNK_TERMINATOR -> "menunggu akhir chunk HTTP"
    }

    private fun formatTelemetrySuffix(code: DiagCode, telemetry: SessionDiagTelemetry?): String? {
        if (telemetry == null) return null
        val parts = mutableListOf<String>()
        telemetry.sessionId?.let { parts.add("Sesi #$it") }
        telemetry.stepAttempts?.let { parts.add("$it langkah") }
        telemetry.postsSent?.let { parts.add("$it POST terkirim") }
        telemetry.httpReplies?.let { parts.add("$it balasan HTTP") }
        telemetry.httpStatus?.let { parts.add("HTTP $it") }
        if (code == DiagCode.MODEL_TIMEOUT && telemetry.timeoutStage != null) {
            parts.add("tahap: ${timeoutStageLabel(telemetry.timeoutStage)}")
        }
        telemetry.elapsedMs?.let { parts.add("$it ms") }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun extractCode(rawSummary: String): DiagCode? {
        val match = TOKEN_REGEX.find(rawSummary.trim()) ?: return null
        return CODE_BY_NAME[match.groupValues[1]]
    }

    fun describePause(rawSummary: String): GuidanceEntry {
        val clean = rawSummary.trim().ifEmpty { "None" }
        if (isNoPausePlaceholder(clean)) {
            val sid = extractSessionId(clean)
            return GuidanceEntry(
                title = "Belum ada jeda",
                explanation = "Sesi saat ini belum pernah dijeda oleh pemeriksaan keamanan atau layanan.",
                recovery = "Tidak ada tindakan yang diperlukan.",
                code = null,
                compactLine = if (sid != null) "None (sid=$sid)" else if (clean == "None (current session)") clean else "None",
            )
        }
        val code = extractCode(clean) ?: return GuidanceEntry(
            title = "Jeda keamanan tercatat",
            explanation = "Ringkasan jeda tidak menggunakan kode diagnostik yang dikenal sehingga rincian mentah tidak ditampilkan.",
            recovery = "Periksa layar aktif, lalu tekan Lanjutkan atau mulai sesi baru jika sudah aman.",
            code = DiagCode.STEP_PAUSED_UNKNOWN,
            compactLine = "STEP:STEP_PAUSED_UNKNOWN",
        )
        val telemetry = parseTelemetry(clean)
        val phasePrefix = clean.substringBefore(':').takeIf { it in setOf("PRE", "CAP", "POST", "STEP", "CONF", "DISP", "STOP") } ?: "STEP"
        val (title, baseExplanation, recovery) = pauseCopyFor(code)
        val telLine = formatTelemetrySuffix(code, telemetry)
        val explanation = if (telLine != null) "$baseExplanation\n$telLine" else baseExplanation
        return GuidanceEntry(
            title = title,
            explanation = explanation,
            recovery = recovery,
            code = code,
            compactLine = buildCompactSanitizedLine(phasePrefix, code, clean, telemetry),
        )
    }

    fun describeEnd(rawSummary: String): GuidanceEntry {
        val clean = rawSummary.trim().ifEmpty { "None" }
        if (clean == "None") {
            return GuidanceEntry(
                title = "Belum ada sesi yang dijalankan",
                explanation = "Hasil akhir sesi akan muncul di sini setelah sesi berhenti atau selesai.",
                recovery = "Siapkan prasyarat wajib lalu tekan Mulai sesi.",
                code = null,
                compactLine = "None",
            )
        }
        if (isRunningPlaceholder(clean)) {
            val sid = extractSessionId(clean)
            return GuidanceEntry(
                title = "Sesi sedang berjalan",
                explanation = if (sid != null) {
                    "Agen aktif atau menunggu tindakan berikutnya.\nSesi #$sid"
                } else {
                    "Agen aktif atau menunggu tindakan berikutnya."
                },
                recovery = "Gunakan HUD, notifikasi, tombol Hentikan sesi, atau Volume Naik/Turun untuk berhenti darurat.",
                code = null,
                compactLine = if (sid != null) "Running (sid=$sid)" else "Running",
            )
        }
        val code = extractCode(clean) ?: return GuidanceEntry(
            title = "Sesi berakhir",
            explanation = "Ringkasan akhir sesi tidak menggunakan kode diagnostik yang dikenal sehingga rincian mentah tidak ditampilkan.",
            recovery = "Tekan Mulai sesi bila ingin menjalankan tugas baru.",
            code = null,
            compactLine = "STOP:UNKNOWN_ERR",
        )
        val telemetry = parseTelemetry(clean)
        val phasePrefix = clean.substringBefore(':').takeIf { it in setOf("PRE", "CAP", "POST", "STEP", "CONF", "DISP", "STOP") } ?: "STOP"
        val (title, baseExplanation, recovery) = endCopyFor(code)
        val telLine = formatTelemetrySuffix(code, telemetry)
        val explanation = if (telLine != null) "$baseExplanation\n$telLine" else baseExplanation
        return GuidanceEntry(
            title = title,
            explanation = explanation,
            recovery = recovery,
            code = code,
            compactLine = buildCompactSanitizedLine(phasePrefix, code, clean, telemetry),
        )
    }

    private fun pauseCopyFor(code: DiagCode): Triple<String, String, String> = when (code) {
        DiagCode.PROT_CRED -> Triple(
            "Layar kredensial terlindungi",
            "Terdeteksi dialog login, biometrik, passkey, atau autofill kredensial.",
            "Selesaikan autentikasi secara manual, lalu kembali ke layar aman dan tekan Lanjutkan.",
        )
        DiagCode.PROT_SYS_SHADE -> Triple(
            "Panel notifikasi atau layar kunci aktif",
            "Agen dijeda otomatis karena panel sistem atau notifikasi menutupi aplikasi.",
            "Tutup panel notifikasi atau buka kunci layar, lalu tekan Lanjutkan.",
        )
        DiagCode.PROT_SECURE_DARK -> Triple(
            "Konten layar gelap atau terlindungi",
            "Area aplikasi tampak gelap/kosong setelah mengabaikan overlay dan bilah sistem (bisa disebabkan FLAG_SECURE).",
            "Pindah ke aplikasi/halaman yang tidak memblokir tangkapan layar, lalu tekan Lanjutkan.",
        )
        DiagCode.PROT_EMPTY_FRAME -> Triple(
            "Bingkai tangkapan layar kosong",
            "Sistem mengirim bingkai transparan/kosong sehingga layar tidak dapat diverifikasi aman.",
            "Pastikan izin tangkapan layar Seluruh layar masih aktif dan layar tidak terlindungi, lalu tekan Lanjutkan.",
        )
        DiagCode.PROT_INSUFF_AREA -> Triple(
            "Area konten terlihat terlalu sempit",
            "Sebagian besar layar tertutup overlay, keyboard, atau area sensitif yang disamarkan.",
            "Tutup keyboard atau jendela melayang yang menutupi layar, lalu tekan Lanjutkan.",
        )
        DiagCode.PROT_OTP -> Triple(
            "Kode verifikasi (OTP) terdeteksi",
            "Agen menahan aksi otomatis saat kode verifikasi/OTP muncul di layar.",
            "Masukkan kode verifikasi secara manual, lalu pindah ke langkah berikutnya sebelum Lanjutkan.",
        )
        DiagCode.SENSITIVE_TARGET -> Triple(
            "Target menyentuh kontrol sensitif",
            "Aksi mengarah ke bidang password, OTP, PIN, atau kontrol kredensial aplikasi.",
            "Lakukan input/ketukan sensitif secara manual, lalu tekan Lanjutkan.",
        )
        DiagCode.SENSITIVE_OVERLAY -> Triple(
            "Target bertumpuk dengan overlay sistem/IME",
            "Koordinat target tumpang tindih dengan keyboard lunak atau jendela overlay sistem.",
            "Tutup keyboard atau overlay terlebih dahulu, lalu tekan Lanjutkan.",
        )
        DiagCode.SENSITIVE_GESTURE -> Triple(
            "Lintasan geser melewati kontrol sensitif",
            "Jalur swipe/scroll melewati bidang password/OTP/kredensial sehingga dihentikan.",
            "Geser manual melewati area sensitif atau ubah perintah, lalu tekan Lanjutkan.",
        )
        DiagCode.NON_APP_NODE -> Triple(
            "Target bukan elemen aplikasi",
            "Agen menolak mengetuk elemen sistem, keyboard, atau overlay non-aplikasi.",
            "Buka aplikasi tujuan secara penuh, lalu tekan Lanjutkan.",
        )
        DiagCode.SENSITIVE_INPUT -> Triple(
            "Input teks sensitif diblokir",
            "Bidang teks terdeteksi sebagai password, OTP, PIN, atau input kredensial.",
            "Ketik data sensitif secara manual, lalu tekan Lanjutkan.",
        )
        DiagCode.SENSITIVE_TEXT -> Triple(
            "Teks otomatis menyerupai kredensial",
            "Agen mencegah pengetikan otomatis teks yang tampak seperti password, token, atau kode rahasia.",
            "Ketik teks rahasia secara manual, lalu tekan Lanjutkan.",
        )
        DiagCode.WIN_ZERO_APP -> Triple(
            "Belum ada jendela aplikasi aktif",
            "Layanan tidak menemukan aplikasi target dalam fokus setelah menunggu transisi layar.",
            "Buka aplikasi tujuan secara layar penuh, lalu tekan Coba lagi.",
        )
        DiagCode.PKG_SELF -> Triple(
            "Layar AgentDroid masih aktif",
            "Agen tidak boleh mengotomatiskan jendelanya sendiri sehingga menunggu aplikasi tujuan terbuka.",
            "Pindah ke aplikasi target terlebih dahulu, lalu tekan Coba lagi.",
        )
        DiagCode.ROOT_NULL -> Triple(
            "Akses node jendela belum tersedia",
            "Akar pohon UI dari jendela aktif bernilai kosong saat transisi atau dibatasi sistem.",
            "Tunggu layar selesai dimuat lalu tekan Coba lagi; jika berulang, aktifkan ulang Aksesibilitas.",
        )
        DiagCode.PRE_POST_MISMATCH -> Triple(
            "Jendela berubah saat tangkapan berlangsung",
            "Aplikasi atau jendela aktif berganti di antara pembacaan sebelum dan sesudah tangkapan layar.",
            "Biarkan layar stabil tanpa berpindah aplikasi, lalu tekan Coba lagi.",
        )
        DiagCode.PROV_UNVERIFIED -> Triple(
            "Sumber tangkapan/jendela belum terverifikasi",
            "Korelasi bingkai layar, jendela aktif, atau status sembunyi HUD belum tervalidasi aman.",
            "Tutup jendela melayang lain dan pastikan overlay AgentDroid aktif, lalu tekan Coba lagi.",
        )
        DiagCode.A11Y_DISCONNECTED -> Triple(
            "Layanan Aksesibilitas terputus",
            "AgentDroid UI Controller tidak lagi terhubung ke sistem Android.",
            "Buka Setelan Aksesibilitas dan aktifkan kembali AgentDroid UI Controller.",
        )
        DiagCode.CAP_NO_CNT -> Triple(
            "Izin baca konten UI tidak aktif",
            "Flag runtime retrieve-content (rc=0) tidak aktif pada layanan Aksesibilitas.",
            "Matikan lalu aktifkan kembali AgentDroid UI Controller di Setelan Aksesibilitas.",
        )
        DiagCode.CAP_NO_WIN -> Triple(
            "Izin baca jendela interaktif tidak aktif",
            "Flag runtime retrieve-windows (rw=0) tidak aktif pada layanan Aksesibilitas.",
            "Matikan lalu aktifkan kembali AgentDroid UI Controller di Setelan Aksesibilitas.",
        )
        DiagCode.WIN_EXC -> Triple(
            "Pembacaan daftar jendela gagal",
            "Sistem Android melempar galat saat membaca daftar jendela interaktif.",
            "Tunggu sesaat atau aktifkan ulang Aksesibilitas, lalu tekan Coba lagi.",
        )
        DiagCode.WIN_EMPTY -> Triple(
            "Daftar jendela interaktif kosong",
            "Sistem tidak mengembalikan jendela interaktif untuk diverifikasi.",
            "Buka aplikasi tujuan dalam layar penuh, lalu tekan Coba lagi.",
        )
        DiagCode.WIN_MULTI_APP -> Triple(
            "Lebih dari satu jendela aplikasi aktif",
            "Mode layar terbelah atau jendela mengambang membuat target menjadi ambigu.",
            "Keluar dari split-screen/floating window hingga satu aplikasi saja yang penuh, lalu tekan Coba lagi.",
        )
        DiagCode.ROOT_EXC -> Triple(
            "Pembacaan akar jendela gagal",
            "Sistem melempar galat ketika mengambil struktur elemen jendela aktif.",
            "Kembali ke aplikasi tujuan dan tekan Coba lagi; jika berulang, aktifkan ulang Aksesibilitas.",
        )
        DiagCode.WIN_NEG_ID -> Triple(
            "ID jendela aktif tidak valid",
            "Sistem melaporkan ID jendela negatif sehingga target tidak dapat diikat aman.",
            "Berpindah ke aplikasi penuh yang stabil, lalu tekan Coba lagi.",
        )
        DiagCode.DISP_MISMATCH -> Triple(
            "ID layar tidak cocok",
            "Jendela aktif tidak berada pada display yang sama dengan tangkapan layar.",
            "Gunakan layar utama perangkat (bukan layar eksternal) lalu tekan Coba lagi.",
        )
        DiagCode.PKG_EMPTY -> Triple(
            "Nama paket jendela aktif kosong",
            "Sistem tidak melaporkan identitas paket aplikasi aktif.",
            "Buka aplikasi tujuan yang jelas lalu tekan Coba lagi.",
        )
        DiagCode.NO_ACTIVE_NODES -> Triple(
            "Tidak ada elemen pada jendela aktif",
            "Node yang terbaca tidak cocok dengan jendela aplikasi aktif terverifikasi.",
            "Pastikan halaman aplikasi sudah selesai tampil penuh, lalu tekan Coba lagi.",
        )
        DiagCode.TREE_TRUNCATED -> Triple(
            "Struktur UI terlalu panjang (terpotong)",
            "Pohon elemen layar melebihi batas aman sehingga agen menolak menebak target tersembunyi.",
            "Sederhanakan layar atau gulir ke bagian yang diperlukan, lalu tekan Coba lagi.",
        )
        DiagCode.HUD_HANDOFF -> Triple(
            "HUD gagal disembunyikan sebelum tangkapan",
            "Sinkronisasi penyembunyian overlay HUD melewati batas waktu.",
            "Pastikan tidak ada lag sistem atau overlay lain, lalu tekan Coba lagi.",
        )
        DiagCode.FRAME_STALE -> Triple(
            "Bingkai layar usang",
            "Generasi atau timestamp tangkapan layar tidak cocok dengan jendela terbaru.",
            "Biarkan layar stabil sebentar lalu tekan Coba lagi.",
        )
        DiagCode.NO_FRAME -> Triple(
            "Bingkai layar baru belum tersedia",
            "Tangkapan layar tidak menghasilkan bingkai baru setelah beberapa percobaan.",
            "Periksa izin MediaProjection Seluruh layar dan mulai sesi ulang.",
        )
        DiagCode.GEOM_UNVERIFIED -> Triple(
            "Geometri tangkapan belum terverifikasi",
            "Capture terlihat terpotong (single-app share) atau ukuran/rotasi tidak cocok dengan layar penuh.",
            "Mulai ulang sesi dan pilih opsi Seluruh layar (Entire screen) pada prompt Android.",
        )
        DiagCode.CONF_HUD_FAIL -> Triple(
            "Kartu konfirmasi gagal tampil",
            "HUD konfirmasi risiko tidak dapat ditampilkan dengan aman.",
            "Periksa izin Overlay HUD di Setelan aplikasi sebelum memulai sesi ulang.",
        )
        DiagCode.CONF_STALE -> Triple(
            "Konfirmasi ditolak karena sudah usang",
            "Target atau layar berubah saat menunggu persetujuan pengguna.",
            "Periksa kondisi layar saat ini lalu tekan Lanjutkan bila masih ingin melanjutkan.",
        )
        DiagCode.DISP_GUARD -> Triple(
            "Aksi ditahan oleh penjaga eksekusi",
            "Validasi akhir sebelum klik/geser mendeteksi perubahan target, overlay, atau paket.",
            "Pastikan layar target stabil tanpa overlay yang menutupi, lalu coba lagi.",
        )
        DiagCode.BUDGET_STEPS -> Triple(
            "Batas langkah/permintaan tercapai",
            "Sesi telah memakai seluruh jatah max_steps (tidak ada bonus langkah saat Lanjutkan).",
            "Mulai sesi baru atau naikkan batas langkah di halaman Pengaturan (1–100).",
        )
        DiagCode.BUDGET_DURATION -> Triple(
            "Batas durasi sesi tercapai",
            "Durasi maksimum satu sesi telah habis.",
            "Mulai sesi baru jika tugas masih perlu dilanjutkan.",
        )
        DiagCode.BUDGET_IDLE -> Triple(
            "Layar tidak berubah terlalu lama",
            "Layar dan pohon UI tetap identik melewati batas penghematan.",
            "Periksa apakah aplikasi macet atau selesaikan langkah manual lalu mulai ulang sesi.",
        )
        DiagCode.LOOP_DETECTED -> Triple(
            "Pengulangan aksi terdeteksi",
            "Agen mencoba aksi identik 3 kali berturut-turut tanpa perubahan layar.",
            "Periksa layar, ubah kondisi secara manual atau perjelas perintah, lalu tekan Lanjutkan.",
        )
        DiagCode.MODEL_TIMEOUT -> Triple(
            "Permintaan model melewati batas waktu",
            "Koneksi atau respons dari Gemini terlalu lama untuk langkah ini.",
            "Pastikan koneksi internet stabil lalu tekan Lanjutkan.",
        )
        DiagCode.PROVIDER_ERR -> Triple(
            "Galat layanan model atau respons alat",
            "Penyedia model mengembalikan galat HTTP atau respons tindakan tidak valid.",
            "Gunakan tombol Uji kunci di Pengaturan untuk memeriksa status kunci dan model.",
        )
        DiagCode.API_HTTP_400_KEY,
        DiagCode.API_HTTP_400,
        DiagCode.API_HTTP_401,
        DiagCode.API_HTTP_403,
        DiagCode.API_HTTP_404,
        DiagCode.API_HTTP_429,
        DiagCode.API_HTTP_503,
        DiagCode.API_HTTP_5XX,
        DiagCode.API_HTTP_ERR,
        DiagCode.NET_DNS,
        DiagCode.NET_TCP,
        DiagCode.NET_TLS,
        DiagCode.NET_ERR,
        DiagCode.TOOL_RESP_ERR,
        DiagCode.FRAME_INVALID,
        DiagCode.CONFIG_ERR,
        DiagCode.BRIDGE_ERR,
        DiagCode.UNKNOWN_ERR,
        -> endCopyFor(code)
        DiagCode.OK -> Triple(
            "Siap",
            "Tidak ada kendala pada pemeriksaan terakhir.",
            "Anda dapat melanjutkan sesi.",
        )
        DiagCode.USER_STOP_HUD,
        DiagCode.USER_STOP_NOTIF,
        DiagCode.USER_STOP_APP,
        DiagCode.USER_STOP_VOL,
        DiagCode.CONSENT_REVOKED,
        DiagCode.PROJ_REVOKED,
        DiagCode.RESUME_UNAVAIL,
        DiagCode.START_FAILED,
        DiagCode.SERVICE_DESTROYED,
        DiagCode.DONE,
        -> endCopyFor(code)
        DiagCode.STEP_PAUSED_UNKNOWN -> Triple(
            "Sesi dijeda fail-closed",
            "Inti keamanan Rust menghentikan langkah sementara demi keselamatan layar.",
            "Periksa layar aktif dan tutup dialog sensitif/overlay sebelum menekan Lanjutkan.",
        )
    }

    private fun endCopyFor(code: DiagCode): Triple<String, String, String> = when (code) {
        DiagCode.DONE -> Triple(
            "Sesi selesai",
            "Agen melaporkan perintah selesai dan menutup sesi dengan aman.",
            "Masukkan perintah baru bila ingin menjalankan tugas lain.",
        )
        DiagCode.USER_STOP_HUD -> Triple(
            "Dihentikan dari HUD",
            "Anda menekan tombol STOP pada overlay HUD.",
            "Tekan Mulai sesi kapan saja untuk memulai lagi.",
        )
        DiagCode.USER_STOP_NOTIF -> Triple(
            "Dihentikan dari notifikasi",
            "Anda menekan tombol STOP pada notifikasi sesi aktif.",
            "Tekan Mulai sesi kapan saja untuk memulai lagi.",
        )
        DiagCode.USER_STOP_APP -> Triple(
            "Dihentikan dari layar aplikasi",
            "Anda menekan tombol Hentikan sesi di dalam AgentDroid.",
            "Tekan Mulai sesi kapan saja untuk memulai lagi.",
        )
        DiagCode.USER_STOP_VOL -> Triple(
            "Dihentikan via tombol Volume",
            "Pemberhentian darurat perangkat keras (Volume Naik/Turun) diaktifkan.",
            "Periksa layar lalu tekan Mulai sesi bila sudah siap lagi.",
        )
        DiagCode.CONSENT_REVOKED -> Triple(
            "Persetujuan privasi dicabut",
            "Sesi langsung dihentikan karena centang persetujuan privasi dilepas.",
            "Baca pengungkapan privasi dan centang kembali persetujuan sebelum memulai sesi.",
        )
        DiagCode.PROJ_REVOKED -> Triple(
            "Tangkapan layar dihentikan",
            "Izin MediaProjection ditolak, dicabut, atau berakhir oleh sistem.",
            "Tekan Mulai sesi dan berikan izin Seluruh layar (Entire screen).",
        )
        DiagCode.BUDGET_STEPS -> Triple(
            "Batas langkah habis",
            "Sesi berhenti permanen karena batas keras max_steps tercapai tanpa bonus Lanjutkan.",
            "Mulai sesi baru atau sesuaikan batas langkah di Pengaturan.",
        )
        DiagCode.BUDGET_DURATION -> Triple(
            "Batas durasi habis",
            "Sesi berhenti otomatis karena waktu maksimum sesi tercapai.",
            "Mulai sesi baru untuk melanjutkan sisa tugas.",
        )
        DiagCode.BUDGET_IDLE -> Triple(
            "Berhenti karena layar statis",
            "Tidak ada perubahan layar/UI selama beberapa pemeriksaan berturut-turut.",
            "Pastikan aplikasi responsif lalu mulai sesi baru bila perlu.",
        )
        DiagCode.NO_FRAME -> Triple(
            "Tidak ada bingkai layar baru",
            "Sesi dihentikan karena tangkapan layar tidak menghasilkan bingkai segar.",
            "Mulai sesi ulang dan pastikan memilih opsi Seluruh layar.",
        )
        DiagCode.CONF_HUD_FAIL -> Triple(
            "Gagal menampilkan kartu konfirmasi",
            "Sesi berhenti fail-closed agar aksi berisiko tidak pernah berjalan tanpa konfirmasi terlihat.",
            "Pastikan izin Overlay HUD aktif dan mulai sesi ulang.",
        )
        DiagCode.RESUME_UNAVAIL -> Triple(
            "Sesi tidak dapat dilanjutkan",
            "Status inti sesi sudah berakhir atau batas sesi telah habis.",
            "Tekan Mulai sesi untuk membuat sesi baru.",
        )
        DiagCode.START_FAILED -> Triple(
            "Sesi gagal dimulai",
            "Prasyarat start tidak lengkap atau inisialisasi layanan/native gagal.",
            "Periksa seluruh prasyarat wajib di Pengaturan awal lalu coba Mulai sesi lagi.",
        )
        DiagCode.SERVICE_DESTROYED -> Triple(
            "Layanan sesi berakhir",
            "Layanan latar depan dihentikan oleh sistem atau tugas aplikasi ditutup.",
            "Pertimbangkan mengecualikan optimasi baterai di Infinix/HiOS, lalu mulai sesi baru.",
        )
        DiagCode.A11Y_DISCONNECTED -> Triple(
            "Aksesibilitas tidak aktif",
            "Sesi tidak dapat berjalan karena AgentDroid UI Controller belum terhubung.",
            "Aktifkan AgentDroid UI Controller di Setelan Aksesibilitas.",
        )
        DiagCode.HUD_HANDOFF -> Triple(
            "Overlay HUD gagal tampil",
            "Izin tampil di atas aplikasi lain mungkin belum aktif atau diblokir sistem.",
            "Izinkan Overlay HUD lalu coba mulai sesi ulang.",
        )
        DiagCode.PROVIDER_ERR -> Triple(
            "Galat penyedia model",
            "Terjadi kesalahan koneksi/API/respons model yang menghentikan sesi.",
            "Buka Pengaturan dan jalankan Uji kunci untuk memastikan kunci dan model valid.",
        )
        DiagCode.API_HTTP_400_KEY -> Triple(
            "Kunci API ditolak (HTTP 400)",
            "Server Gemini menolak kunci API sebagai tidak valid atau kedaluwarsa.",
            "Salin ulang kunci API Gemini yang aktif dari Google AI Studio lalu simpan kembali di Pengaturan.",
        )
        DiagCode.API_HTTP_400 -> Triple(
            "Permintaan ditolak server (HTTP 400)",
            "Server Gemini menolak format permintaan pada langkah ini.",
            "Periksa nama model di Pengaturan (gunakan default gemini-3.8-flash), lalu jalankan Uji kunci.",
        )
        DiagCode.API_HTTP_401 -> Triple(
            "Autentikasi ditolak (HTTP 401)",
            "Server Gemini menolak autentikasi permintaan sesi.",
            "Pastikan kunci API di Pengaturan benar, lengkap tanpa spasi, dan masih aktif.",
        )
        DiagCode.API_HTTP_403 -> Triple(
            "Akses ditolak server (HTTP 403)",
            "Kunci atau proyek Gemini tidak memiliki izin untuk permintaan ini.",
            "Periksa izin Gemini API, pembatasan kunci, dan status proyek di Google AI Studio/Cloud.",
        )
        DiagCode.API_HTTP_404 -> Triple(
            "Model atau endpoint tidak ditemukan (HTTP 404)",
            "Nama model atau alamat endpoint tidak ditemukan di server Gemini.",
            "Periksa penulisan nama model di Pengaturan atau kembali ke gemini-3.8-flash.",
        )
        DiagCode.API_HTTP_429 -> Triple(
            "Kuota atau batas kecepatan terlampaui (HTTP 429)",
            "Permintaan melewati batas kecepatan atau kuota proyek Gemini.",
            "Tunggu beberapa saat lalu mulai ulang sesi, atau periksa kuota dan penagihan proyek Anda.",
        )
        DiagCode.API_HTTP_503 -> Triple(
            "Layanan Gemini sementara tidak tersedia (HTTP 503)",
            "Server Gemini sedang mengalami beban tinggi atau gangguan sementara.",
            "Tunggu beberapa saat lalu jalankan sesi kembali.",
        )
        DiagCode.API_HTTP_5XX -> Triple(
            "Gangguan internal server Gemini (HTTP 5xx)",
            "Server Gemini mengembalikan galat internal.",
            "Tunggu beberapa saat lalu coba mulai sesi kembali.",
        )
        DiagCode.API_HTTP_ERR -> Triple(
            "Status HTTP gagal tidak terduga",
            "Server mengembalikan status HTTP gagal yang tidak dikenali.",
            "Jalankan Uji kunci di Pengaturan atau coba kembali beberapa saat lagi.",
        )
        DiagCode.NET_DNS -> Triple(
            "Alamat server gagal diselesaikan (DNS)",
            "Perangkat gagal mencari alamat server Gemini.",
            "Periksa koneksi internet, DNS pribadi, atau VPN lalu coba mulai sesi lagi.",
        )
        DiagCode.NET_TCP -> Triple(
            "Koneksi TCP ke server gagal",
            "Permintaan berhenti sebelum berhasil membuka koneksi ke server Gemini.",
            "Periksa jaringan Wi-Fi/seluler atau firewall, lalu coba mulai sesi kembali.",
        )
        DiagCode.NET_TLS -> Triple(
            "Jabat tangan aman HTTPS/TLS gagal",
            "Koneksi terenkripsi ke server Gemini gagal sebelum permintaan dikirim.",
            "Periksa tanggal dan jam perangkat, VPN, atau proxy jaringan lalu coba lagi.",
        )
        DiagCode.NET_ERR -> Triple(
            "Gangguan jaringan",
            "Koneksi ke server Gemini terputus saat langkah sesi berjalan.",
            "Pastikan koneksi internet stabil lalu coba mulai sesi kembali.",
        )
        DiagCode.TOOL_RESP_ERR -> Triple(
            "Respons tindakan model tidak valid",
            "Server merespons, tetapi isi JSON atau panggilan alat tidak memenuhi format aman.",
            "Coba ulangi tugas atau pastikan menggunakan model default gemini-3.8-flash.",
        )
        DiagCode.FRAME_INVALID -> Triple(
            "Bingkai tangkapan layar tidak valid",
            "Tangkapan layar untuk langkah ini hilang atau gagal dikodekan.",
            "Mulai ulang sesi dan pilih opsi Seluruh layar (Entire screen) pada izin tangkapan.",
        )
        DiagCode.CONFIG_ERR -> Triple(
            "Konfigurasi sesi tidak valid",
            "Pengaturan model, kunci API, atau parameter sesi ditolak validasi lokal.",
            "Buka Pengaturan, periksa model/batas langkah/kunci API, lalu simpan ulang.",
        )
        DiagCode.BRIDGE_ERR -> Triple(
            "Galat jembatan internal aplikasi",
            "Terjadi kesalahan komunikasi atau status internal antara Android dan inti Rust.",
            "Tutup lalu buka ulang aplikasi AgentDroid sebelum memulai sesi baru.",
        )
        DiagCode.UNKNOWN_ERR -> Triple(
            "Galat sesi tidak terklasifikasi",
            "Sesi berhenti karena alasan yang belum masuk kategori diagnostik aman.",
            "Buka Detail untuk melihat kode aman dan jalankan Uji kunci di Pengaturan.",
        )
        else -> {
            val (title, explanation, recovery) = pauseCopyFor(code)
            Triple("Berakhir: $title", explanation, recovery)
        }
    }
}

data class LocalizedRisk(
    val categoryLabel: String,
    val explanation: String,
)

/**
 * Translates Rust risk categories into natural Indonesian copy so the HUD confirmation card
 * never exposes raw snake_case identifiers.
 */
object RiskCategoryLocalizer {

    private val KNOWN_KEYS = listOf(
        "payment_or_purchase",
        "send_or_submit",
        "destructive_action",
        "untagged_target",
        "ambiguous_target",
    )

    fun localize(riskCategory: String, rawReason: String): LocalizedRisk {
        val cat = riskCategory.trim().lowercase()
        val reasonLower = rawReason.trim().lowercase()
        val key = when {
            cat in KNOWN_KEYS -> cat
            else -> KNOWN_KEYS.firstOrNull { reasonLower.contains(it) }.orEmpty()
        }
        return when (key) {
            "payment_or_purchase" -> LocalizedRisk(
                categoryLabel = "Pembayaran atau transaksi",
                explanation = "Tindakan ini terkait pembayaran, transfer, atau pembelian.",
            )
            "send_or_submit" -> LocalizedRisk(
                categoryLabel = "Pengiriman atau persetujuan",
                explanation = "Tindakan ini akan mengirim pesan, mengunggah, atau menyetujui formulir.",
            )
            "destructive_action" -> LocalizedRisk(
                categoryLabel = "Tindakan penghapusan atau perubahan permanen",
                explanation = "Tindakan ini dapat menghapus data, mencopot aplikasi, atau mengubah setelan secara permanen.",
            )
            "untagged_target" -> LocalizedRisk(
                categoryLabel = "Target layar tidak berlabel",
                explanation = "Koordinat ketukan tidak cocok dengan tombol terverifikasi di pohon Aksesibilitas.",
            )
            "ambiguous_target" -> LocalizedRisk(
                categoryLabel = "Beberapa target tumpang tindih",
                explanation = "Ada lebih dari satu kontrol interaktif di posisi yang sama; pastikan target benar.",
            )
            else -> LocalizedRisk(
                categoryLabel = "Tindakan perlu konfirmasi",
                explanation = "Sistem mendeteksi tindakan berisiko yang memerlukan persetujuan langsung Anda.",
            )
        }
    }

    fun formatForHud(riskCategory: String, rawReason: String): String {
        val localized = localize(riskCategory, rawReason)
        return "Kategori: ${localized.categoryLabel}\n${localized.explanation}"
    }
}
