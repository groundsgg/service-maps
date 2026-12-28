package gg.grounds.derive

import gg.grounds.cinematic.editor.CameraPath
import gg.grounds.cinematic.editor.Cinematic
import gg.grounds.domain.DeriveFailureScope
import gg.grounds.domain.DeriveProblem
import java.nio.charset.CharacterCodingException
import java.nio.file.Files

/**
 * Check exported shots against this exact upload. Drafts beside the export directories may be
 * incomplete.
 */
internal object CinematicBundleValidation {
    private const val PATHS = "cinematics/paths"
    private const val SEQUENCES = "cinematics/sequences"
    private val asset = Regex("cinematics/(paths|sequences)/([a-z0-9_-]{1,48})[.]json")

    fun problem(spool: List<SpoolEntry>, limits: ArchiveLimits): DeriveProblem? {
        val exports =
            spool.filter {
                it.path.startsWith("$PATHS/") ||
                    it.path.startsWith("$SEQUENCES/") ||
                    it.path == PATHS ||
                    it.path == SEQUENCES
            }
        if (exports.isEmpty()) return null
        var bytes = 0L
        val paths = mutableMapOf<String, SpoolEntry>()
        val sequences = mutableListOf<SpoolEntry>()
        for (entry in exports) {
            if (entry.directory && entry.path in setOf(PATHS, SEQUENCES)) continue
            val match = asset.matchEntire(entry.path)
            if (entry.directory || match == null)
                return failure(entry, "Invalid cinematic export path")
            val size = Files.size(requireNotNull(entry.file))
            bytes += size
            // Match the runtime loader's per-document ceiling and the worker's scene budget.
            if (size > 262144 || bytes > limits.maxSceneBytes)
                return failure(entry, "Cinematic export exceeds size limit")
            if (match.groupValues[1] == "paths") paths[match.groupValues[2]] = entry
            else sequences.add(entry)
        }

        // Retain only timing facts across documents. A compiled path can have a large adaptive
        // arc table, and a map can reuse the same path in many different sequences.
        val facts = mutableMapOf<String, PathFacts>()
        for ((id, entry) in paths) {
            val path =
                parse(entry, CameraPath::fromJson)
                    ?: return failure(entry, "Invalid cinematic camera path")
            facts[id] = PathFacts(path.points.size, path.flight.duration)
        }
        for (entry in sequences) {
            val sequence =
                parse(entry, Cinematic::fromJson)
                    ?: return failure(entry, "Invalid cinematic sequence")
            var elapsed = 0.0
            for (shot in sequence.shots) {
                val path =
                    facts[shot.path] ?: return failure(entry, "Missing cinematic path ${shot.path}")
                if (shot.cues.keys.any { it >= path.points })
                    return failure(entry, "Cue outside cinematic path ${shot.path}")
                if ((shot.pan?.keys?.last()?.seconds ?: 0.0) > path.duration)
                    return failure(entry, "Pan exceeds cinematic path ${shot.path}")
                val end = elapsed + path.duration
                if (!end.isFinite() || end <= elapsed)
                    return failure(entry, "Invalid cinematic sequence duration")
                elapsed = end
            }
            try {
                sequence.stage.validate(elapsed)
            } catch (_: IllegalArgumentException) {
                return failure(entry, "Actor track exceeds cinematic duration")
            }
        }
        return null
    }

    private data class PathFacts(val points: Int, val duration: Double)

    private fun <T> parse(entry: SpoolEntry, decode: (String) -> T): T? =
        try {
            decode(Files.readString(requireNotNull(entry.file)))
        } catch (_: CharacterCodingException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun failure(entry: SpoolEntry, message: String) =
        DeriveProblem(DeriveFailureScope.CONTENT, entry.path, "CINEMATIC", null, message)
}
