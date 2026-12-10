package `fun`.bm.comfreyweight.core.tasks

import io.papermc.paperweight.tasks.BaseTask
import io.papermc.paperweight.util.*
import io.papermc.paperweight.util.constants.*
import `fun`.bm.comfreyweight.core.config.ImportConfig
import `fun`.bm.comfreyweight.core.tasks.patching.stampExtendModuleAnnotation
import io.papermc.paperweight.core.tasks.applyRedirect
import io.papermc.paperweight.core.tasks.buildRedirectRules
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.StandardCopyOption
import kotlin.io.path.*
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
 * Imports each configured extension repository's CODE into the tracked working tree under
 * `<importDir>/<path>`, in `[imports]` order:
 *  1. clone/reset the full repo into a build-cache staging area (to read the pinned ref);
 *  2. copy ONLY the configured `[sources]` roots, merged together, into the tracked target (drops
 *     build files / docs / gradle wrapper / etc.);
 *  3. init the target as a git repo and commit the merged pristine code as the base;
 *  4. apply that repo's `[redirect]`, drop its `[blacklist]` files, and stamp `@ExtendModule`.
 *
 * Merging lets a module span multiple source roots (e.g. src/main/java + src/client/java, or a
 * multi-project library layout) into one package tree.
 */
@DisableCachingByDefault(because = "Clones git repositories and rewrites their sources")
abstract class ImportExtendRepos : BaseTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    @get:Optional
    abstract val importConfig: RegularFileProperty

    /** Tracked base directory holding the imported code trees; default <root>/carpet. */
    @get:Internal
    abstract val reposDir: DirectoryProperty

    /** Repository root the imported code trees live under (config-cache safe; defaults to the root project dir). */
    @get:Internal
    abstract val importRootDir: DirectoryProperty

    @get:Input
    abstract val annotationImport: Property<String>
    /** Optional comma-separated repo names to refresh; empty = refresh all configured [imports]. */
    @get:Input
    @get:Optional
    abstract val repoFilter: Property<String>

    /** Maintainer identity stamped on the per-patch extension commits (and thus format-patch From:). */
    @get:Input
    abstract val authorName: Property<String>

    @get:Input
    abstract val authorEmail: Property<String>

    override fun init() {
        super.init()
        importRootDir.convention(layout.projectDirectory.dir(".."))
        reposDir.convention(layout.projectDirectory.dir("../carpet"))
        annotationImport.convention("fun.bm.morninggloryclip.annotation.ExtendModule")
        repoFilter.convention("")
        authorName.convention("Helvetica Volubi")
        authorEmail.convention("suisuroru@blue-millennium.fun")
    }

    @TaskAction
    fun run() {
        Git.checkForGit()
        val file = importConfig.pathOrNull ?: run {
            logger.lifecycle("No comfreyweight.conf; skipping import repos")
            return
        }
        val cfg = ImportConfig.parse(file)
        val repos = cfg.resolvedRepos()
        if (repos.isEmpty()) {
            logger.lifecycle("No [imports]/[repos] configured; nothing to import")
            return
        }
        val projectRoot = importRootDir.get().asFile.toPath()
        val importBase = projectRoot.resolve(cfg.importDir.trimStart('/'))
        reposDir.set(importBase.toFile())
        importBase.createDirectories()

        val wanted = repoFilter.get().orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val selected = if (wanted.isEmpty()) repos else repos.filter { it.name.lowercase() in wanted }
        if (wanted.isNotEmpty() && selected.isEmpty()) {
            logger.lifecycle("importRepo=" + repoFilter.get() + " matched none of " + repos.joinToString { it.name })
            return
        }
        for (repo in selected) {
            val ref = repo.ref
            if (ref == null) {
                logger.warn("Skipping ${repo.name}: no ref configured")
                continue
            }
            val staging = stagingDir(repo.name)
            staging.deleteRecursive()
            staging.createDirectories()
            Git(staging)("init", "--quiet").executeSilently(silenceErr = true)
            Git(staging)("remote", "add", "origin", repo.url).executeSilently(silenceErr = true)
            Git(staging)("fetch", "--depth", "1", "origin", ref).executeSilently(silenceErr = true)
            Git(staging)("checkout", "-f", "FETCH_HEAD").executeSilently(silenceErr = true)

            val target = importBase.resolve(repo.path)
            target.deleteIfPresent()
            target.createDirectories()
            var copied = 0
            for (src in repo.sources) {
                val root = staging.resolve(src)
                if (!root.exists()) {
                    logger.warn("${repo.name}: source root not found: $src")
                    continue
                }
                root.walk().filter { it.isRegularFile() }.forEach { f ->
                    // Preserve the repo-relative layout (keep src/main/java/...) so multiple roots merge without collisions.
                    val rel = staging.relativize(f)
                    val dst = target.resolve(rel)
                    dst.parent.createDirectories()
                    Files.copy(f, dst, StandardCopyOption.REPLACE_EXISTING)
                    copied++
                }
            }
            // Start a git repo for the tracked target.
            Git(target)("init", "--quiet").executeSilently(silenceErr = true)
            Git(target)("config", "user.email", authorEmail.get()).runSilently(silenceErr = true)
            Git(target)("config", "user.name", authorName.get()).runSilently(silenceErr = true)

            val rules = buildRedirectRules(repo.redirect)
            val blacklistMatchers = repo.blacklist.mapNotNull { glob ->
                try {
                    FileSystems.getDefault().getPathMatcher("glob:" + glob)
                } catch (e: Throwable) {
                    logger.warn("Invalid [blacklist] glob '" + glob + "' for " + repo.name + ": " + e.message)
                    null
                }
            }
            var rewritten = 0
            var stamped = 0
            var blacklisted = 0
            target.walk().filter { it.isRegularFile() && it.name.endsWith(".java") }.toList().forEach { source ->
                if (blacklistMatchers.isNotEmpty() && isBlacklisted(source, target, blacklistMatchers)) {
                    source.deleteIfExists()
                    blacklisted++
                } else {
                    if (!rules.isEmpty) {
                        val original = source.readText()
                        val redirected = applyRedirect(original, rules)
                        if (redirected != original) { source.writeText(redirected); rewritten++ }
                    }
                    if (stampExtendModuleAnnotation(source, repo.module, repo.part, annotationImport.get())) stamped++
                }
            }
            // Commit the PROCESSED base: redirect + blacklist + @ExtendModule are part of the tracked source,
            // so they are not an uncommitted diff that would leak into generated carpet patches.
            Git(target)("add", "-A").executeSilently(silenceErr = true)
            Git(target)("commit", "-m", "Import " + repo.name + "@" + ref + " (merged sources + redirect + @ExtendModule)", "--no-verify").runSilently(silenceErr = true)
            // Feature-patch style: mark the pristine processed base so rebuildExtendSourcePatches can
            // `git format-patch cw-source-base..HEAD` (one .patch per commit) and future applies run from here.
            Git(target)("tag", "-f", "cw-source-base").runSilently(silenceErr = true)
            // N4b-3: apply tracked source patches (fabric-strip etc.) on top of the base commit so in-tree
            // edits are durable across the destructive re-import. Patch paths are relative to this repo target.
            val patchDirName = repo.patchDir
            if (!patchDirName.isNullOrBlank()) {
                val pdir = layout.projectDirectory.dir(patchDirName).asFile.toPath()
                if (Files.isDirectory(pdir)) {
                    val patchFiles = Files.list(pdir).use { stream ->
                        stream.filter { it.toString().endsWith(".patch") }.sorted().toList()
                    }
                    var applied = 0
                    for (patch in patchFiles) {
                        // Normalize CRLF -> LF so a Windows core.autocrlf checkout of the .patch files cannot
                        // break patch application against the LF imported tree. ISO-8859-1 keeps bytes unchanged.
                        val normalized = String(Files.readAllBytes(patch), Charsets.ISO_8859_1)
                            .replace("\r\n", "\n").toByteArray(Charsets.ISO_8859_1)
                        val tmp = Files.createTempFile("cw-sourcepatch-", ".patch")
                        val abs = tmp.toAbsolutePath().toString()
                        try {
                            Files.write(tmp, normalized)
                            // git apply reads the diff body of both plain-diff and format-patch (mbox) files and
                            // ignores the mail headers, so the commit author is deterministic (configured maintainer
                            // identity) rather than inherited from an old From: line. One commit per patch keeps the
                            // feature-patch history that rebuildExtendSourcePatches exports back via format-patch.
                            Git(target)("apply", "--whitespace=fix", abs).executeSilently(silenceErr = true)
                            Git(target)("add", "-A").executeSilently(silenceErr = true)
                            val subject = patch.fileName.toString().removeSuffix(".patch").replaceFirst(Regex("^\\d+-"), "")
                            Git(target)("commit", "--author=" + authorName.get() + " <" + authorEmail.get() + ">", "-m", subject, "--no-verify", "--allow-empty").runSilently(silenceErr = true)
                            applied++
                        } catch (e: Throwable) {
                            Git(target)("am", "--quit").runSilently(silenceErr = true)
                            Git(target)("checkout", "--", ".").runSilently(silenceErr = true)
                            Git(target)("clean", "-ffd").runSilently(silenceErr = true)
                            logger.warn("  source patch '" + patch.fileName + "' failed to apply on " + repo.name + ": " + e.message)
                        } finally {
                            Files.deleteIfExists(tmp)
                        }
                    }
                    logger.lifecycle("  source-patches " + patchDirName + ": applied " + applied + "/" + patchFiles.size)
                } else {
                    logger.warn("  patchDir '" + patchDirName + "' configured but not found at " + pdir)
                }
            }
            logger.lifecycle("Imported [imports] " + repo.name + "@" + ref + " -> " + projectRoot.relativize(target) +
                " (module=" + repo.module + ", part=" + repo.part + ", sources=" + repo.sources.joinToString("+") + "): " +
                copied + " files, " + rewritten + " redirected, " + stamped + " stamped, " + blacklisted + " blacklisted")
        }
    }

    private fun stagingDir(name: String): Path =
        layout.buildDirectory.dir("comfreyweight/extend-staging/" + name).get().asFile.toPath().also { it.createDirectories() }

    private fun Path.deleteIfPresent() {
        if (exists()) deleteRecursive()
    }
}

private val IMPORT_SOURCE_ROOTS = listOf("/src/main/java/", "/src/client/java/", "/src/common/java/")

/** True when [file] matches a blacklist glob, tested against its source-root-relative and repo-relative paths. */
private fun isBlacklisted(file: Path, repoRoot: Path, matchers: List<PathMatcher>): Boolean {
    for (candidate in blacklistCandidatePaths(file, repoRoot)) {
        if (matchers.any { it.matches(candidate) }) return true
    }
    return false
}

private fun blacklistCandidatePaths(file: Path, repoRoot: Path): List<Path> {
    val normalized = file.toAbsolutePath().toString().replace(java.io.File.separatorChar, '/')
    val result = ArrayList<Path>(IMPORT_SOURCE_ROOTS.size + 1)
    for (marker in IMPORT_SOURCE_ROOTS) {
        val idx = normalized.indexOf(marker)
        if (idx >= 0) {
            val tail = normalized.substring(idx + marker.length).trimStart('/')
            if (tail.isNotEmpty()) result.add(java.nio.file.Paths.get(tail))
        }
    }
    result.add(repoRoot.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize()))
    return result
}
