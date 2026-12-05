package `fun`.bm.comfreyweight.core.tasks.patching

import io.papermc.paperweight.tasks.BaseTask
import io.papermc.paperweight.util.*
import io.papermc.paperweight.util.constants.paperTaskOutput
import java.nio.file.Path
import kotlin.io.path.*
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Scans ExtendModule patch files to extract a mapping of affected server source paths to their
 * part identifier (from @ExtendModule(part = "xxx")).
 *
 * The output JSON maps file paths (relative to the source root, e.g.
 * "net/minecraft/server/Foo.java") to part names. This is consumed by CreatePaperclipJar to tag
 * secondary patches with their part identifier in patches.list.
 */
@DisableCachingByDefault(because = "Lightweight scan of patch files")
abstract class ScanExtendPartsManifest : BaseTask() {

    // InputFiles tracks directory contents while allowing a configured directory to be absent.
    // InputDirectory would reject it before run() can emit the empty manifest.
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val extendPatchDir: DirectoryProperty

    @get:OutputFile
    abstract val outputManifest: RegularFileProperty

    override fun init() {
        super.init()
        outputManifest.set(layout.cache.resolve(paperTaskOutput("json")))
    }

    @TaskAction
    fun run() {
        val dir = extendPatchDir.orNull?.path ?: run {
            outputManifest.path.writeText("{}")
            return
        }
        if (!dir.exists() || !dir.isDirectory()) {
            outputManifest.path.writeText("{}")
            return
        }

        val mapping = mutableMapOf<String, String>()

        dir.useDirectoryEntries("*.patch") { patches ->
            for (patch in patches) {
                val part = extractPartFromPatch(patch) ?: continue
                val affectedFiles = extractAffectedFiles(patch)
                for (file in affectedFiles) {
                    mapping[file] = part
                }
            }
        }

        outputManifest.path.writeText(gson.toJson(mapping))

        if (mapping.isNotEmpty()) {
            logger.lifecycle("ExtendPartsManifest: ${mapping.size} file(s) mapped across ${mapping.values.distinct().size} part(s): ${mapping.values.distinct()}")
        }
    }

    /**
     * Extracts the part name from a patch file. Looks for @ExtendModule annotation in added lines,
     * or falls back to parsing the [ExtendModule] marker in the subject line.
     */
    private fun extractPartFromPatch(patch: Path): String? {
        var partFromAnnotation: String? = null
        var partFromSubject: String? = null

        patch.useLines { lines ->
            for (line in lines) {
                // Check Subject line for [ExtendModule] marker (fallback)
                if (line.startsWith("Subject: ") && partFromSubject == null) {
                    val subj = line.substring(9)
                    val marker = Regex("""\[extend\s*module\]\s*(?:.*?\bpart\s*=\s*"?(\w+)"?)?""", RegexOption.IGNORE_CASE)
                        .find(subj)
                    if (marker != null) {
                        partFromSubject = marker.groupValues[1].ifBlank { null }
                    }
                }
                // Check added lines for @ExtendModule(part = "xxx") annotation
                if (line.startsWith("+") && line.contains("@ExtendModule")) {
                    val annotation = Regex("""part\s*=\s*"([^"]+)"""").find(line)
                    if (annotation != null) {
                        partFromAnnotation = annotation.groupValues[1]
                    }
                }
            }
        }

        return partFromAnnotation ?: partFromSubject
    }

    /**
     * Extracts the list of affected source file paths from a patch.
     * Looks for lines like "+++ b/path/to/File.java" and strips the prefix.
     * Filters to only include Java source files (not resources).
     */
    private fun extractAffectedFiles(patch: Path): List<String> {
        val files = mutableListOf<String>()
        val prefix = "+++ b/"
        patch.useLines { lines ->
            for (line in lines) {
                if (line.startsWith(prefix)) {
                    val path = line.substring(prefix.length)
                    if (path.endsWith(".java")) {
                        files += path
                    }
                }
            }
        }
        return files
    }
}
