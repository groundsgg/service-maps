package gg.grounds.derive

import com.github.luben.zstd.ZstdOutputStream
import gg.grounds.catalog.CatalogContentException
import gg.grounds.catalog.CatalogTransferException
import gg.grounds.cinematic.asset.CinematicFiles
import gg.grounds.cinematic.asset.SceneDocument
import gg.grounds.domain.DeriveProblem
import gg.grounds.scene.format.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SceneDeriverTest {
    @Test
    fun `actor bindings survive map processing and invalid references or times are rejected`() {
        val actor =
            gg.grounds.cinematic.actor.Actor(
                "guard",
                "guard",
                listOf(
                    gg.grounds.cinematic.actor.Waypoint(
                        gg.grounds.cinematic.core.Vec3(0.0, 0.0, 0.0)
                    )
                ),
                clips = listOf(gg.grounds.cinematic.actor.ClipWindow(0.0, 1.0, "wave")),
            )
        val stage =
            gg.grounds.cinematic.actor.Stage(
                listOf(actor),
                listOf(gg.grounds.cinematic.actor.FocusKey(0.0, "guard")),
            )
        val sequence =
            gg.grounds.cinematic.scene
                .Cinematic(listOf(gg.grounds.cinematic.scene.Shot("track")), stage)
                .toJson()
        fun derive(json: String) =
            cinematicOutcome(
                mapOf(cameraFile to pathBytes, sequenceFile to json.encodeToByteArray())
            )
        val valid = assertInstanceOf(SceneDerivationOutcome.Valid::class.java, derive(sequence))
        val files =
            Files.newInputStream(valid.bundle.path).use {
                SafeTarZstdReader().read(it, Files.createTempDirectory("actors"))
            }
        val root = files.single { it.path == sequenceFile }.file!!.parent.parent
        val plan = CinematicFiles(root).load("storm")
        assertEquals("wave", plan.stage.actors.single().clips.single().clip)
        for (invalid in
            listOf(
                sequence.replace("\"duration\": 1.0", "\"duration\": 9.0"),
                sequence.replace("\"target\": \"guard\"", "\"target\": \"missing\""),
            )) {
            assertEquals(
                sequenceFile,
                assertInstanceOf(SceneDerivationOutcome.Invalid::class.java, derive(invalid))
                    .problems
                    .single()
                    .path,
            )
        }
    }

    // Exported by library-cinematic v0.8.0, examples/cinematics/scenes/market.json.
    private val marketFile = "cinematics/scenes/market.json"
    private val market = javaClass.getResource("/$marketFile")!!.readText()

    @Test
    fun `portable market survives derivation and loads without other exports`() {
        val source =
            mapOf(
                marketFile to market.encodeToByteArray(),
                "cinematics/draft.json" to "{".encodeToByteArray(),
            )
        val valid =
            assertInstanceOf(SceneDerivationOutcome.Valid::class.java, cinematicOutcome(source))
        val files =
            Files.newInputStream(valid.bundle.path)
                .use { SafeTarZstdReader().read(it, Files.createTempDirectory("market-bundle")) }
                .associateBy { it.path }
        source.forEach { (name, bytes) ->
            assertArrayEquals(bytes, Files.readAllBytes(files.getValue(name).file))
        }
        val scene = SceneDocument.fromJson(Files.readString(files.getValue(marketFile).file))
        assertEquals(setOf("market", "gate", "square"), scene.chapters.keys)
        assertEquals("guard", scene.plan.stage.actors.single().id)
    }

    @Test
    fun `invalid portable exports identify the archive entry and scene field`() {
        fun reject(name: String, bytes: ByteArray): DeriveProblem {
            val outcome = cinematicOutcome(mapOf(name to bytes))
            val error =
                assertInstanceOf(SceneDerivationOutcome.Invalid::class.java, outcome)
                    .problems
                    .single()
            assertEquals(name, error.path)
            assertEquals("CINEMATIC", error.code)
            return error
        }
        val invalid = market.replace("\"actor\": \"guard\"", "\"actor\": \"absent\"")
        val problem = reject(marketFile, invalid.encodeToByteArray())
        assertEquals("$.audio[1].actor", problem.pointer)
        assertTrue(problem.message.contains("UNKNOWN_REFERENCE"))
        assertEquals(
            "$.id",
            reject("cinematics/scenes/other.json", market.encodeToByteArray()).pointer,
        )
        reject("cinematics/scenes/Bad.json", market.encodeToByteArray())
        reject(marketFile, byteArrayOf(0xff.toByte()))
        reject(marketFile, ByteArray(262145))
        reject(marketFile, market.replace("\"volume\": 0.7", "\"volume\": 2").encodeToByteArray())
    }

    @Test
    fun `portable scenes count toward the shared cinematic budget`() {
        val path = Files.createTempFile("track", ".json")
        val scene = Files.createTempFile("market", ".json")
        Files.write(path, pathBytes)
        Files.writeString(scene, market)
        val issue =
            CinematicBundleValidation.problem(
                listOf(SpoolEntry(cameraFile, path, false), SpoolEntry(marketFile, scene, false)),
                ArchiveLimits(maxSceneBytes = Files.size(scene).toInt()),
            )
        assertEquals(marketFile, issue?.path)
    }

    private fun cinematicOutcome(files: Map<String, ByteArray>): SceneDerivationOutcome {
        val source = archive(files)
        return SceneDeriver(emptyCatalogResolver)
            .derive(
                ByteArrayInputStream(source),
                digest(source),
                Files.createTempDirectory("derive-cinematic"),
            )
    }

    private val cameraFile = "cinematics/paths/track.json"
    private val sequenceFile = "cinematics/sequences/storm.json"
    private val pathBytes =
        """{"type":"camera-path","version":1,"points":[
    {"position":[0,64,0],"lookAt":[0,64,5],"speed":5,"holdSeconds":0,"cut":false,"easing":"CONSTANT"},
    {"position":[5,64,0],"lookAt":[0,64,5],"speed":5,"holdSeconds":0,"cut":false,"easing":"CONSTANT"}]}"""
            .encodeToByteArray()
    private val storm =
        """{"type":"cinematic","version":4,"shots":[{"path":"track","cues":[{"point":2,"caption":"Gewitter","sound":"NONE","grade":"KEEP","transition":"NONE","scene":{"weather":"THUNDER","timeOfDay":18000,"shake":2,"event":"demo:storm"}}]}]}"""

    @Test
    fun `exported cinematic survives derivation and loads from the runtime bundle`() {
        val source =
            mapOf(
                cameraFile to pathBytes,
                sequenceFile to storm.encodeToByteArray(),
                "cinematics/work.json" to """{"version":1,"points":[]}""".encodeToByteArray(),
            )
        val result =
            assertInstanceOf(SceneDerivationOutcome.Valid::class.java, cinematicOutcome(source))
        val files =
            Files.newInputStream(result.bundle.path)
                .use { SafeTarZstdReader().read(it, Files.createTempDirectory("read-cinematic")) }
                .associateBy { it.path }
        source.forEach { (name, bytes) ->
            assertArrayEquals(bytes, Files.readAllBytes(files.getValue(name).file))
        }
        val root = files.getValue(sequenceFile).file!!.parent.parent
        val plan = CinematicFiles(root).load("storm")
        assertEquals(1f, plan.environment(plan.duration).thunder)
        assertEquals(2.0, plan.duration)
        val events = mutableListOf<String>()
        plan.timeline().advanceTo(plan.duration) { arrival ->
            arrival.cue.scene?.event?.let(events::add)
        }
        assertEquals(listOf("demo:storm"), events)
    }

    @Test
    fun `bad cinematic assets reject the upload with the offending path`() {
        for ((name, bytes) in
            listOf(
                cameraFile to byteArrayOf(0xff.toByte()),
                cameraFile to ByteArray(262145),
                sequenceFile to storm.replace("track", "absent").encodeToByteArray(),
                sequenceFile to storm.replace("\"point\":2", "\"point\":3").encodeToByteArray(),
                sequenceFile to storm.replace("demo:storm", "bad marker").encodeToByteArray(),
                sequenceFile to
                    storm
                        .replace(
                            "\"cues\":",
                            "\"pan\":{\"easing\":\"CONSTANT\",\"keys\":[{\"seconds\":10,\"yaw\":0,\"pitch\":0}]},\"cues\":",
                        )
                        .encodeToByteArray(),
                "cinematics/sequences/Bad.json" to storm.encodeToByteArray(),
            )) {
            val source =
                mapOf(cameraFile to pathBytes, sequenceFile to storm.encodeToByteArray()) +
                    (name to bytes)
            val error =
                assertInstanceOf(
                        SceneDerivationOutcome.Invalid::class.java,
                        cinematicOutcome(source),
                    )
                    .problems
                    .single()
            assertEquals("CINEMATIC", error.code)
            assertEquals(name, error.path)
            assertEquals("CONTENT", error.scope.name)
        }
    }

    @Test
    fun `dialogue action derives with production revision four and retains required facts`() {
        val result =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                deriveNavigatorScene("4", dialogueAction(), catalog = dialogueCatalog()),
            )
        assertEquals("4", result.scene.actionCatalog?.version)
        assertEquals(listOf("grounds:lobby/start_dialogue"), result.scene.requiredActions)
        val files =
            SafeTarZstdReader()
                .read(
                    Files.newInputStream(result.bundle.path),
                    Files.createTempDirectory("dialogue-bundle"),
                )
                .associateBy { it.path }
        val document =
            assertInstanceOf(
                    SceneDecodeResult.Success::class.java,
                    SceneJson.decode(Files.readAllBytes(files.getValue("scene.json").file)),
                )
                .scene
        val action = (document.elements.single() as Npc).bindings.single().actions.single()
        assertEquals(dialogueAction(), action)
    }

    @Test
    fun `dialogue derivation rejects missing and incorrectly typed arguments`() {
        val catalog = dialogueCatalog()
        val valid = dialogueAction().arguments
        listOf("dialogue", "speaker").forEach { name ->
            val key = LocalId(name)
            listOf(valid - key, valid + (key to BooleanArgument(true))).forEach { arguments ->
                assertInstanceOf(
                    SceneDerivationOutcome.Invalid::class.java,
                    deriveNavigatorScene(
                        "4",
                        ApplicationAction(ActionKey("grounds:lobby/start_dialogue"), arguments),
                        catalog = catalog,
                    ),
                )
            }
        }
    }

    private fun dialogueCatalog() =
        gg.grounds.catalog
            .DefaultNamespaceCatalogResolver()
            .resolve(
                "grounds",
                gg.grounds.domain.CatalogReference("grounds:assets", "1"),
                gg.grounds.domain.CatalogReference("grounds:actions", "4"),
            )
            .catalog

    private fun dialogueAction() =
        ApplicationAction(
            ActionKey("grounds:lobby/start_dialogue"),
            mapOf(
                LocalId("dialogue") to StringArgument("grounds:lobby-guide"),
                LocalId("speaker") to StringArgument("guide"),
            ),
        )

    @Test
    fun `unused source definitions do not prevent compatible normalization`() {
        val key = AssetKey("grounds:unused")
        val source =
            AssetCatalog(
                navigatorAssets.id,
                navigatorAssets.version,
                navigatorAssets.resourcePackCompatibility,
                navigatorAssets.assets +
                    (key to AssetDefinition(key, AssetKind.PROP, emptySet(), null, emptyMap())),
            )
        val result =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                deriveNavigatorScene("2", target = targetCatalog(), sourceAssets = source),
            )
        assertEquals("2", result.scene.assetCatalog?.version)
    }

    @Test
    fun `invalid operator normalization target preserves valid authored content`() {
        val result =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                deriveNavigatorScene("2", targetFailure = true),
            )
        assertEquals("1", result.scene.assetCatalog?.version)
    }

    @Test
    fun `upload synchronizes an older compatible catalog without changing authored source`() {
        val target = targetCatalog()
        val result =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                deriveNavigatorScene("2", target = target),
            )
        assertEquals("2", result.scene.assetCatalog?.version)
        assertEquals("a".repeat(64), CanonicalJson.readManifest(result.manifest).sourceSha256)
        assertEquals(listOf("grounds:lobby/open_navigator"), result.scene.requiredActions)
    }

    @Test
    fun `incompatible catalog updates remain authored and can be blocked at live activation`() {
        val key = AssetKey("grounds:navigator")
        val original = navigatorAssets.assets.getValue(key)
        listOf(
                targetCatalog(assets = emptyMap()),
                targetCatalog(assets = mapOf(key to targetDefinition(kind = AssetKind.PROP))),
                targetCatalog(
                    assets =
                        mapOf(
                            key to
                                targetDefinition(bounds = LocalBounds(ORIGIN, Vec3(2.0, 2.0, 2.0)))
                        )
                ),
                targetCatalog(
                    assets = mapOf(key to targetDefinition(metadata = mapOf("model" to "changed")))
                ),
            )
            .forEach { target ->
                val result =
                    assertInstanceOf(
                        SceneDerivationOutcome.Valid::class.java,
                        deriveNavigatorScene("2", target = target),
                    )
                assertEquals("1", result.scene.assetCatalog?.version)
            }
    }

    @Test
    fun `source catalog validation still runs before synchronization`() {
        assertInstanceOf(
            SceneDerivationOutcome.Invalid::class.java,
            deriveNavigatorScene("1", target = targetCatalog()),
        )
    }

    @Test
    fun `NPC queues derive with the production revision three catalog and invalid modes are rejected`() {
        val catalog =
            gg.grounds.catalog
                .DefaultNamespaceCatalogResolver()
                .resolve(
                    "grounds",
                    gg.grounds.domain.CatalogReference("grounds:assets", "1"),
                    gg.grounds.domain.CatalogReference("grounds:actions", "3"),
                )
                .catalog
        val valid =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                deriveNavigatorScene(
                    "3",
                    ApplicationAction(
                        ActionKey("grounds:lobby/toggle_queue"),
                        mapOf(LocalId("mode") to StringArgument("keystone-2x1")),
                    ),
                    catalog = catalog,
                ),
            )
        assertEquals("3", valid.scene.actionCatalog?.version)
        assertEquals(listOf("grounds:lobby/toggle_queue"), valid.scene.requiredActions)
        assertInstanceOf(
            SceneDerivationOutcome.Invalid::class.java,
            deriveNavigatorScene(
                "3",
                ApplicationAction(
                    ActionKey("grounds:lobby/toggle_queue"),
                    mapOf(LocalId("mode") to StringArgument("queue leave")),
                ),
                catalog = catalog,
            ),
        )
        assertInstanceOf(
            SceneDerivationOutcome.Valid::class.java,
            deriveNavigatorScene(
                "3",
                ApplicationAction(ActionKey("grounds:lobby/open_duel_menu"), emptyMap()),
                catalog = catalog,
            ),
        )
    }

    @Test
    fun `propagates archive source io failures as system failures`() {
        val source =
            object : ByteArrayInputStream(ByteArray(0)) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    throw IOException("source unavailable")
            }

        assertThrows(IOException::class.java) {
            SceneDeriver(emptyCatalogResolver)
                .derive(source, "a".repeat(64), Files.createTempDirectory("derive"))
        }
    }

    @Test
    fun `identical no-scene sources produce identical bundles and NONE`() {
        val source = archive(mapOf("level.dat" to "world".encodeToByteArray()))
        val one =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                SceneDeriver(emptyCatalogResolver)
                    .derive(
                        ByteArrayInputStream(source),
                        "a".repeat(64),
                        Files.createTempDirectory("derive"),
                    ),
            )
        val two =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                SceneDeriver(emptyCatalogResolver)
                    .derive(
                        ByteArrayInputStream(source),
                        "a".repeat(64),
                        Files.createTempDirectory("derive"),
                    ),
            )
        assertEquals(DerivedScene(false, null, null, null, null, emptyList()), one.scene)
        assertArrayEquals(Files.readAllBytes(one.bundle.path), Files.readAllBytes(two.bundle.path))
        assertEquals(one.bundle.sha256, two.bundle.sha256)
        assertEquals(one.bundle.size, two.bundle.size)
        assertEquals(one.bundle.size, Files.size(one.bundle.path))
        assertEquals(one.bundle.sha256, digest(Files.readAllBytes(one.bundle.path)))
        assertArrayEquals(one.manifest, two.manifest)
    }

    @Test
    fun `malformed authored scene is INVALID and is never omitted`() {
        val result =
            SceneDeriver(emptyCatalogResolver)
                .derive(
                    ByteArrayInputStream(archive(mapOf("scene.json" to "{".encodeToByteArray()))),
                    "a".repeat(64),
                    Files.createTempDirectory("derive"),
                )
        val failure = assertInstanceOf(SceneDerivationOutcome.Invalid::class.java, result)
        assertEquals("CONTENT", failure.problems.single().scope.name)
    }

    @Test
    fun `catalog transfer escapes to the worker system boundary`() {
        val failure =
            assertThrows(CatalogTransferException::class.java) {
                SceneDeriver(
                        SceneCatalogResolver { throw CatalogTransferException("catalog offline") }
                    )
                    .derive(
                        ByteArrayInputStream(
                            archive(mapOf("scene.json" to validScene.encodeToByteArray()))
                        ),
                        "a".repeat(64),
                        Files.createTempDirectory("derive"),
                    )
            }

        assertEquals("catalog offline", failure.message)
    }

    @Test
    fun `catalog content exception becomes a structured nonretryable scene problem`() {
        val result =
            SceneDeriver(
                    SceneCatalogResolver {
                        throw CatalogContentException("catalog identity does not match")
                    }
                )
                .derive(
                    ByteArrayInputStream(
                        archive(mapOf("scene.json" to validScene.encodeToByteArray()))
                    ),
                    "a".repeat(64),
                    Files.createTempDirectory("derive"),
                )

        val invalid = assertInstanceOf(SceneDerivationOutcome.Invalid::class.java, result)
        assertEquals("CONTENT", invalid.problems.single().scope.name)
        assertEquals("SCENE", invalid.problems.single().code)
        assertEquals("scene.json", invalid.problems.single().path)
        assertEquals(
            "scene catalog could not be resolved: catalog identity does not match",
            invalid.problems.single().message,
        )
    }

    @Test
    fun `directory scene is INVALID and produces no bundle`() {
        val tar = ByteArrayOutputStream()
        TarArchiveOutputStream(tar).use { output ->
            output.putArchiveEntry(TarArchiveEntry("scene.json", TarArchiveEntry.LF_DIR))
            output.closeArchiveEntry()
        }
        val compressed =
            ByteArrayOutputStream()
                .also { output -> ZstdOutputStream(output).use { it.write(tar.toByteArray()) } }
                .toByteArray()
        val result =
            SceneDeriver(emptyCatalogResolver)
                .derive(
                    ByteArrayInputStream(compressed),
                    "a".repeat(64),
                    Files.createTempDirectory("derive"),
                )
        assertInstanceOf(SceneDerivationOutcome.Invalid::class.java, result)
    }

    @Test
    fun `scene-specific byte limit is a content failure`() {
        val result =
            SceneDeriver(emptyCatalogResolver, ArchiveLimits(maxSceneBytes = 1))
                .derive(
                    ByteArrayInputStream(archive(mapOf("scene.json" to "{}".encodeToByteArray()))),
                    "a".repeat(64),
                    Files.createTempDirectory("derive"),
                )

        val failure = assertInstanceOf(SceneDerivationOutcome.Invalid::class.java, result)
        assertEquals("SCENE", failure.problems.single().code)
    }

    @Test
    fun `valid scene is canonicalized into the root and manifest is embedded`() {
        val result =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                SceneDeriver(catalogResolver)
                    .derive(
                        ByteArrayInputStream(
                            archive(mapOf("scene.json" to validScene.encodeToByteArray()))
                        ),
                        "a".repeat(64),
                        Files.createTempDirectory("derive"),
                    ),
            )
        val root = Files.createTempDirectory("bundle")
        val files =
            SafeTarZstdReader().read(Files.newInputStream(result.bundle.path), root).associateBy {
                it.path
            }
        assertEquals(true, result.scene.present)
        assertEquals(
            result.manifest.toList(),
            Files.readAllBytes(files.getValue("grounds/derived-manifest.json").file).toList(),
        )
        assertEquals(true, Files.readAllBytes(files.getValue("scene.json").file).isNotEmpty())
    }

    @Test
    fun `canonical scene temp never collides with an authored logical filename`() {
        val result =
            assertInstanceOf(
                SceneDerivationOutcome.Valid::class.java,
                SceneDeriver(catalogResolver)
                    .derive(
                        ByteArrayInputStream(
                            archive(
                                mapOf(
                                    "scene.json" to validScene.encodeToByteArray(),
                                    "canonical-scene.json" to "authored".encodeToByteArray(),
                                )
                            )
                        ),
                        "a".repeat(64),
                        Files.createTempDirectory("derive"),
                    ),
            )
        val entries =
            SafeTarZstdReader()
                .read(Files.newInputStream(result.bundle.path), Files.createTempDirectory("bundle"))
                .associateBy { it.path }

        assertEquals(
            "authored",
            Files.readAllBytes(entries.getValue("canonical-scene.json").file).decodeToString(),
        )
        assertEquals(true, Files.readAllBytes(entries.getValue("scene.json").file).isNotEmpty())
    }

    @Test
    fun `revision two navigator scene is valid and retains its exact catalog reference`() {
        val result = deriveNavigatorScene("2")

        val valid = assertInstanceOf(SceneDerivationOutcome.Valid::class.java, result)
        assertEquals("grounds:actions", valid.scene.actionCatalog?.id)
        assertEquals("2", valid.scene.actionCatalog?.version)
        assertEquals(listOf("grounds:lobby/open_navigator"), valid.scene.requiredActions)
    }

    @Test
    fun `revision one empty action catalog scene remains valid`() {
        val result = deriveNavigatorScene("1", includeNavigator = false)

        val valid = assertInstanceOf(SceneDerivationOutcome.Valid::class.java, result)
        assertEquals("1", valid.scene.actionCatalog?.version)
        assertEquals(emptyList<String>(), valid.scene.requiredActions)
    }

    @Test
    fun `authored collision survives production derivation and canonical bundling`() {
        assertCollisionSurvivesDerivation("bounceStrength", 12.5)
        assertCollisionSurvivesDerivation("bounceDistance", 0.5)
    }

    private fun assertCollisionSurvivesDerivation(field: String, value: Double) {
        val authored =
            """{
              "schemaVersion":1,"id":"grounds:collision",
              "metadata":{"name":"Collision","description":null,"tags":[]},
              "catalogs":{"assets":{"id":"grounds:assets","version":"1"},
                          "actions":{"id":"grounds:actions","version":"2"}},
              "groups":[],"elements":[{"type":"npc","id":"navigator","group":null,
                "transform":{"position":{"x":0,"y":0,"z":0},
                             "rotation":{"yaw":0,"pitch":0,"roll":0},
                             "scale":{"x":1,"y":1,"z":1}},
                "visible":true,"activation":"AUTOMATIC","body":"grounds:navigator",
                "label":null,"labelOffset":{"x":0,"y":0,"z":0},"look":{"type":"fixed"},
                "initialAnimation":null,"proximity":null,"bindings":[],
                "interactionBounds":{"center":{"x":0,"y":0.9,"z":0},
                                     "size":{"x":0.6,"y":1.8,"z":0.6}},
                "collision":{"mode":"bounce","$field":$value}}]
            }"""
        val outcome =
            SceneDeriver(
                    SceneCatalogResolver {
                        ResolvedSceneCatalogs(navigatorAssets, navigatorActions("2"))
                    }
                )
                .derive(
                    ByteArrayInputStream(
                        archive(mapOf("scene.json" to authored.encodeToByteArray()))
                    ),
                    "a".repeat(64),
                    Files.createTempDirectory("derive"),
                )
        val result =
            assertInstanceOf(SceneDerivationOutcome.Valid::class.java, outcome, outcome.toString())
        val entries =
            SafeTarZstdReader()
                .read(Files.newInputStream(result.bundle.path), Files.createTempDirectory("bundle"))
                .associateBy { it.path }
        val canonical = Files.readAllBytes(entries.getValue("scene.json").file)
        assertEquals(true, canonical.decodeToString().contains("\"mode\": \"bounce\""))
        assertEquals(true, canonical.decodeToString().contains("\"$field\": $value"))
        assertEquals(digest(canonical), result.scene.sha256)
    }

    @Test
    fun `wrong navigator key and nonempty navigator arguments are scene invalid`() {
        listOf(
                ApplicationAction(ActionKey("grounds:lobby/wrong"), emptyMap()),
                ApplicationAction(
                    ActionKey("grounds:lobby/open_navigator"),
                    mapOf(LocalId("unexpected") to StringArgument("value")),
                ),
            )
            .zip(listOf("UNKNOWN_ACTION", "INVALID_ACTION_ARGUMENT"))
            .forEach { (action, code) ->
                val invalid =
                    assertInstanceOf(
                        SceneDerivationOutcome.Invalid::class.java,
                        deriveNavigatorScene("2", action),
                    )
                assertEquals("CONTENT", invalid.problems.single().scope.name)
                assertEquals(code, invalid.problems.single().code)
            }
    }

    private fun archive(files: Map<String, ByteArray>): ByteArray {
        val tar = ByteArrayOutputStream()
        TarArchiveOutputStream(tar).use { output ->
            files.forEach { (name, bytes) ->
                output.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
                output.write(bytes)
                output.closeArchiveEntry()
            }
        }
        return ByteArrayOutputStream()
            .also { compressed -> ZstdOutputStream(compressed).use { it.write(tar.toByteArray()) } }
            .toByteArray()
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun deriveNavigatorScene(
        revision: String,
        action: ApplicationAction =
            ApplicationAction(ActionKey("grounds:lobby/open_navigator"), emptyMap()),
        includeNavigator: Boolean = true,
        catalog: ActionCatalog = navigatorActions(revision),
        target: AssetCatalog? = null,
        sourceAssets: AssetCatalog = navigatorAssets,
        targetFailure: Boolean = false,
    ): SceneDerivationOutcome {
        val document =
            SceneDocument(
                1,
                SceneId("grounds:lobby"),
                SceneMetadata("Lobby", null, emptySet()),
                SceneCatalogReferences(
                    CatalogReference(CatalogId("grounds:assets"), "1"),
                    CatalogReference(CatalogId("grounds:actions"), revision),
                ),
                emptyList(),
                if (includeNavigator)
                    listOf(
                        Npc(
                            LocalId("navigator"),
                            null,
                            Transform(ORIGIN, ZERO_ROTATION, Vec3(1.0, 1.0, 1.0)),
                            body = AssetKey("grounds:navigator"),
                            label = null,
                            labelOffset = ORIGIN,
                            look = LookBehavior.Fixed,
                            initialAnimation = null,
                            interactionBounds = LocalBounds(ORIGIN, Vec3(1.0, 1.0, 1.0)),
                            proximity = null,
                            bindings =
                                listOf(
                                    TriggerBinding(
                                        SceneTrigger.RIGHT_CLICK,
                                        emptyList(),
                                        0,
                                        0,
                                        listOf(action),
                                    )
                                ),
                        )
                    )
                else emptyList(),
            )
        val bytes =
            assertInstanceOf(SceneEncodeResult.Success::class.java, SceneJson.encode(document))
                .bytes
        return SceneDeriver(
                SceneCatalogResolver { ResolvedSceneCatalogs(sourceAssets, catalog) },
                normalizationAssets =
                    if (targetFailure) {
                        { throw CatalogContentException("operator target missing") }
                    } else target?.let { { it } },
            )
            .derive(
                ByteArrayInputStream(archive(mapOf("scene.json" to bytes))),
                "a".repeat(64),
                Files.createTempDirectory("derive"),
            )
    }

    private fun targetDefinition(
        kind: AssetKind = AssetKind.NPC_BODY,
        bounds: LocalBounds? = null,
        metadata: Map<String, String> = emptyMap(),
    ) = AssetDefinition(AssetKey("grounds:navigator"), kind, emptySet(), bounds, metadata)

    private fun targetCatalog(assets: Map<AssetKey, AssetDefinition> = navigatorAssets.assets) =
        AssetCatalog(navigatorAssets.id, "2", navigatorAssets.resourcePackCompatibility, assets)

    private val navigatorAssets =
        AssetCatalog(
            CatalogId("grounds:assets"),
            "1",
            CatalogVersionRange(CatalogId("grounds:assets"), "1", "1"),
            mapOf(
                AssetKey("grounds:navigator") to
                    AssetDefinition(
                        AssetKey("grounds:navigator"),
                        AssetKind.NPC_BODY,
                        emptySet(),
                        null,
                        emptyMap(),
                    )
            ),
        )

    private fun navigatorActions(revision: String) =
        ActionCatalog(
            CatalogId("grounds:actions"),
            revision,
            if (revision == "2")
                mapOf(
                    ActionKey("grounds:lobby/open_navigator") to
                        ActionDefinition(
                            ActionKey("grounds:lobby/open_navigator"),
                            "Open navigator",
                            "",
                            emptyMap(),
                        )
                )
            else emptyMap(),
        )

    private val emptyCatalogResolver = SceneCatalogResolver {
        error("scene catalog should not resolve")
    }
    private val catalogResolver = SceneCatalogResolver {
        ResolvedSceneCatalogs(
            AssetCatalog(
                CatalogId("test:assets"),
                "1",
                CatalogVersionRange(CatalogId("test:assets"), "1", "1"),
                emptyMap(),
            ),
            ActionCatalog(CatalogId("test:actions"), "1", emptyMap()),
        )
    }
    private val validScene =
        """{"schemaVersion":1,"id":"test:scene","metadata":{"name":"Scene","description":null,"tags":[]},"catalogs":{"assets":{"id":"test:assets","version":"1"},"actions":{"id":"test:actions","version":"1"}},"groups":[],"elements":[]}"""
}
