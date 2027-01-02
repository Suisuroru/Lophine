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
 * Imports each configured extension repository into the tracked working tree under
 * `<importDir>/<path>`, in `[imports]` order, as a three-stage git history:
 *
 *  1. `cw-upstream-base` - the pinned ref is checked out straight into the target, so the base commit
 *     holds the ENTIRE upstream branch tree (every source root, resources, build files), not just the
 *     configured `[sources]` roots;
 *  2. `cw-source-base` - one weight commit on top holding the import-time rewrites: that repo's
 *     `[redirect]`, its `[blacklist]` deletions and the `@ExtendModule` stamps for its `[sources]` roots;
 *  3. feature patches - each `.patch` in the repo's `patchDir` becomes its own commit above
 *     `cw-source-base`, so `rebuildExtendSourcePatches` can export them back with `git format-patch`.
 *
 * Keeping the upstream tree, the weightChanges and the feature patches in separate commits is what
 * makes the patch baseline stable: a feature patch diffs against the weight-adjusted tree only, and a
 * re-import can never silently move that baseline.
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

    /**
     * Rebuild the imported tree from scratch instead of reusing an existing one. Off by default: the
     * imported tree is the editable commit history, so it is reused in place, which is what lets a
     * human amend, rebase or add commits inside `<importDir>/<path>` and export them back with
     * `rebuildExtendSourcePatches`. Enable with `-PcwForceReimport=true` only when the upstream ref,
     * `[redirect]`, `[blacklist]` or `[sources]` changed and the weight commit must be re-derived.
     */
    @get:Input
    abstract val forceReimport: Property<Boolean>

    override fun init() {
        super.init()
        importRootDir.convention(layout.projectDirectory.dir(".."))
        reposDir.convention(layout.projectDirectory.dir("../carpet"))
        annotationImport.convention("fun.bm.morninggloryclip.annotation.ExtendModule")
        repoFilter.convention("")
        forceReimport.convention(false)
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
            val target = importBase.resolve(repo.path)
            // The imported tree is the editable commit history, not a disposable build artifact. When it
            // already carries both stage tags it is reused in place, so every commit a human made inside
            // <importDir>/<path> survives each apply and can be exported back with
            // rebuildExtendSourcePatches. Only a missing tree, a missing stage tag or an explicit
            // -PcwForceReimport=true re-derives it from the upstream ref.
            if (!forceReimport.get() && isReusableImport(target)) {
                // Reuse keeps the human commits, but it also keeps whatever upstream ref the tree was
                // originally built from. Warn when the configured ref moved on, so a stale tree is never
                // silently compiled: re-deriving is then a deliberate -PcwForceReimport=true choice.
                val recordedRef = gitConfigValue(target, "cw.import.ref")
                if (recordedRef.isNotEmpty() && recordedRef != ref) {
                    logger.warn("Reused import " + repo.name + " was built from ref " + recordedRef + " but " +
                        ref + " is now configured: the tree (and every commit in it) is kept as-is; run with " +
                        "-PcwForceReimport=true to re-derive it from " + ref)
                }
                logger.lifecycle("Reused import " + repo.name + "@" + ref + " -> " + projectRoot.relativize(target) +
                    ": edit/amend commits there, then run rebuildExtendSourcePatches to refresh the .patch files" +
                    " (-PcwForceReimport=true re-derives the tree from the upstream ref)")
                continue
            }
            target.deleteIfPresent()
            target.createDirectories()

            // ---- Stage 1: the whole upstream branch tree -----------------------------------------
            // Clone straight into the tracked target (instead of copying selected roots out of a staging
            // clone) so every path of the upstream branch is versioned at cw-upstream-base.
            Git(target)("init", "--quiet").executeSilently(silenceErr = true)
            // Force LF in the working tree: the imported tree is the context the LF `.patch` files apply
            // against, and a Windows core.autocrlf=true checkout would rewrite every line to CRLF.
            Git(target)("config", "core.autocrlf", "false").runSilently(silenceErr = true)
            Git(target)("config", "core.eol", "lf").runSilently(silenceErr = true)
            Git(target)("config", "user.email", authorEmail.get()).runSilently(silenceErr = true)
            Git(target)("config", "user.name", authorName.get()).runSilently(silenceErr = true)
            Git(target)("remote", "add", "origin", repo.url).executeSilently(silenceErr = true)
            Git(target)("fetch", "--quiet", "--depth", "1", "origin", ref).executeSilently(silenceErr = true)
            // Named branch (not detached HEAD) so the weight commit and the feature patches build a
            // linear, re-exportable history on top of the upstream tree.
            Git(target)("checkout", "--quiet", "-B", "imported", "FETCH_HEAD").executeSilently(silenceErr = true)
            val upstreamFiles = countTreeFiles(target)
            // cw-upstream-base marks the pristine upstream commit itself: the whole branch tree, no rewrites.
            Git(target)("tag", "-f", "cw-upstream-base").runSilently(silenceErr = true)
            // Remember which upstream ref produced this tree: a later import reuses the tree, and this is
            // how it can tell the caller when the configured ref has moved on since.
            Git(target)("config", "cw.import.ref", ref).runSilently(silenceErr = true)

            // ---- Stage 2: weightChanges (redirect + blacklist + @ExtendModule) --------------------
            // The only import-time rewrites, committed separately so the feature patches that follow
            // always diff against the weight-adjusted tree (a stable, reproducible baseline).
            val rules = buildRedirectRules(repo.redirect)
            val blacklistMatchers = repo.blacklist.mapNotNull { glob ->
                try {
                    FileSystems.getDefault().getPathMatcher("glob:" + glob)
                } catch (e: Throwable) {
                    logger.warn("Invalid [blacklist] glob '" + glob + "' for " + repo.name + ": " + e.message)
                    null
                }
            }
            val sourceRoots = repo.sources.map { it.trim('/').replace('\\', '/') }
            var rewritten = 0
            var stamped = 0
            var blacklisted = 0
            Files.walk(target).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".java") && !isInGitDir(target, it) }
                    .toList()
                    .forEach { source ->
                        if (blacklistMatchers.isNotEmpty() && isBlacklisted(source, target, blacklistMatchers)) {
                            source.deleteIfExists()
                            blacklisted++
                        } else {
                            if (!rules.isEmpty) {
                                val original = source.readText()
                                val redirected = applyRedirect(original, rules)
                                if (redirected != original) {
                                    source.writeText(redirected)
                                    rewritten++
                                }
                            }
                            // Stamp only the code actually compiled ([sources] roots); the rest of the
                            // upstream tree (client/test/overlays) is versioned but left untouched.
                            if (isInSourceRoot(target.relativize(source), sourceRoots) &&
                                stampExtendModuleAnnotation(source, repo.module, repo.part, annotationImport.get())
                            ) {
                                stamped++
                            }
                        }
                    }
            }
            Git(target)("add", "-A").executeSilently(silenceErr = true)
            Git(target)("commit", "--allow-empty", "-m", "weightChanges: redirect + blacklist + @ExtendModule for " + repo.name + "@" + ref, "--no-verify").runSilently(silenceErr = true)
            // Feature-patch style: mark the weight-adjusted base so rebuildExtendSourcePatches can
            // `git format-patch cw-source-base..HEAD` (one .patch per commit) and future applies run from here.
            Git(target)("tag", "-f", "cw-source-base").runSilently(silenceErr = true)

            // ---- Stage 3: feature patches --------------------------------------------------------
            // Apply tracked source patches (fabric-strip etc.) on top of the weight commit so in-tree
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
                        // Normalize CRLF -> LF (and drop a stray BOM) so a Windows core.autocrlf checkout of
                        // the .patch files cannot break patch application against the LF imported tree.
                        // ISO-8859-1 keeps bytes unchanged.
                        val normalized = String(Files.readAllBytes(patch), Charsets.ISO_8859_1)
                            .removePrefix("\u00EF\u00BB\u00BF")
                            .replace("\r\n", "\n").toByteArray(Charsets.ISO_8859_1)
                        val tmp = Files.createTempFile("cw-sourcepatch-", ".patch")
                        val abs = tmp.toAbsolutePath().toString()
                        try {
                            Files.write(tmp, normalized)
                            // git apply reads the diff body of both plain-diff and format-patch (mbox) files and
                            // ignores the mail headers, so the commit author is deterministic (configured maintainer
                            // identity) rather than inherited from an old From: line. One commit per patch keeps the
                            // feature-patch history that rebuildExtendSourcePatches exports back via format-patch.
                            // Three-way apply: the tracked patches are authored against the pristine upstream
                            // tree, but they run on top of the weight commit (redirect + blacklist +
                            // @ExtendModule). `-3` lets git rebuild the pre-image from the upstream blob that
                            // cw-upstream-base still holds in this same repository, so the stamp/redirect
                            // rewrites merge in instead of breaking every patch context.
                            // A patch whose targets were removed by this repo's own [blacklist] can never apply:
                            // the weight commit deleted them, so there is no pre-image to merge against. Skipping
                            // (instead of failing) keeps a stale patch from aborting the whole import.
                            val trackedTargets = patchTargets(normalized)
                            val presentTargets = trackedTargets.filter { isTracked(target, it) }
                            if (trackedTargets.isNotEmpty() && presentTargets.isEmpty()) {
                                logger.warn("  source patch '" + patch.fileName + "' skipped on " + repo.name +
                                    ": all " + trackedTargets.size + " target(s) were removed by [blacklist]")
                                continue
                            }
                            Git(target)("apply", "-3", "--whitespace=fix", abs).executeSilently(silenceErr = true)
                            Git(target)("add", "-A").executeSilently(silenceErr = true)
                            val subject = patch.fileName.toString().removeSuffix(".patch").replaceFirst(Regex("^\\d+-"), "")
                            Git(target)("commit", "--author=" + authorName.get() + " <" + authorEmail.get() + ">", "-m", subject, "--no-verify", "--allow-empty").runSilently(silenceErr = true)
                            applied++
                        } catch (e: Throwable) {
                            // A conflicted three-way apply leaves unmerged index entries and conflict markers in
                            // the tree; hard-reset back to the last good commit so the next patch starts clean.
                            Git(target)("reset", "--hard", "--quiet").runSilently(silenceErr = true)
                            Git(target)("clean", "-xfdq").runSilently(silenceErr = true)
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
                " (module=" + repo.module + ", part=" + repo.part + ", upstream-tree=" + upstreamFiles + " files): " +
                rewritten + " redirected, " + stamped + " stamped, " + blacklisted + " blacklisted")
        }
    }

    /**
     * Recursively deletes [this] tree, clearing the read-only bit git sets on pack/loose objects first
     * (Windows refuses to unlink read-only files, which would otherwise leave a half-deleted .git).
     */
    private fun Path.deleteIfPresent() {
        if (!exists()) return
        try {
            deleteRecursive()
        } catch (e: Throwable) {
            Files.walk(this).use { stream -> stream.forEach { runCatching { it.toFile().setWritable(true) } } }
            deleteRecursive()
        }
    }
}

