package by.devlab.cvs

import by.devlab.cvs.checkout.CheckoutCompletion
import com.intellij.cvsSupport2.actions.AbstractAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes

/**
 * Capability vcs-registration, requirements "Plugin uses no VCS action API scheduled for removal" and "Plugin does not
 * use the checkout method scheduled for removal".
 *
 * Reads the constant pool of every class file of the plugin's compiled output (the code sources of the upstream Java
 * classes and of the plugin's Kotlin classes) and fails naming every class that references a forbidden platform API.
 */
class RemovalApiUsageTest {

    @Test
    @DisplayName("No class references the VCS action context")
    fun noClassReferencesTheVcsActionContext() {
        assertNoReferences(VCS_CONTEXT)
    }

    @Test
    @DisplayName("No class references the file-path factory holder")
    fun noClassReferencesTheFilePathFactoryHolder() {
        assertNoReferences(VCS_CONTEXT_FACTORY_SERVICE)
    }

    @Test
    @DisplayName("The scan finds a planted reference")
    fun theScanFindsAPlantedReference() {
        // The platform's VcsContextWrapper implements VcsContext in 2026.1-2026.3. When a platform update removes it
        // together with VcsContext, use any other platform class that references a forbidden name.
        val resource = "com/intellij/openapi/vcs/actions/VcsContextWrapper.class"
        val bytes = checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "$resource not found" }.use { it.readAllBytes() }
        assertEquals(listOf(resource), offenders(mapOf(resource to bytes), VCS_CONTEXT))
    }

    @Test
    @DisplayName("No class names the checkout method scheduled for removal")
    fun noClassNamesTheCheckoutMethodScheduledForRemoval() {
        assertNoReferences(DO_CHECKOUT)
    }

    @Test
    @DisplayName("The scan finds a planted checkout call")
    fun theScanFindsAPlantedCheckoutCall() {
        // The platform's VcsCloneComponentStub calls CheckoutProvider.doCheckout in 2026.1-2026.3. When a platform
        // update removes it, use any other platform class file that calls doCheckout.
        val resource = "com/intellij/openapi/vcs/ui/VcsCloneComponentStub.class"
        val bytes = checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "$resource not found" }.use { it.readAllBytes() }
        assertEquals(listOf(resource), offenders(mapOf(resource to bytes), DO_CHECKOUT))
    }

    private fun assertNoReferences(forbidden: String) {
        val classes = pluginClassFiles()
        assertTrue(
            "com/intellij/cvsSupport2/actions/AbstractAction.class" in classes,
            "the scan did not read AbstractAction.class; read ${classes.size} class files",
        )
        val offenders = offenders(classes, forbidden)
        assertTrue(offenders.isEmpty(), "classes referencing $forbidden:\n" + offenders.joinToString("\n"))
    }

    /** The class files of [classes] (path -> bytes) that reference [forbidden], sorted by path. */
    private fun offenders(classes: Map<String, ByteArray>, forbidden: String): List<String> =
        classes.filterValues { forbidden in forbiddenNamesIn(it) }.keys.sorted()

    /** Class files (path inside the output -> bytes) of the code sources of the upstream and the Kotlin classes. */
    private fun pluginClassFiles(): Map<String, ByteArray> {
        val sources = listOf(AbstractAction::class.java, CheckoutCompletion::class.java).map(::codeSource).distinct()
        val result = mutableMapOf<String, ByteArray>()
        for (source in sources) {
            if (source.isDirectory()) {
                Files.walk(source).use { paths ->
                    paths.filter { it.extension == "class" }.forEach {
                        result[source.relativize(it).toString().replace('\\', '/')] = it.readBytes()
                    }
                }
            } else {
                JarFile(source.toFile()).use { jar ->
                    jar.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { entry ->
                        result[entry.name] = jar.getInputStream(entry).use { it.readAllBytes() }
                    }
                }
            }
        }
        return result
    }

    /**
     * The directory or jar a class was loaded from, found from its class-file resource (the test class loader gives
     * the plugin's classes no protection-domain code source).
     */
    private fun codeSource(type: Class<*>): Path {
        val name = type.name.replace('.', '/') + ".class"
        val url = checkNotNull(type.classLoader.getResource(name)) { "$name not found" }
        return when (url.protocol) {
            "file" -> generateSequence(Path.of(url.toURI())) { it.parent }.drop(name.count { it == '/' } + 1).first()
            "jar" -> Path.of(URI(url.path.substringBefore("!/")))
            else -> error("unexpected location of $name: $url")
        }
    }

    companion object {
        const val VCS_CONTEXT = "com/intellij/openapi/vcs/actions/VcsContext"
        const val VCS_CONTEXT_FACTORY_SERVICE = "com/intellij/openapi/vcs/actions/VcsContextFactory\$SERVICE"

        const val DO_CHECKOUT = "doCheckout"

        /** Internal names no plugin class may reference; follow-up changes add theirs. */
        val FORBIDDEN = listOf(VCS_CONTEXT, VCS_CONTEXT_FACTORY_SERVICE)

        /** Method names no plugin class may name, matched only by exact equality with a `CONSTANT_Utf8` entry. */
        val FORBIDDEN_METHODS = listOf(DO_CHECKOUT)

        /**
         * The forbidden internal names that a `CONSTANT_Utf8` entry of the class file equals or holds as a descriptor,
         * and the forbidden method names that an entry equals.
         */
        fun forbiddenNamesIn(classFile: ByteArray): Set<String> {
            val strings = utf8Constants(classFile)
            val types = FORBIDDEN.filter { name -> strings.any { it == name || it.contains("L$name;") } }
            val methods = FORBIDDEN_METHODS.filter { it in strings }
            return (types + methods).toSet()
        }

        /** The `CONSTANT_Utf8` entries of a class file's constant pool (JVMS 4.4). */
        private fun utf8Constants(classFile: ByteArray): List<String> {
            val input = DataInputStream(ByteArrayInputStream(classFile))
            check(input.readInt() == 0xCAFEBABE.toInt()) { "not a class file" }
            input.readUnsignedShort() // minor version
            input.readUnsignedShort() // major version
            val count = input.readUnsignedShort()
            val result = mutableListOf<String>()
            var index = 1
            while (index < count) {
                when (val tag = input.readUnsignedByte()) {
                    1 -> result += input.readUTF()
                    7, 8, 16, 19, 20 -> input.skipNBytes(2)
                    15 -> input.skipNBytes(3)
                    3, 4, 9, 10, 11, 12, 17, 18 -> input.skipNBytes(4)
                    5, 6 -> { input.skipNBytes(8); index++ }
                    else -> error("unknown constant pool tag $tag at index $index")
                }
                index++
            }
            return result
        }
    }
}
