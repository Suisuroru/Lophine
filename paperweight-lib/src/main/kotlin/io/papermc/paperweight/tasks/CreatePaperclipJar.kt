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

package io.papermc.paperweight.tasks

import io.papermc.paperweight.PaperweightException
import io.papermc.paperweight.util.*
import io.papermc.paperweight.util.data.*
import io.sigpipe.jbsdiff.Diff
import java.nio.file.Path
import java.nio.file.Paths
import java.util.StringJoiner
import javax.inject.Inject
import kotlin.io.path.*
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.kotlin.dsl.*
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkQueue
import org.gradle.workers.WorkerExecutor

abstract class CreatePaperclipJar : JavaLauncherZippedTask() {

    @get:Classpath
    abstract val originalBundlerJar: RegularFileProperty

    @get:Classpath
    abstract val bundlerJar: RegularFileProperty

    // Optional: the bundler jar built WITHOUT ExtendModule patches (version 1).
    @get:Classpath
    @get:org.gradle.api.tasks.Optional
    abstract val baseBundlerJar: RegularFileProperty

    // Optional: JSON mapping of file paths to their ExtendModule part identifier.
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    @get:org.gradle.api.tasks.Optional
    abstract val extendPartsManifest: RegularFileProperty

    // Optional JSON mapping of a bundler entry key (version id or library id/path) to its owning
    // MODULE. The clip physically removes a module by skipping the base->full patch tagged with it
    // via -Dmorninggloryclip.disableModule=<module>.
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    @get:org.gradle.api.tasks.Optional
    abstract val moduleManifest: RegularFileProperty

    @get:Input
    abstract val mcVersion: Property<String>

    @get:PathSensitive(PathSensitivity.NONE)
    @get:InputFile
    abstract val libraryChangesJson: RegularFileProperty

    @get:Internal
    abstract val jvmargs: ListProperty<String>

    @get:Inject
    abstract val workerExecutor: WorkerExecutor

    @get:Input
    abstract val rootProjectName: Property<String>


    override fun init() {
        super.init()

        jvmargs.convention(listOf("-Xmx1G"))
    }

    override fun run(rootDir: Path) {
        val patchEntries: List<PatchEntry>
        bundlerJar.path.openZipSafe().use { newBundlerFs ->
            originalBundlerJar.path.openZipSafe().use { originalBundlerFs ->
                val originalBundlerRoot = originalBundlerFs.getPath("/")
                val newBundlerRoot = newBundlerFs.getPath("/")

                if (baseBundlerJar.isPresent) {
                    baseBundlerJar.path.openZipSafe().use { baseBundlerFs ->
                        val baseBundlerRoot = baseBundlerFs.getPath("/")
                        val partsMapping = loadPartsMapping()
                        patchEntries = createStagedPatches(rootDir, originalBundlerRoot, baseBundlerRoot, newBundlerRoot, partsMapping)
                    }
                } else {
                    patchEntries = createPatches(rootDir, newBundlerRoot, originalBundlerRoot)
                }
            }
        }

        rootDir.resolve(PatchEntry.PATCHES_LIST).bufferedWriter().use { writer ->
            for (entry in patchEntries) {
                writer.append(entry.toString()).append('\n')
            }
        }

        val originalJar = originalBundlerJar.path
        val vanillaSha256Hash = originalJar.sha256asHex()
        val vanillaSha1Hash = originalJar.hashFile(HashingAlgorithm.SHA1).asHexString()
        val vanillaUrl = "https://piston-data.mojang.com/v1/objects/$vanillaSha1Hash/server.jar"
        val vanillaUrlCn = "https://bmclapi2.bangbang93.com/v1/objects/$vanillaSha1Hash/server.jar"
        val vanillaFileName = "mojang_${mcVersion.get()}.jar"

        val context = DownloadContext(vanillaSha256Hash, vanillaUrl, vanillaFileName)
        val contextCN = DownloadContext(vanillaSha256Hash, vanillaUrlCn, vanillaFileName)
        rootDir.resolve(DownloadContext.FILE).writeText(context.toString())
        rootDir.resolve(DownloadContext.FILE_CN).writeText(contextCN.toString())

        val buildInfo = BuildInfo(
            rootProjectName.get(),
            mcVersion.get(),
            System.getenv("BUILD_NUMBER") ?: "DEV"
        )
        rootDir.resolve(BuildInfo.FILE).writeText(buildInfo.toString())
    }

