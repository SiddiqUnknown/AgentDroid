package dev.agentdroid

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo

/**
 * Pure JVM-testable smart Android package resolver for OEM phones (Infinix/HiOS, Samsung, Xiaomi)
 * where stock Google package names like `com.google.android.calculator` or `com.android.deskclock`
 * may differ from the installed launchable app.
 */
object AppPackageResolver {

    data class InstalledApp(
        val packageName: String,
        val label: String,
    )

    sealed class Resolution {
        data class ExactMatch(val packageName: String) : Resolution()
        data class Resolved(val packageName: String) : Resolution()
        data class NotFound(val suggestions: List<String>) : Resolution()
    }

    private val SYNONYM_GROUPS: List<Set<String>> = listOf(
        setOf("calculator", "calc", "kalkulator"),
        setOf("clock", "deskclock", "alarm", "jam", "timer"),
        setOf("settings", "setelan", "pengaturan", "config"),
        setOf("camera", "kamera", "cam"),
        setOf("gallery", "galeri", "photos", "foto", "album", "media"),
        setOf("calendar", "kalender"),
        setOf("contacts", "contact", "kontak", "people"),
        setOf("messages", "message", "sms", "mms", "messaging", "pesan"),
        setOf("phone", "dialer", "call", "telepon", "telpon"),
        setOf("browser", "chrome", "web", "internet", "peramban"),
        setOf("files", "filemanager", "file", "berkas", "myfiles", "documentsui"),
        setOf("notes", "note", "notepad", "catatan", "keep"),
        setOf("whatsapp", "wa"),
        setOf("youtube", "yt"),
        setOf("maps", "map", "peta"),
        setOf("music", "musik", "player"),
        setOf("coc", "clash", "clashofclans", "supercell"),
        setOf("ml", "mlbb", "mobilelegends"),
        setOf("pubg", "pubgm"),
        setOf("ff", "freefire"),
        setOf("roblox"),
        setOf("genshin", "genshinimpact"),
        setOf("minecraft", "mcpe"),
    )

    fun resolveBestPackage(
        requested: String,
        installed: List<InstalledApp>,
        selfPackage: String,
        maxSuggestions: Int = 6,
    ): Resolution {
        val reqClean = requested.trim()
        val candidates = installed
            .filter {
                it.packageName.isNotBlank() &&
                    !it.packageName.equals(selfPackage, ignoreCase = true)
            }
            .distinctBy { it.packageName.lowercase() }

        if (reqClean.isEmpty() || candidates.isEmpty()) {
            return Resolution.NotFound(emptyList())
        }

        // 1. Exact package match (case-insensitive)
        candidates.firstOrNull { it.packageName.equals(reqClean, ignoreCase = true) }?.let {
            return Resolution.ExactMatch(it.packageName)
        }

        val reqTokens = extractTokens(reqClean)
        val reqLast = reqClean.substringAfterLast('.').lowercase()
        val reqExpanded = expandSynonyms(reqTokens + reqLast)

        val scored = candidates.mapNotNull { app ->
            val pkgLow = app.packageName.lowercase()
            val labelLow = app.label.lowercase()
            val lastSeg = pkgLow.substringAfterLast('.')
            val appTokens = extractTokens(pkgLow) + extractTokens(labelLow)

            var score = 0
            if (reqLast.length >= 3 && lastSeg == reqLast) score += 100
            if (reqLast.length >= 3 && labelLow == reqLast) score += 95
            if (reqLast.length >= 3 && lastSeg.contains(reqLast)) score += 60
            if (reqLast.length >= 3 && labelLow.contains(reqLast)) score += 55

            for (syn in reqExpanded) {
                if (syn.length < 2) continue
                if (lastSeg == syn) score += 80
                if (labelLow == syn) score += 85
                if (appTokens.contains(syn)) score += 40
                if (syn.length >= 4 && (lastSeg.contains(syn) || labelLow.contains(syn))) score += 25
            }

            if (score > 0) app to score else null
        }.sortedWith(
            compareByDescending<Pair<InstalledApp, Int>> { it.second }
                .thenBy { it.first.packageName.length },
        )

        val best = scored.firstOrNull()
        if (best != null && best.second >= 40) {
            return Resolution.Resolved(best.first.packageName)
        }

        val suggestions = if (scored.isNotEmpty()) {
            scored.take(maxSuggestions).map { it.first.packageName }
        } else {
            candidates
                .sortedBy { it.label.lowercase() }
                .take(maxSuggestions)
                .map { it.packageName }
        }
        return Resolution.NotFound(suggestions)
    }