/**
 * True when [target] is an imported git tree already holding both stage tags, i.e. a complete
 * three-stage history (upstream tree + weightChanges) whose feature-patch commits can be edited and
 * re-exported instead of being thrown away by every import.
 */
private fun isReusableImport(target: Path): Boolean {
    if (!Files.isDirectory(target.resolve(".git"))) return false
    val git = Git(target)
    return git("rev-parse", "--verify", "--quiet", "cw-upstream-base^{commit}").runSilently(silenceErr = true) == 0 &&
        git("rev-parse", "--verify", "--quiet", "cw-source-base^{commit}").runSilently(silenceErr = true) == 0
}

/** Value of the repo-local git config [key], or "" when it is not set. */
private fun gitConfigValue(repo: Path, key: String): String {
    val result = Git(repo)("config", "--get", key).runSilently(silenceOut = true, silenceErr = true)
    return if (result == 0) Git(repo)("config", "--get", key).getText().trim() else ""
}

private val IMPORT_SOURCE_ROOTS = listOf("/src/main/java/", "/src/client/java/", "/src/common/java/")

/** Number of tracked-tree files in [root] (the `.git` directory is not part of the imported tree). */
private fun countTreeFiles(root: Path): Int =
    Files.walk(root).use { stream ->
        stream.filter { Files.isRegularFile(it) && !isInGitDir(root, it) }.count().toInt()
    }