    private fun loadPartsMapping(): Map<String, String> {
        val manifest = extendPartsManifest.pathOrNull ?: return emptyMap()
        return gson.fromJson<Map<String, String>>(manifest)
    }

    private fun loadModuleManifest(): Map<String, String> {
        val manifest = moduleManifest.pathOrNull ?: return emptyMap()
        return gson.fromJson<Map<String, String>>(manifest)
    }

    // Resolves the owning MODULE for a staged bundler entry: moduleManifest by exact id, then by a
    // path containing the manifest key, then the source-based parts mapping as a fallback.
    private fun resolveModule(moduleManifest: Map<String, String>, id: String?, path: String?, partsMapping: Map<String, String>): String {
        if (id != null) moduleManifest[id]?.let { return it }
        if (path != null) {
            moduleManifest.entries.firstOrNull { (k, _) -> k.isNotEmpty() && path.contains(k) }?.let { return it.value }
            partsMapping[path]?.let { return it }
            partsMapping.entries.firstOrNull { (k, _) -> k.isNotEmpty() && path.contains(k) }?.let { return it.value }
        }
        return ""
    }

    private fun createStagedPatches(
        rootDir: Path,
        originalBundlerRoot: Path,
        baseBundlerRoot: Path,
        fullBundlerRoot: Path,
        partsMapping: Map<String, String>
    ): List<PatchEntry> {
        val queue = workerExecutor.processIsolation {
            forkOptions.jvmArgs(jvmargs.get())
            forkOptions.executable(launcher.get().executablePath.path.absolutePathString())
        }

        val patchJobs = mutableListOf<PatchJob>()

        val originalVersions = FileEntry.parse(originalBundlerRoot.resolve(FileEntry.VERSIONS_LIST))
        val baseVersions = FileEntry.parse(baseBundlerRoot.resolve(FileEntry.VERSIONS_LIST))
        val fullVersions = FileEntry.parse(fullBundlerRoot.resolve(FileEntry.VERSIONS_LIST))

        val originalLibraries = FileEntry.parse(originalBundlerRoot.resolve(FileEntry.LIBRARIES_LIST), ModuleId::parse)
        val baseLibraries = FileEntry.parse(baseBundlerRoot.resolve(FileEntry.LIBRARIES_LIST), ModuleId::parse)
        val fullLibraries = FileEntry.parse(fullBundlerRoot.resolve(FileEntry.LIBRARIES_LIST), ModuleId::parse)
        val moduleManifestMap = loadModuleManifest()

        // Copy all files from the full bundler as the base for patch output
        fullBundlerRoot.copyRecursivelyTo(rootDir)

        val libraryChanges = gson.fromJson<List<LibraryChange>>(libraryChangesJson)

        // Stage 1: base patches (vanilla -> base)
        for (baseVersion in baseVersions) {
            val originalVersion = originalVersions.firstOrNull { it.id == baseVersion.id } ?: continue
            if (baseVersion.hash == originalVersion.hash) {
                EntryLocation.VERSION.removeEntry(rootDir, baseVersion.path)
                continue
            }
            patchJobs += queue.submitPatchJob(rootDir, originalBundlerRoot, baseBundlerRoot, originalVersion, baseVersion, EntryLocation.VERSION)
        }

        for (baseLibrary in baseLibraries) {
            val originalLibrary = originalLibraries.firstOrNull { it.id == baseLibrary.id } ?: continue
            if (baseLibrary.hash != originalLibrary.hash) {
                patchJobs += queue.submitPatchJob(rootDir, originalBundlerRoot, baseBundlerRoot, originalLibrary, baseLibrary, EntryLocation.LIBRARY)
            }
        }

        for (libraryChange in libraryChanges) {
            val originalLibrary = originalLibraries.firstOrNull { it.id == libraryChange.inputId } ?: continue
            val baseLibrary = baseLibraries.firstOrNull { it.id == libraryChange.outputId } ?: continue
            if (baseLibrary.hash != originalLibrary.hash) {
                patchJobs += queue.submitPatchJob(rootDir, originalBundlerRoot, baseBundlerRoot, originalLibrary, baseLibrary, EntryLocation.LIBRARY)
            }
        }

        queue.await()

        // Stage 2: part patches (base -> full)
        val partQueue = workerExecutor.processIsolation {
            forkOptions.jvmArgs(jvmargs.get())
            forkOptions.executable(launcher.get().executablePath.path.absolutePathString())
        }
        val partJobs = mutableListOf<PatchJob>()

        for (fullVersion in fullVersions) {
            val baseVersion = baseVersions.firstOrNull { it.id == fullVersion.id } ?: continue
            if (fullVersion.hash == baseVersion.hash) continue
            val module = resolveModule(moduleManifestMap, fullVersion.id, fullVersion.path, partsMapping)
            partJobs += partQueue.submitPatchJob(rootDir, baseBundlerRoot, fullBundlerRoot, baseVersion, fullVersion, EntryLocation.VERSION, module, "module")
        }

        for (fullLibrary in fullLibraries) {
            val baseLibrary = baseLibraries.firstOrNull { it.id == fullLibrary.id } ?: continue
            if (fullLibrary.hash == baseLibrary.hash) continue
            val module = resolveModule(moduleManifestMap, fullLibrary.id.toString(), fullLibrary.path, partsMapping)
            partJobs += partQueue.submitPatchJob(rootDir, baseBundlerRoot, fullBundlerRoot, baseLibrary, fullLibrary, EntryLocation.LIBRARY, module, "module")
        }

        partQueue.await()

        // Collect all patch entries
        val result = mutableListOf<PatchEntry>()

        for (job in patchJobs) {
            val patchLocation = job.entryLocation.resolve(rootDir)
            val patchHash = job.patchFile.sha256asHex()
            result += PatchEntry(
                job.entryLocation,
                job.originalEntry.hash,
                patchHash,
                job.newEntry.hash,
                job.originalEntry.path,
                job.patchFile.relativeTo(patchLocation).invariantSeparatorsPathString,
                job.newEntry.path
            )
        }

        for (job in partJobs) {
            val patchLocation = job.entryLocation.resolve(rootDir)
            val patchHash = job.patchFile.sha256asHex()
            result += PatchEntry(
                job.entryLocation,
                job.originalEntry.hash,
                patchHash,
                job.newEntry.hash,
                job.originalEntry.path,
                job.patchFile.relativeTo(patchLocation).invariantSeparatorsPathString,
                job.newEntry.path,
                job.part
            )
        }

        return result
    }