    fun listLaunchableApps(context: Context): List<InstalledApp> {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
                .mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                    if (pkg.isEmpty() || pkg.equals(context.packageName, ignoreCase = true)) {
                        return@mapNotNull null
                    }
                    val label = try {
                        ri.loadLabel(pm)?.toString()?.trim().orEmpty()
                    } catch (_: Exception) {
                        ""
                    }.ifEmpty { pkg.substringAfterLast('.') }
                    val isSystem = ((ri.activityInfo?.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
                    Triple(isSystem, pkg, label)
                }
                .distinctBy { it.second.lowercase() }
                .sortedWith(
                    compareBy<Triple<Boolean, String, String>> { it.first }
                        .thenBy { it.third.lowercase() }
                        .thenBy { it.second.lowercase() },
                )
                .map { InstalledApp(it.second, it.third) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun formatInstalledAppsHint(
        apps: List<InstalledApp>,
        query: String = "",
        limit: Int = 35,
    ): String {
        val clean = apps
            .filter { it.packageName.isNotBlank() }
            .distinctBy { it.packageName.lowercase() }
        if (clean.isEmpty() || limit <= 0) return ""

        val q = query.trim()
        val selected = if (q.isEmpty()) {
            clean.take(limit)
        } else {
            val qLow = q.lowercase()
            val qTokens = expandSynonyms(extractTokens(qLow))
            clean.mapNotNull { app ->
                val labelLow = app.label.lowercase()
                val pkgLow = app.packageName.lowercase()
                val appTokens = extractTokens(labelLow) + extractTokens(pkgLow)
                var score = 0
                if (labelLow.contains(qLow)) score += 100
                if (pkgLow.contains(qLow)) score += 90
                for (tok in qTokens) {
                    if (tok.length < 2) continue
                    if (labelLow == tok || pkgLow.substringAfterLast('.') == tok) score += 70
                    if (appTokens.contains(tok)) score += 40
                    if (tok.length >= 4 && (labelLow.contains(tok) || pkgLow.contains(tok))) score += 20
                }
                if (score > 0) app to score else null
            }
                .sortedWith(
                    compareByDescending<Pair<InstalledApp, Int>> { it.second }
                        .thenBy { it.first.label.lowercase() },
                )
                .take(limit)
                .map { it.first }
        }

        if (selected.isEmpty()) return "(tidak ada aplikasi cocok)"
        return selected.joinToString("\n") { app ->
            val label = app.label.trim().ifEmpty { app.packageName.substringAfterLast('.') }
            "$label (${app.packageName})"
        }
    }

    private fun extractTokens(raw: String): Set<String> = raw
        .lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 2 && it !in NOISE_TOKENS }
        .toSet()

    private fun expandSynonyms(tokens: Set<String>): Set<String> {
        val out = LinkedHashSet<String>()
        for (tok in tokens) {
            if (tok.isBlank()) continue
            out.add(tok)
            for (group in SYNONYM_GROUPS) {
                if (tok in group || group.any { g -> g.length >= 4 && tok.contains(g) }) {
                    out.addAll(group)
                }
            }
        }
        return out
    }

    private val NOISE_TOKENS = setOf(
        "com",
        "org",
        "net",
        "app",
        "android",
        "google",
        "transsion",
        "infinix",
        "tecno",
        "itel",
        "hios",
        "sec",
        "samsung",
        "xiaomi",
        "miui",
        "coloros",
        "oppo",
        "vivo",
        "apps",
        "mobile",
        "client",
        "lite",
    )
}
