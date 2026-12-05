package `fun`.bm.comfreyweight.tasks

import io.papermc.paperweight.tasks.CreatePaperclipJar
import io.papermc.paperweight.tasks.TaskTest

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.sigpipe.jbsdiff.Patch
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.*
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.gradle.api.Action
import org.gradle.kotlin.dsl.register
import org.gradle.workers.WorkQueue
import org.gradle.workers.WorkerExecutor
import org.junit.jupiter.api.io.TempDir

class CreatePaperclipJarTest : TaskTest() {

    @Test
    fun `staged patches with identical entry names reconstruct both base and full`(@TempDir tempDir: Path) {
        val project = setupProject(tempDir.resolve("project").createDirectories())
        project.pluginManager.apply("java")
        val task = project.tasks.register<CreatePaperclipJar>("createClip").get()
        val workers = mockk<WorkerExecutor>()
        val queue = mockk<WorkQueue>()
        mockkObject(task)
        every { task.workerExecutor } returns workers
        every { workers.processIsolation(any()) } returns queue
        every { queue.await() } returns Unit
        // Only worker scheduling is replaced. Execute the production Diff action with real
        // Gradle-managed parameters so patch bytes and task output are exercised end to end.
        every { queue.submit(CreatePaperclipJar.PaperclipAction::class.java, any()) } answers {
            val parameters = project.objects.newInstance(CreatePaperclipJar.PaperclipParameters::class.java)
            secondArg<Action<CreatePaperclipJar.PaperclipParameters>>().execute(parameters)
            object : CreatePaperclipJar.PaperclipAction() {
                override fun getParameters() = parameters
            }.execute()
        }

        task.originalBundlerJar.set(bundler(tempDir, "vanilla", "vanilla server", "vanilla library").toFile())
        task.baseBundlerJar.set(bundler(tempDir, "base", "base server", "base library").toFile())
        task.bundlerJar.set(bundler(tempDir, "full", "full server with carpet", "full library with carpet").toFile())
        task.libraryChangesJson.set(tempDir.resolve("changes.json").apply { writeText("[]") }.toFile())
        task.moduleManifest.set(tempDir.resolve("modules.json").apply {
            writeText("""{"test-version":"carpet","example:library:1":"carpet"}""")
        }.toFile())
        task.mcVersion.set("test")
        task.rootProjectName.set("test")

        val output = tempDir.resolve("output").createDirectories()
        task.run(output)
        val patches = output.resolve("META-INF/patches.list").readLines().map { it.split('\t') }
        assertEquals(4, patches.size)
        assertEquals(4, patches.map { "${it[0]}/${it[5]}" }.distinct().size, "Each stage needs its own patch resource")
        assertEquals(listOf("", "", "carpet", "carpet"), patches.map { it.getOrElse(7) { "" } })

        val content = mutableMapOf(
            "versions" to "vanilla server".toByteArray(),
            "libraries" to "vanilla library".toByteArray()
        )
        val expected = listOf("base server", "base library", "full server with carpet", "full library with carpet")
        for ((index, entry) in patches.withIndex()) {
            val input = content.getValue(entry[0])
            val patch = output.resolve("META-INF/${entry[0]}/${entry[5]}").readBytes()
            assertEquals(sha256(input), entry[1])
            assertEquals(sha256(patch), entry[2])
            val patched = ByteArrayOutputStream().use {
                Patch.patch(input, patch, it)
                it.toByteArray()
            }
            assertContentEquals(expected[index].toByteArray(), patched)
            assertEquals(sha256(patched), entry[3])
            content[entry[0]] = patched
        }
        assertFalse(output.resolve("META-INF/versions/test/server.jar").exists())
        assertFalse(output.resolve("META-INF/libraries/example/library/1/library.jar").exists())
    }

    private fun bundler(root: Path, name: String, server: String, library: String): Path {
        val entries = mapOf(
            "META-INF/versions.list" to "${sha256(server.toByteArray())}\ttest-version\ttest/server.jar\n",
            "META-INF/libraries.list" to "${sha256(library.toByteArray())}\texample:library:1\texample/library/1/library.jar\n",
            "META-INF/versions/test/server.jar" to server,
            "META-INF/libraries/example/library/1/library.jar" to library
        )
        return root.resolve("$name.jar").also { jar ->
            ZipOutputStream(jar.outputStream()).use { zip ->
                for ((path, text) in entries) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
