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

    @Test
    fun `reuses an existing imported tree so human commits survive the next import`(@TempDir tempDir: Path) {
        // The imported tree is the editable commit history: a commit made there must not be thrown
        // away by the next import, otherwise the .patch files could never be edited through git.
        val project = setupProject(tempDir)
        val remote = setupDir(tempDir, testInput, "remote")
        setupGitRepo(remote.toFile(), "main")
        val conf = tempDir.resolve("comfreyweight.conf")
        conf.writeText(testInput.resolve("comfreyweight.conf").readText().replace("{{remote}}", remote.toString()))

        val task = project.tasks.register("importExtendRepos", ImportExtendRepos::class).get()
        task.importConfig.set(conf.toFile())
        task.run()

        val base = task.reposDir.get().asFile.toPath()
        val repoGit = Git(base.resolve("carpet"))
        val imported = base.resolve("carpet/src/main/java/carpet/Mod.java")
        imported.writeText(imported.readText() + "// human edit\n")
        repoGit("add", "-A").executeSilently()
        repoGit("commit", "-m", "human edit", "--no-verify").executeSilently()
        val humanCommit = repoGit("rev-parse", "HEAD").getText().trim()

        // A second import must reuse the tree in place instead of re-deriving it.
        task.run()

        assertEquals(humanCommit, repoGit("rev-parse", "HEAD").getText().trim(), "human commit survived the re-import")
        assertTrue(imported.readText().contains("// human edit"), "human edit is still in the working tree")
        // The export base did not move either, so `format-patch cw-source-base` still sees the human commit.
        assertEquals(
            "1",
            repoGit("rev-list", "--count", "cw-source-base..HEAD").getText().trim(),
            "human commit stays above cw-source-base",
        )
    }

    @Test
    fun `forceReimport re-derives the tree and drops human commits`(@TempDir tempDir: Path) {
        // The opt-in escape hatch: re-deriving is required when the upstream ref or the weight rules
        // change, and it is destructive by design, which is why it must stay opt-in.
        val project = setupProject(tempDir)
        val remote = setupDir(tempDir, testInput, "remote")
        setupGitRepo(remote.toFile(), "main")
        val conf = tempDir.resolve("comfreyweight.conf")
        conf.writeText(testInput.resolve("comfreyweight.conf").readText().replace("{{remote}}", remote.toString()))

        val task = project.tasks.register("importExtendRepos", ImportExtendRepos::class).get()
        task.importConfig.set(conf.toFile())
        task.run()

        val base = task.reposDir.get().asFile.toPath()
        val repoGit = Git(base.resolve("carpet"))
        val imported = base.resolve("carpet/src/main/java/carpet/Mod.java")
        imported.writeText(imported.readText() + "// human edit\n")
        repoGit("add", "-A").executeSilently()
        repoGit("commit", "-m", "human edit", "--no-verify").executeSilently()

        task.forceReimport.set(true)
        task.run()

        assertEquals("1", repoGit("rev-list", "--count", "cw-upstream-base..cw-source-base").getText().trim())
        assertTrue(!imported.readText().contains("// human edit"), "force re-import discarded the human commit")
    }

    companion object {
        private val testResource: Path = Path.of("src/test/resources/import_extend_repos")
        private val testInput: Path = testResource.resolve("input")
    }
}
