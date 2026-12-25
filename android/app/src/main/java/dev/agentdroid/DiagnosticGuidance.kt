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

    private val TOKEN_REGEX = Regex("""^(?:PRE|CAP|POST|STEP|CONF|DISP|STOP):([A-Z0-9_]+)""")

    fun extractCode(rawSummary: String): DiagCode? {
        val match = TOKEN_REGEX.find(rawSummary.trim()) ?: return null
        return CODE_BY_NAME[match.groupValues[1]]
    }

    fun describePause(rawSummary: String): GuidanceEntry {
        val clean = rawSummary.trim().ifEmpty { "None" }
        if (clean == "None" || clean == "None (current session)") {
            return GuidanceEntry(
                title = "Belum ada jeda",
                explanation = "Sesi saat ini belum pernah dijeda oleh pemeriksaan keamanan atau layanan.",
                recovery = "Tidak ada tindakan yang diperlukan.",
                code = null,
                compactLine = clean,
            )
        }
        val code = extractCode(clean) ?: return GuidanceEntry(
            title = "Jeda keamanan tercatat",
            explanation = "Ringkasan jeda tidak menggunakan kode diagnostik yang dikenal sehingga rincian mentah tidak ditampilkan.",
            recovery = "Periksa layar aktif, lalu tekan Lanjutkan atau mulai sesi baru jika sudah aman.",
            code = DiagCode.STEP_PAUSED_UNKNOWN,
            compactLine = clean,
        )
        val (title, explanation, recovery) = pauseCopyFor(code)
        return GuidanceEntry(
            title = title,
            explanation = explanation,
            recovery = recovery,
            code = code,
            compactLine = clean,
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
                compactLine = clean,
            )
        }
        if (clean == "Running") {
            return GuidanceEntry(
                title = "Sesi sedang berjalan",
                explanation = "Agen aktif atau menunggu tindakan berikutnya.",
                recovery = "Gunakan HUD, notifikasi, tombol Hentikan sesi, atau Volume Naik/Turun untuk berhenti darurat.",
                code = null,
                compactLine = clean,
            )
        }
        val code = extractCode(clean) ?: return GuidanceEntry(
            title = "Sesi berakhir",
            explanation = "Ringkasan akhir sesi tersimpan secara lokal.",
            recovery = "Tekan Mulai sesi bila ingin menjalankan tugas baru.",
            code = null,
            compactLine = clean,
        )
        val (title, explanation, recovery) = endCopyFor(code)
        return GuidanceEntry(
            title = title,
            explanation = explanation,
            recovery = recovery,
            code = code,
            compactLine = clean,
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