    private fun createPatches(rootDir: Path, newBundlerRoot: Path, originalBundlerRoot: Path): List<PatchEntry> {
        val queue = workerExecutor.processIsolation {
            forkOptions.jvmArgs(jvmargs.get())
            forkOptions.executable(launcher.get().executablePath.path.absolutePathString())
        }

        val patchJobs = mutableListOf<PatchJob>()

        val originalVersions = FileEntry.parse(originalBundlerRoot.resolve(FileEntry.VERSIONS_LIST))
        val originalLibraries = FileEntry.parse(originalBundlerRoot.resolve(FileEntry.LIBRARIES_LIST), ModuleId::parse)

        // Copy all files, we will only replace the files which need to be patched
        newBundlerRoot.copyRecursivelyTo(rootDir)

        // We will generate patches for library versions which have changed, assuming the changes will be small
        val libraryChanges = gson.fromJson<List<LibraryChange>>(libraryChangesJson)

        val newVersions = FileEntry.parse(newBundlerRoot.resolve(FileEntry.VERSIONS_LIST))
        val newLibraries = FileEntry.parse(newBundlerRoot.resolve(FileEntry.LIBRARIES_LIST), ModuleId::parse)

        // First, create paperclip patches for any changed versions
        for (newVersion in newVersions) {
            // If there is no original version, then we have nothing to do
            val originalVersion = originalVersions.firstOrNull { it.id == newVersion.id } ?: continue
            // If the hashes match we'll be able to pull this file from the original jar
            if (newVersion.hash == originalVersion.hash) {
                EntryLocation.VERSION.removeEntry(rootDir, newVersion.path)
                continue
            }

            // Both jars have these versions, but they are different, so we need to create a patch
            patchJobs += queue.submitPatchJob(rootDir, originalBundlerRoot, newBundlerRoot, originalVersion, newVersion, EntryLocation.VERSION)
        }

        // Remove library jars we don't need
        for (newLibrary in newLibraries) {
            val originalLibrary = originalLibraries.firstOrNull { it.id == newLibrary.id } ?: continue
            if (newLibrary.path != originalLibrary.path && newLibrary.hash == originalLibrary.hash) {
                throw PaperweightException("Paperclip cannot currently handle non-patch libraries with new paths")
            }

            if (newLibrary.hash != originalLibrary.hash) {
                // Create patch for this library as well
                patchJobs += queue.submitPatchJob(rootDir, originalBundlerRoot, newBundlerRoot, originalLibrary, newLibrary, EntryLocation.LIBRARY)
            } else {
                // The original bundler contains the right file, we don't need ours
                EntryLocation.LIBRARY.removeEntry(rootDir, newLibrary.path)
            }
        }

        // Now check for any library changes
        for (libraryChange in libraryChanges) {
            val originalLibrary = originalLibraries.firstOrNull { it.id == libraryChange.inputId }
                ?: throw PaperweightException("Unmatched library change, original id: ${libraryChange.inputId}")
            val newLibrary = newLibraries.firstOrNull { it.id == libraryChange.outputId }
                ?: throw PaperweightException("Unmatched library change, new id: ${libraryChange.outputId}")

            patchJobs += queue.submitPatchJob(rootDir, originalBundlerRoot, newBundlerRoot, originalLibrary, newLibrary, EntryLocation.LIBRARY)
        }

        queue.await()

        // Find the patch files so we can hash them
        return patchJobs.map { job ->
            val patchLocation = job.entryLocation.resolve(rootDir)

            val patchHash = job.patchFile.sha256asHex()
            PatchEntry(
                job.entryLocation,
                job.originalEntry.hash,
                patchHash,
                job.newEntry.hash,
                job.originalEntry.path,
                job.patchFile.relativeTo(patchLocation).invariantSeparatorsPathString,
                job.newEntry.path
            )
        }
    }

