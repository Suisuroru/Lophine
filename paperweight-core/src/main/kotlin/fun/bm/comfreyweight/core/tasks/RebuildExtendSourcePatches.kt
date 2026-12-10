package `fun`.bm.comfreyweight.core.tasks

import io.papermc.paperweight.tasks.BaseTask
import io.papermc.paperweight.util.*
import io.papermc.paperweight.util.constants.*
import `fun`.bm.comfreyweight.core.config.ImportConfig
import java.nio.file.Files
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.work.DisableCachingByDefault
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Feature-patch style rebuild for imported extension repositories.
 *
 * [ImportExtendRepos] commits each tracked patchDir .patch file as its own commit on top of a
 * `cw-source-base` marker (git am for format-patch commits, apply+commit fallback for legacy diffs).
 * This task regenerates those patches from the commit history with `git format-patch`, exactly like
 * the Minecraft feature patches are rebuilt by RebuildGitPatches, so the patch files stay the durable
 * representation of the in-tree edits.
 *
 * Edit flow: importExtendRepos -> edit the generated tree commits (amend / rebase keeping cw-source-base)
 *   -> rebuildExtendSourcePatches -> review and commit the refreshed .patch files.
 */
@DisableCachingByDefault(because = "Reads imported repo git history and rewrites tracked patch files")
abstract class RebuildExtendSourcePatches : BaseTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    @get:Optional
    abstract val importConfig: RegularFileProperty

    /** Repository root the imported code trees live under (defaults to the root project dir). */
    @get:Internal
    abstract val importRootDir: DirectoryProperty

    /** Optional comma-separated repo names to rebuild; empty = all configured [imports]. */
    @get:Input
    @get:Optional
    abstract val repoFilter: Property<String>

    override fun init() {
        super.init()
        importRootDir.convention(layout.projectDirectory.dir(".."))
        repoFilter.convention("")
    }

    @TaskAction
    fun run() {
        Git.checkForGit()
        val file = importConfig.pathOrNull ?: run {
            logger.lifecycle("No comfreyweight.conf; skipping extend patch rebuild")
            return
        }
        val cfg = ImportConfig.parse(file)
        val repos = cfg.resolvedRepos()
        if (repos.isEmpty()) {
            logger.lifecycle("No [imports]/[repos] configured; nothing to rebuild")
            return
        }
        val projectRoot = importRootDir.get().asFile.toPath()
        val importBase = projectRoot.resolve(cfg.importDir.trimStart('/'))
        val wanted = repoFilter.get().orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val selected = if (wanted.isEmpty()) repos else repos.filter { it.name.lowercase() in wanted }
        for (repo in selected) {
            val patchDirName = repo.patchDir
            if (patchDirName.isNullOrBlank()) {
                logger.lifecycle("  ${repo.name}: no patchDir configured; skipping rebuild")
                continue
            }
            val target = importBase.resolve(repo.path)
            if (!Files.isDirectory(target.resolve(".git"))) {
                logger.warn("  ${repo.name}: imported git tree not found at $target (run importExtendRepos first)")
                continue
            }
            val git = Git(target)
            if (git("rev-parse", "--verify", "--quiet", "cw-source-base").runSilently(silenceErr = true) != 0) {
                logger.warn("  ${repo.name}: no cw-source-base marker; run importExtendRepos (feature-patch) first")
                continue
            }
            val patchDir = layout.projectDirectory.dir(patchDirName).asFile.toPath()
            Files.createDirectories(patchDir)
            Files.list(patchDir).use { stream ->
                stream.filter { it.toString().endsWith(".patch") }.forEach { Files.deleteIfExists(it) }
            }
            try {
                git(
                    "format-patch",
                    "--diff-algorithm=myers", "--zero-commit", "--full-index", "--no-signature", "--no-stat", "-N",
                    "-o", patchDir.toAbsolutePath().toString(),
                    "cw-source-base",
                ).executeSilently(silenceErr = true)
            } catch (e: Throwable) {
                logger.warn("  ${repo.name}: format-patch failed: " + (e.message ?: e.javaClass.simpleName))
                continue
            }
            val saved = Files.list(patchDir).use { stream -> stream.filter { it.toString().endsWith(".patch") }.count() }
            logger.lifecycle("  Rebuilt $saved source patch(es) for ${repo.name} -> $patchDirName")
        }
    }
}
