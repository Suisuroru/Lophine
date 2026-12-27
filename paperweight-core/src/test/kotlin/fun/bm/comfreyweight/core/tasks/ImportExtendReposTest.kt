package `fun`.bm.comfreyweight.core.tasks

import io.papermc.paperweight.tasks.TaskTest
import io.papermc.paperweight.util.Git
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.gradle.kotlin.dsl.register
import org.junit.jupiter.api.io.TempDir

class ImportExtendReposTest : TaskTest() {

    @Test
    fun `clones repos then redirects and stamps the imported sources`(@TempDir tempDir: Path) {
        // The import base is resolved against the project dir, so the run stays inside the sandbox.
        val project = setupProject(tempDir)

        // Build a local "remote" repository from the fixture sources, which reference an old name.
        val remote = setupDir(tempDir, testInput, "remote")
        setupGitRepo(remote.toFile(), "main")

        // The conf fixture points at that repo through the {{remote}} placeholder.
        val conf = tempDir.resolve("comfreyweight.conf")
        val template = testInput.resolve("comfreyweight.conf").readText()
        conf.writeText(template.replace("{{remote}}", remote.toString()))

        val task = project.tasks.register("importExtendRepos", ImportExtendRepos::class).get()
        task.importConfig.set(conf.toFile())
        task.run()

        // reposDir is the resolved [settings] importDir the task reports back for downstream tasks.
        val base = task.reposDir.get().asFile.toPath()

        // Only the configured [sources] root is imported, and it keeps its repo-relative layout,
        // landing under <importDir>/<repo path>.
        val imported = base.resolve("carpet/src/main/java/carpet/Mod.java")
        assertTrue(imported.isRegularFile(), "imported source exists at $imported")
        val text = imported.readText()
        assertTrue(text.contains("net.minecraft.newName.get()"), "redirect applied:\n$text")
        assertTrue(text.contains("""@ExtendModule(module = "carpetmod", part = "carpet")"""), "stamped:\n$text")
        assertTrue(text.contains("import fun.bm.morninggloryclip.annotation.ExtendModule;"), "import added:\n$text")

        // Three-stage import: stage 1 versions the WHOLE upstream branch tree, so the repo's build
        // files / docs are tracked too (they are not compiled, but they are part of the branch).
        assertTrue(base.resolve("carpet/build.gradle").isRegularFile(), "upstream build files are tracked")
        assertTrue(base.resolve("carpet/README.md").isRegularFile(), "upstream docs are tracked")

        // The two stage boundaries must both exist: cw-upstream-base (pristine tree) and
        // cw-source-base (the weightChanges commit the feature patches diff against).
        val repoGit = Git(base.resolve("carpet"))
        assertTrue(repoGit("rev-parse", "--verify", "cw-upstream-base").runSilently().let { true }, "upstream tag exists")
        assertTrue(repoGit("rev-parse", "--verify", "cw-source-base").runSilently().let { true }, "source tag exists")
        // weightChanges sits exactly one commit above the pristine upstream tree.
        assertEquals(
            "1",
            repoGit("rev-list", "--count", "cw-upstream-base..cw-source-base").getText().trim(),
            "weightChanges is a single commit on top of the upstream tree",
        )

        // The processed tree is the committed base, so it holds no uncommitted diff that would
        // leak into generated carpet patches.
        assertEquals("", repoGit("status", "--porcelain").getText().trim())
    }

    companion object {
        private val testResource: Path = Path.of("src/test/resources/import_extend_repos")
        private val testInput: Path = testResource.resolve("input")
    }
}