    private fun WorkQueue.submitPatchJob(
        rootDir: Path,
        originalRoot: Path,
        newRoot: Path,
        originalEntry: FileEntry<*>,
        newEntry: FileEntry<*>,
        location: EntryLocation,
        part: String = "",
        patchStage: String = ""
    ): PatchJob {
        val outputFile = location.resolve(rootDir, newEntry.path)
        outputFile.deleteForcefully()
        // Both stages may patch the same bundler entry. Keep the base patch resource intact
        // when writing the base -> full delta, including when no module tag was resolved.
        val stageSuffix = if (patchStage.isEmpty()) "" else ".$patchStage"
        val patchFile = outputFile.resolveSibling(Paths.get(originalEntry.path).name + stageSuffix + ".patch")

        // The original files are in a zip file system, which can't be serialized as that is going outside the JVM
        // So we copy it out to a real file
        val originalFile = location.resolve(originalRoot, originalEntry.path)
        val tempOriginal = createTempFile()
        originalFile.copyTo(tempOriginal, overwrite = true)

        val newFile = location.resolve(newRoot, newEntry.path)
        val tempNew = createTempFile()
        newFile.copyTo(tempNew, overwrite = true)

        submit(PaperclipAction::class) {
            this.originalFile.set(tempOriginal)
            this.patchedFile.set(tempNew)
            this.outputFile.set(patchFile)
        }

        return PatchJob(originalEntry, newEntry, patchFile, location, part)
    }

