package dev.agentdroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class MemoryFact(
    val id: String,
    val text: String,
    val updatedAtMs: Long,
)

data class AppPlaybook(
    val appPackage: String,
    val steps: List<String>,
    val successCount: Int,
    val updatedAtMs: Long,
)

data class AgentMemorySnapshot(
    val facts: List<MemoryFact> = emptyList(),
    val playbooks: List<AppPlaybook> = emptyList(),
)

data class SaveMemoryResult(
    val saved: Boolean,
    val reason: String,
)

interface MemoryPersistence {
    fun load(): String?
    fun save(json: String): Boolean
    fun clear()
}

class KeyStoreMemoryPersistence(private val context: Context) : MemoryPersistence {
    override fun load(): String? = KeyStoreVault.loadEncryptedMemoryJson(context)

    override fun save(json: String): Boolean = KeyStoreVault.saveEncryptedMemoryJson(context, json)

    override fun clear() {
        KeyStoreVault.clearEncryptedMemory(context)
    }
}

object AgentMemorySanitizer {
    const val MAX_PLAYBOOK_STEPS = 6

    private val SENSITIVE_PACKAGE_SUBSTRINGS = listOf(
        "bank",
        "bca",
        "mybca",
        "mandiri",
        "livin",
        "bri",
        "brimo",
        "bni",
        "bsi",
        "cimb",
        "danamon",
        "permata",
        "seabank",
        "jago",
        "gopay",
        "ovo",
        "dana",
        "linkaja",
        "shopeepay",
        "paypal",
        "wallet",
        "authenticator",
        "keepass",
        "bitwarden",
        "1password",
        "lastpass",
        "keychain",
        "finan",
    )

