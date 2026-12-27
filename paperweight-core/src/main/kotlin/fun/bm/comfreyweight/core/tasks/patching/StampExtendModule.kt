package `fun`.bm.comfreyweight.core.tasks.patching

import io.papermc.paperweight.tasks.BaseTask
import io.papermc.paperweight.util.*
import `fun`.bm.comfreyweight.core.config.ImportConfig
import java.nio.file.Path
import kotlin.io.path.*
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Stamps `@ExtendModule(module = "...", part = "...")` onto classes newly added by ExtendModule
 * patches so each extension slice is self-describing for the clip's disablePart handling.
 *
 * The part comes from the patch (an `@ExtendModule(part = "x")` line, or a `part=x` subject
 * marker); the module is resolved from the comfreyweight.conf `[extend]` section
 * (`<part> = <module>`). Idempotent: files that already carry the annotation are left untouched.
 */
@DisableCachingByDefault(because = "Edits repository sources based on patch content")
abstract class StampExtendModule : BaseTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceDir: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val extendPatchDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    @get:Optional
    abstract val importConfig: RegularFileProperty

    @get:Input
    abstract val annotationImport: Property<String>

    override fun init() {
        super.init()
        annotationImport.convention("fun.bm.morninggloryclip.annotation.ExtendModule")
    }

    @TaskAction
    fun run() {
        val extend = extendPatchDir.orNull?.path ?: return
        if (!extend.exists() || !extend.isDirectory()) return
        val source = sourceDir.path
        val config = importConfig.pathOrNull?.let { ImportConfig.parse(it) } ?: ImportConfig.EMPTY

        var stamped = 0
        extend.useDirectoryEntries("*.patch") { patches ->
            for (patch in patches) {
                val part = extractPart(patch) ?: continue
                val module = config.moduleFor(part) ?: continue
                for (rel in newJavaFiles(patch)) {
                    val file = source.resolve(rel)
                    if (file.isRegularFile() && stampFile(file, module, part)) stamped++
                }
            }
        }
        if (stamped > 0) {
            logger.lifecycle("Stamped @ExtendModule on $stamped newly-added class(es)")
        }
    }

    private fun extractPart(patch: Path): String? {
        var fromAnnotation: String? = null
        var fromSubject: String? = null
        patch.useLines { lines ->
            for (line in lines) {
                if (line.startsWith("Subject: ") && fromSubject == null) {
                    Regex("""part\s*=\s*"?(\w+)""", RegexOption.IGNORE_CASE).find(line)
                        ?.let { fromSubject = it.groupValues[1] }
                }
                if (line.startsWith("+") && line.contains("@ExtendModule")) {
                    Regex("""part\s*=\s*"([^"]+)"""").find(line)?.let { fromAnnotation = it.groupValues[1] }
                }
            }
        }
        return fromAnnotation ?: fromSubject
    }

    private fun newJavaFiles(patch: Path): List<String> {
        val result = mutableListOf<String>()
        var pendingNew = false
        patch.useLines { lines ->
            for (line in lines) {
                when {
                    line.startsWith("new file mode") -> pendingNew = true
                    line.startsWith("+++ b/") -> {
                        val path = line.substring(6)
                        if (pendingNew && path.endsWith(".java")) result += path
                        pendingNew = false
                    }
                    line.startsWith("diff --git") -> pendingNew = false
                }
            }
        }
        return result
    }

    private fun stampFile(file: Path, module: String, part: String): Boolean =
        stampExtendModuleAnnotation(file, module, part, annotationImport.get())
}

internal val EXTEND_MODULE_TYPE_DECL = Regex("""\b(class|interface|enum|record)\b""")

/**
 * Inserts `@ExtendModule(module = "...", part = "...")` (and its import) directly above the first
 * top-level type declaration. Idempotent; returns true if the file changed.
 */
internal fun stampExtendModuleAnnotation(file: Path, module: String, part: String, importFqn: String): Boolean {
    val lines = file.readLines()
    if (lines.any { it.trimStart().startsWith("@ExtendModule") }) return false

    val annotation = "@ExtendModule(module = \"$module\", part = \"$part\")"
    val importLine = "import $importFqn;"

    // Insert the import directly below `package` (followed by one blank line). This is the exact layout
    // the tracked feature patches in the extension repos were authored against, so keeping it stable is
    // what lets every patch in patchDir apply on top of the weight commit without context drift.
    val pkgIdx = lines.indexOfFirst { it.trimStart().startsWith("package ") }
    val insertImportAt = if (pkgIdx >= 0) pkgIdx + 1 else 0
    val typeIdx = lines.indexOfFirst { it == it.trimStart() && EXTEND_MODULE_TYPE_DECL.containsMatchIn(it) }

    val needsImport = lines.none { it.trim() == importLine }
    val updated = ArrayList<String>(lines.size + 2)
    for ((i, line) in lines.withIndex()) {
        if (needsImport && i == insertImportAt) { updated.add(importLine); updated.add("") }
        if (typeIdx >= 0 && i == typeIdx) updated.add(annotation)
        updated.add(line)
    }
    file.writeText(updated.joinToString("\n") + "\n")
    return true
}