    abstract class PaperclipAction : WorkAction<PaperclipParameters> {
        override fun execute() {
            val outputFile = parameters.outputFile.path
            val originalFile = parameters.originalFile.path
            val patchedFile = parameters.patchedFile.path

            // Read the files into memory
            val originalBytes = parameters.originalFile.path.readBytes()
            val patchedBytes = parameters.patchedFile.path.readBytes()

            try {
                outputFile.parent.createDirectories()
                outputFile.outputStream().use { patchOutput ->
                    Diff.diff(originalBytes, patchedBytes, patchOutput)
                }
            } catch (e: Exception) {
                throw PaperweightException("Error creating patch between $originalFile and $patchedFile", e)
            } finally {
                runCatching { originalFile.deleteForcefully() }
                runCatching { patchedFile.deleteForcefully() }
            }
        }
    }

    interface PaperclipParameters : WorkParameters {
        val originalFile: RegularFileProperty
        val patchedFile: RegularFileProperty
        val outputFile: RegularFileProperty
    }

    data class PatchJob(
        val originalEntry: FileEntry<*>,
        val newEntry: FileEntry<*>,
        val patchFile: Path,
        val entryLocation: EntryLocation,
        val part: String = ""
    )

    data class PatchEntry(
        val location: EntryLocation,
        val originalHash: String,
        val patchHash: String,
        val outputHash: String,
        val originalPath: String,
        val patchPath: String,
        val outputPath: String,
        val part: String = ""
    ) {
        override fun toString(): String {
            val joiner = StringJoiner("\t")
            joiner.add(location.value)
            joiner.add(originalHash)
            joiner.add(patchHash)
            joiner.add(outputHash)
            joiner.add(originalPath)
            joiner.add(patchPath)
            joiner.add(outputPath)
            if (part.isNotEmpty()) {
                joiner.add(part)
            }
            return joiner.toString()
        }

        companion object {
            const val PATCHES_LIST = "META-INF/patches.list"
        }
    }

    enum class EntryLocation(val value: String) {
        VERSION("versions") {
            override fun resolve(dir: Path, path: String?): Path {
                val base = dir.resolve(FileEntry.VERSIONS_DIR)
                if (path == null) {
                    return base
                }
                return base.resolve(path)
            }
        },
        LIBRARY("libraries") {
            override fun resolve(dir: Path, path: String?): Path {
                val base = dir.resolve(FileEntry.LIBRARIES_DIR)
                if (path == null) {
                    return base
                }
                return base.resolve(path)
            }
        };

        abstract fun resolve(dir: Path, path: String? = null): Path

        fun removeEntry(dir: Path, path: String) {
            val entryDir = resolve(dir)

            var file = entryDir.resolve(path)
            while (file.exists() && file != entryDir) {
                file.deleteForcefully()
                file = file.parent

                if (file.listDirectoryEntries().isNotEmpty()) {
                    break
                }
            }
        }
    }

    data class DownloadContext(val hash: String, val url: String, val fileName: String) {
        override fun toString(): String {
            return "$hash\t$url\t$fileName"
        }

        companion object {
            const val FILE = "META-INF/download-context"
            const val FILE_CN = "META-INF/download-context-cn"
        }
    }

    data class BuildInfo(val projectName: String, val mcVersion: String, val buildId: String) {
        override fun toString(): String {
            return "$projectName\t$mcVersion\t$buildId"
        }

        companion object {
            const val FILE = "META-INF/build-info"
        }
    }
}