    private val SENSITIVE_WORD_REGEX = Regex(
        """\b(pin|otp|cvv|cvc|ktp|nik|npwp|auth|login|token|secret|bearer|passwd|password|passcode|biometric)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val SENSITIVE_PHRASES = listOf(
        "kata sandi",
        "kode verifikasi",
        "verification code",
        "security code",
        "kode keamanan",
        "kartu kredit",
        "credit card",
        "rekening",
        "transfer",
        "bayar",
        "payment",
        "api key",
        "api_key",
        "seed phrase",
        "recovery phrase",
        "private key",
        "masuk akun",
        "saldo",
    )

    private val GEMINI_KEY_REGEX = Regex("""AIza[A-Za-z0-9_-]{8,}""")
    private val EMAIL_REGEX = Regex("""[^\s@]+@[^\s@]+\.[^\s@]+""")
    private val LONG_DIGITS_REGEX = Regex("""\d{6,}""")
    private val CARD_GROUP_REGEX = Regex("""\d{4}[\s-]\d{4}""")
    private val SECRET_NEAR_DIGITS_REGEX = Regex(
        """\b(pin|otp|kode|code|pass|sandi|verif|cvv|cvc)\b\D{0,8}\d{4,}""",
        RegexOption.IGNORE_CASE,
    )

    fun isSensitivePackage(packageName: String): Boolean {
        val low = packageName.trim().lowercase(Locale.ROOT)
        if (low.isEmpty()) return false
        return SENSITIVE_PACKAGE_SUBSTRINGS.any { low.contains(it) }
    }

    fun sanitizeText(raw: String, maxChars: Int = 140): String? {
        val normalized = raw.replace(Regex("""\s+"""), " ").trim()
        if (normalized.length < 3) return null

        val lower = normalized.lowercase(Locale.ROOT)
        if (SENSITIVE_WORD_REGEX.containsMatchIn(normalized)) return null
        if (SENSITIVE_PHRASES.any { lower.contains(it) }) return null
        if (GEMINI_KEY_REGEX.containsMatchIn(normalized)) return null
        if (EMAIL_REGEX.containsMatchIn(normalized)) return null
        if (LONG_DIGITS_REGEX.containsMatchIn(normalized)) return null
        if (CARD_GROUP_REGEX.containsMatchIn(normalized)) return null
        if (SECRET_NEAR_DIGITS_REGEX.containsMatchIn(normalized)) return null

        return if (normalized.length <= maxChars) normalized else normalized.substring(0, maxChars).trim()
    }

    fun sanitizePlaybookSteps(appPackage: String, rawSteps: List<String>): List<String>? {
        val pkg = appPackage.trim()
        if (pkg.isEmpty() || isSensitivePackage(pkg)) return null

        val cleaned = ArrayList<String>(MAX_PLAYBOOK_STEPS)
        for (raw in rawSteps) {
            val safe = sanitizeText(raw, maxChars = 64) ?: continue
            if (cleaned.lastOrNull().equals(safe, ignoreCase = true)) continue
            cleaned.add(safe)
            if (cleaned.size >= MAX_PLAYBOOK_STEPS) break
        }
        return if (cleaned.size >= 2) cleaned else null
    }
}

class AgentMemoryStore(
    private val persistence: MemoryPersistence,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    fun loadSnapshot(): AgentMemorySnapshot = synchronized(lock) {
        loadSnapshotLocked()
    }

    fun saveFact(rawText: String): SaveMemoryResult = synchronized(lock) {
        val clean = AgentMemorySanitizer.sanitizeText(rawText)
            ?: return@synchronized SaveMemoryResult(
                saved = false,
                reason = "Ditolak: mengandung data sensitif atau terlalu pendek.",
            )

        val now = clockMs()
        val current = loadSnapshotLocked()
        val remaining = current.facts.filterNot { it.text.equals(clean, ignoreCase = true) }
        val existingId = current.facts.firstOrNull { it.text.equals(clean, ignoreCase = true) }?.id
        val newFact = MemoryFact(
            id = existingId ?: "f-$now-${current.facts.size}",
            text = clean,
            updatedAtMs = now,
        )
        val updatedFacts = (remaining + newFact)
            .sortedByDescending { it.updatedAtMs }
            .take(MAX_FACTS)

        val ok = persistLocked(current.copy(facts = updatedFacts))
        if (ok) {
            SaveMemoryResult(saved = true, reason = "Disimpan: $clean")
        } else {
            SaveMemoryResult(saved = false, reason = "Gagal mengenkripsi memori di perangkat.")
        }
    }

    fun deleteMatching(query: String): Int = synchronized(lock) {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return@synchronized 0

        val current = loadSnapshotLocked()
        val keptFacts = current.facts.filterNot { it.text.lowercase(Locale.ROOT).contains(q) }
        val keptPlaybooks = current.playbooks.filterNot { pb ->
            pb.appPackage.lowercase(Locale.ROOT).contains(q) ||
                pb.steps.joinToString(" ").lowercase(Locale.ROOT).contains(q)
        }
        val removed = (current.facts.size - keptFacts.size) + (current.playbooks.size - keptPlaybooks.size)
        if (removed > 0) {
            persistLocked(AgentMemorySnapshot(facts = keptFacts, playbooks = keptPlaybooks))
        }
        removed
    }

    fun recordPlaybook(appPackage: String, rawSteps: List<String>): Boolean = synchronized(lock) {
        val pkg = appPackage.trim()
        val cleanSteps = AgentMemorySanitizer.sanitizePlaybookSteps(pkg, rawSteps)
            ?: return@synchronized false

        val now = clockMs()
        val current = loadSnapshotLocked()
        val stepKey = cleanSteps.joinToString("\u0000") { it.lowercase(Locale.ROOT) }
        val existing = current.playbooks.firstOrNull { pb ->
            pb.appPackage.equals(pkg, ignoreCase = true) &&
                pb.steps.joinToString("\u0000") { it.lowercase(Locale.ROOT) } == stepKey
        }
        val others = current.playbooks.filterNot { it === existing }
        val entry = if (existing != null) {
            existing.copy(
                steps = cleanSteps,
                successCount = existing.successCount + 1,
                updatedAtMs = now,
            )
        } else {
            AppPlaybook(
                appPackage = pkg,
                steps = cleanSteps,
                successCount = 1,
                updatedAtMs = now,
            )
        }
        val updatedPlaybooks = (others + entry)
            .sortedWith(
                compareByDescending<AppPlaybook> { it.successCount }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(MAX_PLAYBOOKS)

        persistLocked(current.copy(playbooks = updatedPlaybooks))
    }

    fun clearAll() = synchronized(lock) {
        persistence.clear()
    }

    fun formatForSystemPrompt(maxChars: Int = MAX_PROMPT_CHARS): String = synchronized(lock) {
        val snap = loadSnapshotLocked()
        if (snap.facts.isEmpty() && snap.playbooks.isEmpty()) return@synchronized ""

        val sb = StringBuilder("[MEMORI & KEBIASAAN PENGGUNA]")
        for (fact in snap.facts) {
            val line = "\n- ${fact.text}"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        for (pb in snap.playbooks) {
            val line = "\n- Playbook ${pb.appPackage} (${pb.successCount}x): ${pb.steps.joinToString(" -> ")}"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        if (sb.length == "[MEMORI & KEBIASAAN PENGGUNA]".length) "" else sb.toString()
    }

    fun formatSummaryForSettings(): String = synchronized(lock) {
        val snap = loadSnapshotLocked()
        if (snap.facts.isEmpty() && snap.playbooks.isEmpty()) {
            return@synchronized "Belum ada memori tersimpan. Ajari AI lewat suara (mis. \"ingat ya, kalau putar musik buka YouTube Music\") atau gunakan AgentDroid seperti biasa."
        }
        val sb = StringBuilder()
        sb.append("Tersimpan: ${snap.facts.size} kebiasaan · ${snap.playbooks.size} playbook")
        val previews = ArrayList<String>(5)
        for (f in snap.facts) {
            if (previews.size >= 5) break
            previews.add("• ${f.text}")
        }
        for (pb in snap.playbooks) {
            if (previews.size >= 5) break
            previews.add("• ${pb.appPackage} (${pb.successCount}x): ${pb.steps.joinToString(" -> ")}")
        }
        if (previews.isNotEmpty()) {
            sb.append('\n').append(previews.joinToString("\n"))
        }
        sb.toString()
    }

    private fun loadSnapshotLocked(): AgentMemorySnapshot {
        val raw = persistence.load()?.trim().orEmpty()
        if (raw.isEmpty()) return AgentMemorySnapshot()
        return try {
            val root = JSONObject(raw)
            val factsArr = root.optJSONArray("facts") ?: JSONArray()
            val facts = ArrayList<MemoryFact>(factsArr.length())
            for (i in 0 until factsArr.length()) {
                val obj = factsArr.optJSONObject(i) ?: continue
                val text = obj.optString("text", "").trim()
                if (text.isEmpty()) continue
                facts.add(
                    MemoryFact(
                        id = obj.optString("id", "f-$i"),
                        text = text,
                        updatedAtMs = obj.optLong("updatedAtMs", 0L),
                    ),
                )
            }

            val pbArr = root.optJSONArray("playbooks") ?: JSONArray()
            val playbooks = ArrayList<AppPlaybook>(pbArr.length())
            for (i in 0 until pbArr.length()) {
                val obj = pbArr.optJSONObject(i) ?: continue
                val pkg = obj.optString("appPackage", "").trim()
                val stepsArr = obj.optJSONArray("steps") ?: continue
                val steps = ArrayList<String>(stepsArr.length())
                for (j in 0 until stepsArr.length()) {
                    val s = stepsArr.optString(j, "").trim()
                    if (s.isNotEmpty()) steps.add(s)
                }
                if (pkg.isEmpty() || steps.size < 2) continue
                playbooks.add(
                    AppPlaybook(
                        appPackage = pkg,
                        steps = steps,
                        successCount = obj.optInt("successCount", 1).coerceAtLeast(1),
                        updatedAtMs = obj.optLong("updatedAtMs", 0L),
                    ),
                )
            }

            AgentMemorySnapshot(
                facts = facts.sortedByDescending { it.updatedAtMs }.take(MAX_FACTS),
                playbooks = playbooks
                    .sortedWith(
                        compareByDescending<AppPlaybook> { it.successCount }
                            .thenByDescending { it.updatedAtMs },
                    )
                    .take(MAX_PLAYBOOKS),
            )
        } catch (_: Exception) {
            AgentMemorySnapshot()
        }
    }

    private fun persistLocked(snapshot: AgentMemorySnapshot): Boolean {
        val factsArr = JSONArray()
        for (f in snapshot.facts) {
            factsArr.put(
                JSONObject()
                    .put("id", f.id)
                    .put("text", f.text)
                    .put("updatedAtMs", f.updatedAtMs),
            )
        }
        val pbArr = JSONArray()
        for (pb in snapshot.playbooks) {
            val stepsArr = JSONArray()
            for (s in pb.steps) stepsArr.put(s)
            pbArr.put(
                JSONObject()
                    .put("appPackage", pb.appPackage)
                    .put("steps", stepsArr)
                    .put("successCount", pb.successCount)
                    .put("updatedAtMs", pb.updatedAtMs),
            )
        }
        val json = JSONObject()
            .put("facts", factsArr)
            .put("playbooks", pbArr)
            .toString()
        return persistence.save(json)
    }

    companion object {
        const val MAX_FACTS = 20
        const val MAX_PLAYBOOKS = 12
        const val MAX_PROMPT_CHARS = 1600

        fun forContext(context: Context): AgentMemoryStore =
            AgentMemoryStore(KeyStoreMemoryPersistence(context.applicationContext))
    }
}
