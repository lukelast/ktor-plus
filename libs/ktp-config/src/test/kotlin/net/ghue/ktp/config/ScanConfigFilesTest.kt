package net.ghue.ktp.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import java.net.URI
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.Collections
import java.util.Enumeration
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.outputStream
import kotlin.io.path.writeText

class ScanConfigFilesTest :
    StringSpec({
        val expectedFileNames =
            listOf(
                    "0.a.dev",
                    "0.a.test",
                    "0",
                    "1.a.a",
                    "1.b.a",
                    "1.b.b",
                    "1.a",
                    "1.b",
                    "2.a",
                    "9.config",
                )
                .map { "$it.conf" }

        "scanConfigFiles sorts files" {
            val files = scanConfigFiles()
            files.map { it.fileName }.shouldContainExactly(expectedFileNames)
        }

        "appliesTo filters by environment name" {
            val files = scanConfigFiles()
            val expected =
                listOf("0", "1.a.a", "1.b.a", "1.a", "1.b", "2.a", "9.config").map { "$it.conf" }

            files
                .filter { it.appliesTo(Env("a")) }
                .map { it.fileName }
                .shouldContainExactly(expected)
        }

        "lists config files directly in ktp/ of jars and directories, ignoring the rest" {
            val root = tempdir().toPath()
            val jar =
                writeJar(
                    root.resolve("app.jar"),
                    "ktp/" to "",
                    "ktp/9.config.conf" to "a = 1",
                    "ktp/nested/6.nested.conf" to "b = 1",
                    "ktp/notes.txt" to "c",
                    "other/7.other.conf" to "d = 1",
                )
            val dir = root.resolve("classes")
            dir.resolve("ktp/nested").createDirectories()
            dir.resolve("ktp/0.local.conf").writeText("e = 1")
            dir.resolve("ktp/nested/8.deep.conf").writeText("f = 1")
            dir.resolve("ktp/readme.md").writeText("g")

            val files = isolatedLoader(jar, dir).use { scanConfigFilesIn(it) }

            files.map { it.fileName } shouldBe listOf("0.local.conf", "9.config.conf")
            files[0].resourceUri shouldStartWith "file:"
            files[0].text shouldBe "e = 1"
            files[1].resourceUri shouldStartWith "jar:file:"
            files[1].text shouldBe "a = 1"
        }

        "lists jars and directories whose paths hold spaces, non-ASCII characters and !" {
            val root = tempdir().toPath().resolve("ktp scan é ü 雪 bang!").createDirectories()
            val jar =
                writeJar(root.resolve("my app é.jar"), "ktp/" to "", "ktp/9.config.conf" to "")
            val dir = root.resolve("class es ü")
            dir.resolve("ktp").createDirectories()
            dir.resolve("ktp/0.local.conf").writeText("")

            val files = isolatedLoader(jar, dir).use { scanConfigFilesIn(it) }

            files.map { it.fileName } shouldBe listOf("0.local.conf", "9.config.conf")
            files.forEach { URI(it.resourceUri) }
        }

        "reads a multi-release jar's entries for this runtime, as the class loader does" {
            val jar =
                writeJar(
                    tempdir().toPath().resolve("app.jar"),
                    "ktp/" to "",
                    "ktp/9.config.conf" to "a = base",
                    "META-INF/versions/9/ktp/9.config.conf" to "a = versioned",
                    "META-INF/versions/9/ktp/5.extra.conf" to "b = 1",
                    "META-INF/versions/9999/ktp/4.future.conf" to "c = 1",
                    multiRelease = true,
                )

            val files = isolatedLoader(jar).use { scanConfigFilesIn(it) }

            files.map { it.fileName } shouldBe listOf("5.extra.conf", "9.config.conf")
            files[1].text shouldBe "a = versioned"
        }

        "lists the loaders a context loader cannot see" {
            val root = tempdir().toPath()
            val defaults =
                writeJar(root.resolve("ktp.jar"), "ktp/" to "", "ktp/9.config.conf" to "")
            val app = writeJar(root.resolve("app.jar"), "ktp/" to "", "ktp/5.app.conf" to "")

            val files =
                isolatedLoader(defaults).use { ktp ->
                    isolatedLoader(app).use { context -> scanConfigFilesIn(context, ktp) }
                }

            files.map { it.fileName } shouldBe listOf("5.app.conf", "9.config.conf")
        }

        "fails when a jar holds config but no ktp/ directory entry" {
            val jar = writeJar(tempdir().toPath().resolve("app.jar"), "ktp/9.config.conf" to "")

            val ex =
                shouldThrow<IllegalStateException> {
                    isolatedLoader(jar).use { scanConfigFilesIn(it) }
                }

            ex.message shouldContain "listing missed jar:file:"
            ex.message shouldContain "no ktp/ directory entry"
        }

        "fails when no config is visible at all" {
            val ex =
                shouldThrow<IllegalStateException> {
                    isolatedLoader().use { scanConfigFilesIn(it) }
                }

            ex.message shouldContain "No KTP config"
        }

        "fails on a jar whose ktp entry is a file" {
            val jar =
                writeJar(
                    tempdir().toPath().resolve("app.jar"),
                    "ktp" to "",
                    "ktp/9.config.conf" to "",
                )

            val ex =
                shouldThrow<IllegalStateException> {
                    isolatedLoader(jar).use { scanConfigFilesIn(it) }
                }

            ex.message shouldContain "ktp is not a directory"
        }

        "ignores or rejects a KTP directory, never loads it" {
            val root = tempdir().toPath()
            val defaults =
                writeJar(root.resolve("ktp.jar"), "ktp/" to "", "ktp/9.config.conf" to "")
            val dir = root.resolve("classes")
            dir.resolve("KTP").createDirectories()
            dir.resolve("KTP/1.upper.conf").writeText("")

            val result = runCatching { isolatedLoader(defaults, dir).use { scanConfigFilesIn(it) } }

            if (dir.resolve("ktp").exists()) {
                result.exceptionOrNull()?.message shouldContain "directory is named KTP"
            } else {
                result.getOrThrow().map { it.fileName } shouldBe listOf("9.config.conf")
            }
        }

        "fails on a ktp resource that is neither a directory nor in a jar" {
            val loader = FixedResourcesLoader(URL("https://example.com/ktp"))

            val ex = shouldThrow<IllegalStateException> { scanConfigFilesIn(loader) }

            ex.message shouldContain "Cannot list KTP config files in https://example.com/ktp"
        }

        "fails on a ktp file resource that is not a directory" {
            val file = tempdir().toPath().resolve("ktp")
            file.writeText("")
            val loader = FixedResourcesLoader(file.toUri().toURL())

            val ex = shouldThrow<IllegalStateException> { scanConfigFilesIn(loader) }

            ex.message shouldContain "not a directory"
        }
    })

private fun writeJar(
    path: Path,
    vararg entries: Pair<String, String>,
    multiRelease: Boolean = false,
): Path {
    val manifest = Manifest()
    manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
    if (multiRelease) {
        manifest.mainAttributes[Attributes.Name.MULTI_RELEASE] = "true"
    }
    JarOutputStream(path.outputStream(), manifest).use { out ->
        for ((name, text) in entries) {
            out.putNextEntry(JarEntry(name))
            out.write(text.toByteArray())
            out.closeEntry()
        }
    }
    return path
}

// No parent, so the test classpath's own ktp/ files stay out of view.
private fun isolatedLoader(vararg paths: Path) =
    URLClassLoader(paths.map { it.toUri().toURL() }.toTypedArray(), null)

private class FixedResourcesLoader(private val ktpDir: URL) : ClassLoader(null) {
    override fun getResources(name: String): Enumeration<URL> =
        Collections.enumeration(listOf(ktpDir))
}