private fun isInGitDir(root: Path, file: Path): Boolean {
    val rel = root.relativize(file)
    return rel.nameCount > 0 && rel.getName(0).toString() == ".git"
}

/** True when the repo-relative path [rel] lives under one of the configured `[sources]` roots. */
private fun isInSourceRoot(rel: Path, sources: List<String>): Boolean {
    val normalized = rel.toString().replace(java.io.File.separatorChar, '/')
    return sources.any { src ->
        src.isEmpty() || normalized == src || normalized.startsWith(src + "/")
    }
}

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

/** Repo-relative paths touched by a unified diff / format-patch body, read from its `diff --git` headers. */
private fun patchTargets(patch: ByteArray): List<String> =
    String(patch, Charsets.ISO_8859_1).lineSequence()
        .filter { it.startsWith("diff --git ") }
        .mapNotNull { line ->
            // `diff --git a/<path> b/<path>`; the b-side is authoritative for a normal apply.
            val b = line.substringAfter(" b/", "")
            b.takeIf { it.isNotEmpty() && it != line }
        }
        .distinct()
        .toList()

/** True when [path] (repo-relative, forward slashes) exists in the target repository index. */
private fun isTracked(target: Path, path: String): Boolean =
    Git(target)("ls-files", "--error-unmatch", "--", path).runSilently(silenceErr = true) == 0
