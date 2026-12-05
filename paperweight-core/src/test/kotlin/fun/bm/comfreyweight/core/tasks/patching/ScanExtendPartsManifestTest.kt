package `fun`.bm.comfreyweight.core.tasks.patching

import io.papermc.paperweight.ProjectFiles
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.test.Test
import kotlin.test.assertEquals
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir

class ScanExtendPartsManifestTest {

    @Test
    fun `missing optional patch directory produces empty manifest and tracks later patches`(@TempDir tempDir: Path) {
        val project = ProjectFiles(tempDir)
        project.settingsGradle.writeText("rootProject.name = 'scan-test'\n")
        project.buildGradle.writeText(
            """
            plugins { id 'fun.bm.comfreyweight.core' apply false }
            tasks.register('scan', fun.bm.comfreyweight.core.tasks.patching.ScanExtendPartsManifest) {
                extendPatchDir.set(layout.projectDirectory.dir('missing-patches'))
                outputManifest.set(layout.projectDirectory.file('manifest.json'))
            }
            tasks.register('scanUnset', fun.bm.comfreyweight.core.tasks.patching.ScanExtendPartsManifest) {
                outputManifest.set(layout.projectDirectory.file('unset.json'))
            }
            """.trimIndent()
        )
        val runner = project.gradleRunner()
            // Gradle's native libraries remain loaded on Windows after the build completes.
            // Keep its user home outside the JUnit directory that must be deleted immediately.
            .withTestKitDir(Path.of("build/test-kit").toAbsolutePath().toFile())
            .withArguments("scan", "scanUnset", "--max-workers=1", "--stacktrace")
        val empty = runner.build()
        assertEquals(TaskOutcome.SUCCESS, empty.task(":scan")?.outcome)
        assertEquals("{}", tempDir.resolve("manifest.json").readText())
        assertEquals("{}", tempDir.resolve("unset.json").readText())

        tempDir.resolve("missing-patches/carpet.patch").createParentDirectories().writeText(
            "+++ b/net/minecraft/Test.java\n+@ExtendModule(part = \"carpet\")\n"
        )
        val changed = runner.build()
        assertEquals(TaskOutcome.SUCCESS, changed.task(":scan")?.outcome)
        assertEquals("""{"net/minecraft/Test.java":"carpet"}""", tempDir.resolve("manifest.json").readText().replace(Regex("\\s"), ""))
    }
}
