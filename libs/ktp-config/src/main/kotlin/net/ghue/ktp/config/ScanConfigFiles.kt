package net.ghue.ktp.config

import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.zip.ZipFile
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

/** The defaults ktp-config itself ships, so their absence proves the listing missed something. */
private const val OWN_DEFAULTS = "9.config.conf"

private const val VERSIONS_DIR = "META-INF/versions/"

/** Finds all the config files across the classpath by listing each `ktp/` directory. */
fun scanConfigFiles(): List<ConfigFile> =
    // The context loader sees the app; KTP's own loader covers a context loader that does not.
    scanConfigFilesIn(
        *listOfNotNull(
                Thread.currentThread().contextClassLoader,
                ConfigFile::class.java.classLoader,
            )
            .distinct()
            .toTypedArray()
    )

internal fun scanConfigFilesIn(vararg classLoaders: ClassLoader): List<ConfigFile> {
    val files =
        classLoaders
            .asSequence()
            .flatMap { it.getResources(KtpConfig.CONFIG_FILE_DIR).asSequence() }
            .distinctBy { it.toString() }
            .flatMap { dir -> listConfigDir(dir) }
            .distinctBy { it.resourceUri }
            .toList()
            .sorted()
    checkOwnDefaultsListed(classLoaders, files)
    return files
}

private fun listConfigDir(dir: URL): List<ConfigFile> =
    try {
        when (dir.protocol) {
            "file" -> listFileDir(Path.of(dir.toURI()))
            "jar" -> listJarDir(dir)
            else -> error("only file directories and jars are supported")
        }
    } catch (ex: Exception) {
        throw IllegalStateException("Cannot list KTP config files in $dir: ${ex.message}", ex)
    }

private fun listFileDir(dir: Path): List<ConfigFile> {
    check(dir.isDirectory()) { "not a directory" }
    // A case-insensitive file system also matches KTP/, which a deployed jar would not.
    val realName = dir.toRealPath().name
    check(realName == KtpConfig.CONFIG_FILE_DIR) { "directory is named $realName" }
    return Files.list(dir).use { paths ->
        paths
            .filter { it.isRegularFile() && isConfigFileName(it.name) }
            .map { ConfigFile.create(it.toUri().toString(), it.readText()) }
            .toList()
    }
}

private fun listJarDir(dir: URL): List<ConfigFile> {
    // A jar URL is the jar's own URL, "!/" and the entry; the jar's path may hold "!/" too.
    check(dir.path.substringAfterLast("!/").trimEnd('/') == KtpConfig.CONFIG_FILE_DIR) {
        "only a jar on the file system with ${KtpConfig.CONFIG_FILE_DIR}/ at its root is supported"
    }
    // Path.of handles UNC hosts, which JarURLConnection does not.
    val jarPath = Path.of(URI(dir.path.substringBeforeLast("!/")))
    val jarUri = jarPath.toUri().toASCIIString()
    val prefix = "${KtpConfig.CONFIG_FILE_DIR}/"
    val runtime = JarFile.runtimeVersion()
    // A second JarFile on the same file shares the class loader's parsed central directory.
    return JarFile(jarPath.toFile(), true, ZipFile.OPEN_READ, runtime).use { jar ->
        check(jar.getJarEntry(KtpConfig.CONFIG_FILE_DIR)?.isDirectory == true) {
            "${KtpConfig.CONFIG_FILE_DIR} is not a directory"
        }
        jar.entries()
            .asSequence()
            .mapNotNull { entry -> baseName(entry.name, jar.isMultiRelease, runtime.feature()) }
            .filter { it.startsWith(prefix) && isConfigFileName(it.substring(prefix.length)) }
            // Shadow's INCLUDE duplicates strategy can repeat a name, and a name reads one entry.
            .distinct()
            .map { name ->
                // A multi-release jar returns the entry for this runtime, as the class loader does.
                val text = jar.getInputStream(jar.getJarEntry(name)).use { it.readBytes() }
                val entryUri = URI(null, null, name, null).toASCIIString()
                ConfigFile.create("jar:$jarUri!/$entryUri", text.decodeToString())
            }
            .toList()
    }
}

/** The name the class loader serves [name] under, or null for a newer release's entry. */
private fun baseName(name: String, multiRelease: Boolean, runtimeFeature: Int): String? {
    if (!multiRelease || !name.startsWith(VERSIONS_DIR)) {
        return name
    }
    val versioned = name.substring(VERSIONS_DIR.length)
    val version = versioned.substringBefore('/').toIntOrNull() ?: return null
    return versioned.substringAfter('/').takeIf { version <= runtimeFeature }
}

// Only files directly in ktp/: config never lives in nested directories.
private fun isConfigFileName(name: String): Boolean =
    '/' !in name && name.endsWith(".${KtpConfig.CONFIG_FILE_EXT}")

/** Fails startup when the listing missed a jar or no class loader can see ktp-config. */
private fun checkOwnDefaultsListed(classLoaders: Array<out ClassLoader>, files: List<ConfigFile>) {
    if (files.any { it.fileName == OWN_DEFAULTS }) {
        return
    }
    val path = "${KtpConfig.CONFIG_FILE_DIR}/$OWN_DEFAULTS"
    // An exact lookup needs no directory entry, so it finds what the listing could not.
    val missed = classLoaders.firstNotNullOfOrNull { it.getResource(path) }
    val listed = files.map { it.resourceUri }
    if (missed == null) {
        error(
            "No KTP config: ${classLoaders.toList()} cannot see $path, which ktp-config ships. " +
                "Listed: $listed"
        )
    }
    error(
        "KTP config listing missed $missed; its jar likely has no " +
            "${KtpConfig.CONFIG_FILE_DIR}/ directory entry. Listed: $listed"
    )
}
