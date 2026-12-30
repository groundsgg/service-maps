package gg.grounds.derive

import gg.grounds.cinematic.actor.Actor
import gg.grounds.cinematic.actor.ActorSource
import gg.grounds.cinematic.asset.SceneValidator
import gg.grounds.cinematic.scene.CameraPath
import gg.grounds.cinematic.scene.Cinematic
import gg.grounds.cinematic.visual.*
import gg.grounds.dialogue.core.definition.DialogueDefinition
import gg.grounds.domain.DeriveFailureScope
import gg.grounds.domain.DeriveProblem
import gg.grounds.scene.format.AssetCatalog
import gg.grounds.scene.format.AssetKind
import gg.grounds.scene.format.Npc
import gg.grounds.scene.format.SceneDocument
import java.nio.charset.CharacterCodingException
import java.nio.file.Files

/**
 * Check exported shots against this exact upload. Drafts beside the export directories may be
 * incomplete.
 */
internal object CinematicBundleValidation {
    private val roots = setOf("cinematics/paths", "cinematics/sequences", "cinematics/scenes")
    private val validator = SceneValidator()
    private val asset = Regex("cinematics/(paths|sequences|scenes)/([a-z0-9_-]{1,48})[.]json")

    private val vanillaSounds by lazy {
        requireNotNull(javaClass.getResourceAsStream("/net/minestom/data/sound_event.json")).use {
            com.fasterxml.jackson.databind
                .ObjectMapper()
                .readTree(it)
                .fieldNames()
                .asSequence()
                .toSet()
        }
    }
    private val guardClips = setOf("idle", "walk", "wave", "run", "sneak", "fly", "talk")
    private val visuals =
        VisualRegistry(true)
            .register(VisualEffect(VisualChannel.PACK, "cinematic:vignette")) {
                error("Validation only")
            }
            .register(VisualEffect(VisualChannel.PARTICLE, "demo:sparks")) {
                error("Validation only")
            }

    fun problem(
        spool: List<SpoolEntry>,
        limits: ArchiveLimits,
        scene: SceneDocument? = null,
        assets: AssetCatalog? = null,
        dialogues: ValidatedDialogueContent? = null,
    ): DeriveProblem? {
        val exports =
            spool.filter { entry ->
                roots.any { entry.path == it || entry.path.startsWith("$it/") }
            }
        if (exports.isEmpty()) return null
        val templates =
            scene
                ?.elements
                .orEmpty()
                .filterIsInstance<Npc>()
                .filter { it.visible }
                .associateBy { it.id.value }
        val models =
            assets
                ?.assets
                ?.values
                .orEmpty()
                .filter { it.kind == AssetKind.NPC_BODY }
                .associateBy { it.key.value }
        val exits =
            dialogues?.catalogue?.entries().orEmpty().mapValues { (_, entry) ->
                val graph = entry.definition()
                val ends =
                    graph
                        .nodes()
                        .filterValues { it is DialogueDefinition.End && it.reason() == "completed" }
                        .keys
                val first = graph.nodes()[graph.entry()]
                when {
                    ends.isEmpty() -> null
                    first is DialogueDefinition.Message &&
                        first.choices().isEmpty() &&
                        first.next() in ends -> emptySet()
                    else -> ends
                }
            }
        fun missing(entry: SpoolEntry, pointer: String, kind: String) =
            DeriveProblem(
                DeriveFailureScope.CONTENT,
                entry.path,
                "CINEMATIC",
                null,
                "Unknown cinematic $kind at $pointer",
                pointer = pointer,
            )
        fun actors(entry: SpoolEntry, prefix: String, roles: List<Actor>): DeriveProblem? {
            for ((i, role) in roles.withIndex()) {
                val path = "$prefix.stage.actors[$i]"
                val key =
                    when (role.source) {
                        ActorSource.WORLD -> return missing(entry, "$path.source", "actor source")
                        ActorSource.TEMPLATE -> templates[role.reference]?.body?.value
                        ActorSource.MODEL -> role.reference
                    }
                val clips =
                    if (role.source == ActorSource.MODEL && key == "guard") guardClips
                    else
                        models[key]?.animations?.map { it.value }?.toSet()
                            ?: return missing(entry, "$path.reference", "NPC")
                role.clips.forEachIndexed { j, clip ->
                    if (clip.clip !in clips)
                        return missing(entry, "$path.clips[$j].clip", "animation")
                }
                role.points.forEachIndexed { j, point ->
                    if (point.custom != null && point.custom !in clips)
                        return missing(entry, "$path.points[$j].custom", "animation")
                }
            }
            return null
        }
        var bytes = 0L
        val paths = mutableMapOf<String, SpoolEntry>()
        val sequences = mutableListOf<SpoolEntry>()
        for (entry in exports) {
            if (entry.directory && entry.path in roots) continue
            val match = asset.matchEntire(entry.path)
            if (entry.directory || match == null)
                return failure(entry, "Invalid cinematic export path")
            val size = Files.size(requireNotNull(entry.file))
            bytes += size
            // Match the runtime loader's per-document ceiling and the worker's scene budget.
            if (size > 262144 || bytes > limits.maxSceneBytes)
                return failure(entry, "Cinematic export exceeds size limit")
            val (type, id) = match.destructured
            when (type) {
                "paths" -> paths[id] = entry
                "sequences" -> sequences.add(entry)
                "scenes" -> {
                    val result =
                        parse(entry) { validator.validate(id, it) }
                            ?: return failure(entry, "Invalid cinematic scene encoding")
                    val doc = result.document
                    if (doc != null) {
                        doc.checkDialogues(exits::get)?.let {
                            return missing(entry, it.path, "dialogue or outcome")
                        }
                        doc.checkVisuals(visuals)?.let {
                            return missing(entry, it.path, "visual")
                        }
                        for ((chapter, part) in doc.chapters) {
                            val prefix = if (chapter == doc.id) "$" else "$.chapters.$chapter"
                            actors(
                                    entry,
                                    prefix,
                                    doc.graph.scenes.getValue(chapter).plan.stage.actors,
                                )
                                ?.let {
                                    return it
                                }
                            part.audio.forEachIndexed { index, clip ->
                                if (
                                    clip.asset !in setOf("gate", "step") &&
                                        clip.asset !in vanillaSounds
                                )
                                    return missing(entry, "$prefix.audio[$index].asset", "sound")
                            }
                        }
                        continue
                    }
                    val issue = requireNotNull(result.problem)
                    return DeriveProblem(
                        DeriveFailureScope.CONTENT,
                        entry.path,
                        "CINEMATIC",
                        null,
                        "Invalid cinematic scene (${issue.code} at ${issue.path})",
                        pointer = issue.path,
                    )
                }
            }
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
            actors(entry, "$", sequence.stage.actors)?.let {
                return it
            }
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
