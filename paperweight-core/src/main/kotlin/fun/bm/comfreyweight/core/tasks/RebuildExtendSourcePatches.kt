package `fun`.bm.comfreyweight.core.tasks

import io.papermc.paperweight.tasks.BaseTask
import io.papermc.paperweight.util.*
import io.papermc.paperweight.util.constants.*
import `fun`.bm.comfreyweight.core.config.ImportConfig
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
 * Edit flow (the imported commit tree is the source of truth, so the .patch files are never edited by hand):
 *   1. importExtendRepos - creates `<importDir>/<path>` with the `cw-upstream-base` / `cw-source-base` tags;
 *   2. edit the commit tree there - `git commit --amend`, `git rebase -i cw-source-base`, or plain new commits;
 *   3. rebuildExtendSourcePatches - exports those commits back into patchDir, one .patch per commit.
 * This task deliberately does NOT depend on importExtendRepos: importing would rebuild the tree and discard
 * the commits made in step 2. When both tasks are requested together, ordering is kept via mustRunAfter.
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
            // Export into a staging directory first: format-patch writes one file per commit, and only
            // after it succeeded are the tracked .patch files replaced. A failed export therefore leaves
            // the existing patches intact instead of wiping patchDir.
            val staging = Files.createTempDirectory("cw-format-patch-")
            try {
                // --filename-max-length keeps the whole commit subject in the exported file name: the
                // default truncates at 64 characters, which would rename the tracked .patch files on
                // every rebuild and make the export non-round-trippable.
                git(
                    "format-patch",
                    "--diff-algorithm=myers", "--zero-commit", "--full-index", "--no-signature", "--no-stat", "-N",
                    "--filename-max-length=255",
                    "-o", staging.toAbsolutePath().toString(),
                    "cw-source-base",
                ).executeSilently(silenceErr = true)
                val generated = Files.list(staging).use { stream ->
                    stream.filter { it.toString().endsWith(".patch") }.sorted().toList()
                }
                if (generated.isEmpty()) {
                    logger.warn("  ${repo.name}: no commits above cw-source-base; patchDir left untouched" +
                        " (commit your edits inside the imported repo first)")
                    continue
                }
                Files.createDirectories(patchDir)
                // patchDir mirrors the commit history: a .patch whose commit no longer exists is dropped.
                val generatedNames = generated.map { it.fileName.toString() }.toSet()
                Files.list(patchDir).use { stream ->
                    stream.filter { it.toString().endsWith(".patch") && it.fileName.toString() !in generatedNames }
                        .forEach { Files.deleteIfExists(it) }
                }
                var changed = 0
                for (patch in generated) {
                    val destination = patchDir.resolve(patch.fileName)
                    // Keep the tracked file byte-for-byte when its diff is unchanged. A rebuild must be a
                    // no-op for commits a human did not touch, otherwise the mail header timestamp alone
                    // would rewrite every patch file on every export.
                    if (Files.isRegularFile(destination) &&
                        patchBodyForCompare(String(Files.readAllBytes(destination), Charsets.ISO_8859_1)) ==
                        patchBodyForCompare(String(Files.readAllBytes(patch), Charsets.ISO_8859_1))
                    ) {
                        continue
                    }
                    Files.copy(patch, destination, StandardCopyOption.REPLACE_EXISTING)
                    changed++
                }
                logger.lifecycle("  Rebuilt ${generated.size} source patch(es) for ${repo.name} -> $patchDirName" +
                    " (" + changed + " updated, " + (generated.size - changed) + " unchanged)")
            } catch (e: Throwable) {
                logger.warn("  ${repo.name}: format-patch failed: " + (e.message ?: e.javaClass.simpleName))
            } finally {
                staging.toFile().deleteRecursively()
            }
        }
    }
}

/**
 * Body of a format-patch file: everything after the mail header block. The header carries a
 * regeneration timestamp and the From: identity, so only the body is comparable between two exports.
 */
private fun patchBody(text: String): String {
    val separator = text.indexOf("\n\n")
    return if (separator < 0) text else text.substring(separator + 2)
}

/**
 * [patchBody] with the `index` lines dropped: they only encode blob ids, which differ between an
 * abbreviated and a `--full-index` export even when the diff itself is identical.
 */
private fun patchBodyForCompare(text: String): String =
    patchBody(text).lineSequence().filterNot { it.startsWith("index ") }.joinToString("\n")