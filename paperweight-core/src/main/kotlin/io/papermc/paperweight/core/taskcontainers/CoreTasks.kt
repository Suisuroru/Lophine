/*
 * paperweight is a Gradle plugin for the PaperMC project.
 *
 * Copyright (c) 2023 Kyle Wood (DenWav)
 *                    Contributors
 *
 * This library is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation;
 * version 2.1 only, no later versions.
 *
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with this library; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301
 * USA
 */

package io.papermc.paperweight.core.taskcontainers

import io.papermc.paperweight.PaperweightException
import io.papermc.paperweight.core.extension.ForkConfig
import io.papermc.paperweight.core.tasks.ExtractMinecraftSources
import `fun`.bm.comfreyweight.core.tasks.GenerateRedirectDraft
import `fun`.bm.comfreyweight.core.tasks.ImportExtendRepos
import `fun`.bm.comfreyweight.core.tasks.RebuildExtendSourcePatches
import io.papermc.paperweight.core.tasks.ImportLibraryFiles
import io.papermc.paperweight.core.tasks.IndexLibraryFiles
import io.papermc.paperweight.core.tasks.SetupMinecraftSources
import io.papermc.paperweight.core.tasks.SetupPaperScript
import `fun`.bm.comfreyweight.core.tasks.patching.ContinueAllPatches
import `fun`.bm.comfreyweight.core.tasks.patching.FeaturePatchContinueTask
import `fun`.bm.comfreyweight.core.tasks.patching.ListContinuablePatches
import io.papermc.paperweight.core.util.coreExt
import io.papermc.paperweight.tasks.*
import io.papermc.paperweight.tasks.mache.DecompileJar
import io.papermc.paperweight.tasks.mache.RunCodebook
import io.papermc.paperweight.util.*
import io.papermc.paperweight.util.constants.*
import io.papermc.paperweight.util.data.mache.*
import java.nio.file.Files
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.tasks.TaskContainer
import org.gradle.kotlin.dsl.*

class CoreTasks(
    val project: Project,
    val mache: Property<MacheMeta>,
    tasks: TaskContainer = project.tasks
) : AllTasks(project) {
    lateinit var paperPatchingTasks: MinecraftPatchingTasks

    val macheRemapJar = tasks.register<RunCodebook>("macheRemapJar") {
        serverJar.set(extractFromBundler.flatMap { it.serverJar })

        codebookArgs.set(mache.map { it.remapperArgs })
        codebookClasspath.from(project.configurations.named(MACHE_CODEBOOK_CONFIG))
        minecraftClasspath.from(project.configurations.named(MACHE_MINECRAFT_LIBRARIES_CONFIG))
        constants.from(project.configurations.named(MACHE_CONSTANTS_CONFIG))

        outputJar.set(layout.cache.resolve(FINAL_REMAPPED_CODEBOOK_JAR))
    }

    val macheDecompileJar = tasks.register<DecompileJar>("macheDecompileJar") {
        inputJar.set(macheRemapJar.flatMap { it.outputJar })
        decompilerArgs.set(mache.map { it.decompilerArgs })

        minecraftClasspath.from(project.configurations.named(MACHE_MINECRAFT_LIBRARIES_CONFIG))
        decompiler.from(project.configurations.named(MACHE_DECOMPILER_CONFIG))

        outputJar.set(layout.cache.resolve(FINAL_DECOMPILE_JAR))
    }

    val collectPaperATsFromPatches = tasks.register<CollectATsFromPatches>("collectPaperATsFromPatches") {
        patchDir.set(project.coreExt.paper.featurePatchDir.fileExists())
    }

    val mergePaperATs = tasks.register<MergeAccessTransforms>("mergePaperATs") {
        firstFile.set(project.coreExt.paper.additionalAts.fileExists())
        secondFile.set(collectPaperATsFromPatches.flatMap { it.outputFile })
    }

    val indexLibraryFiles = tasks.register<IndexLibraryFiles>("indexLibraryFiles") {
        libraries.from(
            downloadRuntimeClasspathSources.flatMap { it.outputDir },
            downloadMcLibrariesSources.flatMap { it.outputDir }
        )
    }

    val importLibraryFiles = tasks.register<ImportLibraryFiles>("importPaperLibraryFiles") {
        patches.from(project.coreExt.paper.sourcePatchDir, project.coreExt.paper.featurePatchDir)
        devImports.set(project.coreExt.paper.devImports.fileExists())
        libraryFileIndex.set(indexLibraryFiles.flatMap { it.outputFile })
        libraries.from(indexLibraryFiles.map { it.libraries })
        importConfig.set(project.coreExt.paper.importConfig.fileExists())
    }

    // Import-model entry point: clone [repos], apply [redirect], stamp @ExtendModule. The resulting
    // tree is added as an extend source set by the fork build (excluded from the version-1 compile).
    val importExtendRepos = tasks.register<ImportExtendRepos>("importExtendRepos") {
        group = GENERAL_TASK_GROUP
        description = "Imports [imports] extension repositories as an editable three-stage git history (an existing tree is reused)"
        importConfig.set(project.coreExt.activeFork.flatMap { it.importConfig }.orElse(project.coreExt.paper.importConfig))
        // Importing is non-destructive by default: an existing imported tree is reused so the commits a
        // human made inside <importDir>/<repo> survive. Re-deriving the tree (upstream ref / [redirect] /
        // [blacklist] changed) is opt-in, because it discards those commits.
        forceReimport.set(project.providers.gradleProperty("cwForceReimport").map { it.equals("true", ignoreCase = true) }.orElse(false))
    }

    val rebuildExtendSourcePatches = tasks.register<RebuildExtendSourcePatches>("rebuildExtendSourcePatches") {
        group = GENERAL_TASK_GROUP
        description = "Rebuilds imported extension repos' tracked source patches from their per-patch commits (feature-patch style: git format-patch cw-source-base..HEAD)"
        importConfig.set(project.coreExt.activeFork.flatMap { it.importConfig }.orElse(project.coreExt.paper.importConfig))
        // No dependency on importExtendRepos on purpose: the imported tree IS the editable commit history,
        // so exporting the .patch files must read that history instead of regenerating it first (a
        // regeneration would discard the very commits being exported). Ordering still holds when both
        // tasks are requested together.
        mustRunAfter(importExtendRepos)
    }

    // Produce a reviewable [redirect] draft by matching the imported tree against the Minecraft sources.
    // Populate the imported extension sources before the server consumes them via the added srcDirs.
    // importExtendRepos is triggered from two places: applyAllServerPatches (so applyAllPatches forms
    // the extra-module/<repo> trees at apply time instead of only after a compile) and the compile/resource
    // tasks below (so a plain build never compiles against a missing imported tree).
    init {
        project.tasks.configureEach {
            if (name == "compileJava" || name == "processResources") {
                dependsOn(importExtendRepos)
            }
        }
    }

    val generateRedirectDraft = tasks.register<GenerateRedirectDraft>("generateRedirectDraft") {
        group = GENERAL_TASK_GROUP
        description = "Generates a reviewable [redirect] draft by matching imported tree simple names against the target Minecraft sources"
        importedSourcesDir.set(importExtendRepos.flatMap { it.reposDir })
        targetSourcesDir.set(project.layout.projectDirectory.dir("src/minecraft/java"))
    }

    private fun SetupMinecraftSources.configureSetupMacheSources() {
        mache.from(project.configurations.named(MACHE_CONFIG))
        oldPaperCommit.convention(project.coreExt.updatingMinecraft.oldPaperCommit)
        inputFile.set(macheDecompileJar.flatMap { it.outputJar })
        predicate.set { Files.isRegularFile(it) && it.toString().endsWith(".java") }
    }

    val setupMacheSources = tasks.register<SetupMinecraftSources>("setupMacheSources") {
        description = "Setup Minecraft source dir (applying mache patches and paper ATs)."
        configureSetupMacheSources()
        libraryImports.set(importLibraryFiles.flatMap { it.outputDir })
        outputZip.set(layout.cache.resolve(BASE_PROJECT).resolve("sources.zip"))

        atFile.set(mergePaperATs.flatMap { it.outputFile })
        ats.jstClasspath.from(project.configurations.named(MACHE_MINECRAFT_LIBRARIES_CONFIG))
        ats.jst.from(project.configurations.named(JST_CONFIG))
    }

    val extractMacheSources = tasks.register<ExtractMinecraftSources>("extractMacheSources") {
        zip.set(setupMacheSources.flatMap { it.outputZip })
        outputDir.set(layout.cache.resolve(BASE_PROJECT).resolve("sources"))
    }

    val setupMacheSourcesForDevBundle = tasks.register<SetupMinecraftSources>("setupMacheSourcesForDevBundle") {
        description = "Setup Minecraft source dir (applying mache patches)."
        configureSetupMacheSources()
        outputZip.set(layout.cache.resolve(BASE_PROJECT).resolve("sources_dev_bundle.zip"))
    }

    val extractMacheSourcesForDevBundle = tasks.register<ExtractMinecraftSources>("extractMacheSourcesForDevBundle") {
        zip.set(setupMacheSourcesForDevBundle.flatMap { it.outputZip })
        outputDir.set(layout.cache.resolve(BASE_PROJECT).resolve("sources_dev_bundle"))
    }

    val setupMacheResources = tasks.register<SetupMinecraftSources>("setupMacheResources") {
        description = "Setup Minecraft resources dir"

        inputFile.set(extractFromBundler.flatMap { it.serverJar })
        predicate.set { Files.isRegularFile(it) && !it.toString().endsWith(".class") }
        outputZip.set(layout.cache.resolve(BASE_PROJECT).resolve("resources.zip"))
    }

    val extractMacheResources = tasks.register<ExtractMinecraftSources>("extractMacheResources") {
        zip.set(setupMacheResources.flatMap { it.outputZip })
        outputDir.set(layout.cache.resolve(BASE_PROJECT).resolve("resources"))
    }

    fun afterEvaluate() {
        setupPatchingTasks()
    }

    private fun setupPatchingTasks() {
        val hasFork = project.coreExt.forks.isNotEmpty()

        if (hasFork) {
            project.coreExt.paper.rootDirectory.set(
                project.upstreamsDirectory().map { it.dir("paper") }
            )
            project.coreExt.forks.forEach { fork ->
                val activeFork = project.coreExt.activeFork.get().name == fork.name
                if (!activeFork) {
                    fork.rootDirectory.set(
                        project.upstreamsDirectory().map { it.dir(fork.name) }
                    )
                }
            }
        }

        if (!hasFork) {
            val setupPaperScript = project.tasks.register<SetupPaperScript>("setupPaperScript") {
                group = GENERAL_TASK_GROUP
                description = "Creates a util script and installs it into path"

                root.set(project.rootProject.layout.projectDirectory)
            }
        }

        // Setup Paper's Minecraft patching tasks
        val paperOutputRoot = if (hasFork) {
            project.upstreamsDirectory().get().path.resolve("server-work/paper")
        } else {
            project.layout.projectDirectory.path
        }
        paperPatchingTasks = MinecraftPatchingTasks(
            project,
            "paper",
            true,
            this,
            hasFork,
            project.coreExt.paper.sourcePatchDir,
            project.coreExt.paper.rejectsDir,
            project.coreExt.paper.resourcePatchDir,
            project.coreExt.paper.featurePatchDir,
            project.coreExt.paper.extendPatchDir,
            project.coreExt.paper.extendConflictsDir,
            project.coreExt.paper.additionalAts,
            extractMacheSources.flatMap { it.outputDir },
            extractMacheResources.flatMap { it.outputDir },
            project.coreExt.gitFilePatches,
            project.coreExt.filterPatches,
            paperOutputRoot,
        )

        val continueMinecraftTasks = mutableListOf<MinecraftPatchingTasks>()
        val continueUpstreamTasks = mutableListOf<UpstreamConfigTasks>()
        if (paperPatchingTasks.continueFeaturePatchesName != null) {
            continueMinecraftTasks.add(paperPatchingTasks)
        }

        // Setup patching tasks for forks
        val patchingTasks: MutableMap<String, Pair<MinecraftPatchingTasks, UpstreamConfigTasks>> = mutableMapOf()
        fun makePatchingTasks(cfg: ForkConfig): Pair<MinecraftPatchingTasks, UpstreamConfigTasks> {
            val upstreamTasks = if (cfg.forksPaper.get()) {
                paperPatchingTasks to null
            } else {
                val tasks = patchingTasks[cfg.forks.get().name]
                requireNotNull(tasks) { "Upstream patching tasks for ${cfg.forks.get().name} not present when expected" }
            }

            val activeFork = project.coreExt.activeFork.get().name == cfg.name

            val outputRoot = if (activeFork) {
                project.layout.projectDirectory.path
            } else {
                project.upstreamsDirectory().path.resolve("server-work/${cfg.name}")
            }

            val serverTasks = MinecraftPatchingTasks(
                project,
                cfg.name,
                false,
                this,
                !activeFork,
                cfg.sourcePatchDir,
                cfg.rejectsDir,
                cfg.resourcePatchDir,
                cfg.featurePatchDir,
                cfg.extendPatchDir,
                cfg.extendConflictsDir,
                cfg.additionalAts,
                upstreamTasks.first.applyFeaturePatches.flatMap { it.repo },
                upstreamTasks.first.applyResourcePatches.flatMap { it.output },
                project.coreExt.gitFilePatches,
                project.coreExt.filterPatches,
                outputRoot,
            )

            serverTasks.setupFork(cfg)

            val upstreamConfigTasks = UpstreamConfigTasks(
                project,
                cfg.name,
                cfg.upstream,
                if (cfg.forksPaper.get()) {
                    project.coreExt.paper.rootDirectory
                } else {
                    cfg.forks.get().rootDirectory
                },
                !activeFork,
                if (activeFork) {
                    "server patching"
                } else {
                    "upstream server patching"
                },
                project.coreExt.gitFilePatches,
                project.coreExt.filterPatches,
                null,
                upstreamTasks.second,
            )

            if (activeFork) {
                if (serverTasks.continueFeaturePatchesName != null) {
                    continueMinecraftTasks.add(serverTasks)
                }
                continueUpstreamTasks.add(upstreamConfigTasks)

                // setup output name conventions
                project.coreExt.bundlerJarName.convention(cfg.name)

                // setup aggregate -server patching tasks
                upstreamConfigTasks.setupAggregateTasks(
                    "Server",
                    cfg.upstream.directoryPatchSets.names.joinToString(", ")
                )

                // setup aggregate Minecraft & upstream -server patching tasks
                val applyAllServerFilePatches = project.tasks.register("applyAllServerFilePatches") {
                    group = "patching"
                    description = "Applies all Minecraft and upstream server file patches " +
                        "(equivalent to '${serverTasks.applyFilePatches.name} applyServerFilePatches')"
                    dependsOn(serverTasks.applyFilePatches)
                    dependsOn("applyServerFilePatches")
                }
                val applyAllServerFeaturePatches = project.tasks.register("applyAllServerFeaturePatches") {
                    group = "patching"
                    description = "Applies all Minecraft and upstream server feature patches " +
                        "(equivalent to '${serverTasks.applyFeaturePatches.name} applyServerFeaturePatches')"
                    dependsOn(serverTasks.applyFeaturePatches)
                    dependsOn("applyServerFeaturePatches")
                }
                val applyAllServerPatches = project.tasks.register("applyAllServerPatches") {
                    group = "patching"
                    description = "Applies all Minecraft and upstream server patches " +
                        "(equivalent to '${serverTasks.applyPatches.name} applyServerPatches')" +
                        ", then refreshes imported extension repositories ([imports] in comfreyweight.conf)"
                    dependsOn(serverTasks.applyPatches)
                    dependsOn("applyServerPatches")
                    // The patcher's applyAllPatches nested build runs only this aggregate task; without this
                    // dependency the extension repos are formed solely as a compileJava side effect, so a
                    // fresh apply leaves no extra-module/<repo> tree and the module is never loaded locally.
                    dependsOn(importExtendRepos)
                }
                val rebuildAllServerFilePatches = project.tasks.register("rebuildAllServerFilePatches") {
                    group = "patching"
                    description = "Rebuilds all Minecraft and upstream server file patches " +
                        "(equivalent to '${serverTasks.rebuildFilePatchesName} rebuildServerFilePatches')"
                    dependsOn(serverTasks.rebuildFilePatchesName)
                    dependsOn("rebuildServerFilePatches")
                }
                val rebuildAllServerFeaturePatches = project.tasks.register("rebuildAllServerFeaturePatches") {
                    group = "patching"
                    description = "Rebuilds all Minecraft and upstream server feature patches " +
                        "(equivalent to '${serverTasks.rebuildFeaturePatchesName} rebuildServerFeaturePatches')"
                    dependsOn(serverTasks.rebuildFeaturePatchesName)
                    dependsOn("rebuildServerFeaturePatches")
                }
                val rebuildAllServerPatches = project.tasks.register("rebuildAllServerPatches") {
                    group = "patching"
                    description = "Rebuilds all Minecraft and upstream server patches " +
                        "(equivalent to '${serverTasks.rebuildPatchesName} rebuildServerPatches')"
                    dependsOn(serverTasks.rebuildPatchesName)
                    dependsOn("rebuildServerPatches")
                }
            }

            return serverTasks to upstreamConfigTasks
        }

        if (project.coreExt.forks.isNotEmpty()) {
            forkPatchingTaskOrder().forEach { config ->
                patchingTasks[config.name] = makePatchingTasks(config)
            }
        }

        fun addContinueTargets(continueTask: FeaturePatchContinueTask) {
            continueMinecraftTasks.forEach { it.addContinueTarget(continueTask) }
            continueUpstreamTasks.forEach { it.addContinueTargets(continueTask) }
        }

        val listContinuable = project.tasks.register<ListContinuablePatches>("listContinuable") {
            group = "continue"
            description = "Lists feature-patch continue tasks that currently have an interrupted apply"
            addContinueTargets(this)
            doNotTrackState("Always run when requested")
        }
        project.tasks.register<ContinueAllPatches>("continueAll") {
            group = "continue"
            description = "Tries each continue task in order, skipping patch sets with no interrupted apply"
            addContinueTargets(this)
            finalizedBy(listContinuable)
            doNotTrackState("Always run when requested")
        }
    }

    private fun forkPatchingTaskOrder(): List<ForkConfig> {
        val order = mutableListOf<ForkConfig>()
        val forks = project.coreExt.forks.toMutableList()
        val forksPaper = forks.filter { it.forksPaper.get() }
        if (forksPaper.size != 1) {
            throw PaperweightException("Multiple ForkConfigs are set to fork Paper, but only one is allowed. ${forksPaper.map { it.name }}")
        }
        order.addAll(forksPaper)
        forks.removeAll(forksPaper)

        var current: ForkConfig? = order.last()
        while (current != null) {
            val deps = forks.filter { it.forks.get().name == requireNotNull(current).name }
            if (deps.isNotEmpty()) {
                if (deps.size != 1) {
                    throw PaperweightException(
                        "Multiple ForkConfigs are set to fork ${current.name}, but only one is allowed. ${deps.map { it.name }}"
                    )
                }
                order.addAll(deps)
                forks.removeAll(deps)
                current = order.last()
            } else {
                if (forks.isNotEmpty()) {
                    throw PaperweightException(
                        "ForkConfigs are not in a valid order. Current order: ${order.map { it.name }}; Remaining: ${forks.map { it.name }}"
                    )
                }
                current = null
            }
        }
        project.logger.info("Fork order: {}", order.joinToString(" -> ") { it.name })
        return order
    }
}
