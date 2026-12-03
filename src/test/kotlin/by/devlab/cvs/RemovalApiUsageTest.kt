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
 * Capability vcs-registration, requirements "Plugin uses no VCS action API scheduled for removal", "Plugin does not
 * use the checkout method scheduled for removal" and "Plugin uses no UI or service lookup API scheduled for removal".
 *
 * Reads every class file of the plugin's compiled output (the code sources of the upstream Java classes and of the
 * plugin's Kotlin classes) and fails naming every class that uses a forbidden platform API: a class reference, a
 * method name, a method call or a declared method (see [Forbidden]).
 */
class RemovalApiUsageTest {

    @Test
    @DisplayName("No class references the VCS action context")
    fun noClassReferencesTheVcsActionContext() {
        assertNoUses(VCS_CONTEXT)
    }

    @Test
    @DisplayName("No class references the file-path factory holder")
    fun noClassReferencesTheFilePathFactoryHolder() {
        assertNoUses(VCS_CONTEXT_FACTORY_SERVICE)
    }

    @Test
    @DisplayName("The scan finds a planted reference")
    fun theScanFindsAPlantedReference() {
        // The platform's VcsContextWrapper implements VcsContext in 2026.1-2026.3. When a platform update removes it
        // together with VcsContext, use any other platform class that references a forbidden name.
        val resource = "com/intellij/openapi/vcs/actions/VcsContextWrapper.class"
        assertEquals(listOf(resource), offenders(mapOf(resource to platformClass(resource)), VCS_CONTEXT))
    }

    @Test
    @DisplayName("No class names the checkout method scheduled for removal")
    fun noClassNamesTheCheckoutMethodScheduledForRemoval() {
        assertNoUses(DO_CHECKOUT)
    }

    @Test
    @DisplayName("The scan finds a planted checkout call")
    fun theScanFindsAPlantedCheckoutCall() {
        // The platform's VcsCloneComponentStub calls CheckoutProvider.doCheckout in 2026.1-2026.3. When a platform
        // update removes it, use any other platform class file that calls doCheckout.
        val resource = "com/intellij/openapi/vcs/ui/VcsCloneComponentStub.class"
        assertEquals(listOf(resource), offenders(mapOf(resource to platformClass(resource)), DO_CHECKOUT))
    }

    @Test
    @DisplayName("No class uses the toolbar action button")
    fun noClassUsesTheToolbarActionButton() {
        assertNoUses(DUMB_AWARE_ACTION_BUTTON, ADD_EXTRA_ACTION_BUTTON)
    }

    @Test
    @DisplayName("No class installs a popup with the old handler")
    fun noClassInstallsAPopupWithTheOldHandler() {
        assertNoUses(INSTALL_POPUP_HANDLER)
    }

    @Test
    @DisplayName("No class passes a browse title and description")
    fun noClassPassesABrowseTitleAndDescription() {
        assertNoUses(BROWSE_TITLE_AND_DESCRIPTION)
    }

    @Test
    @DisplayName("No class creates a list renderer with the old factory")
    fun noClassCreatesAListRendererWithTheOldFactory() {
        assertNoUses(SIMPLE_LIST_CELL_RENDERER_CREATE)
    }

    @Test
    @DisplayName("No class declares the old wizard help method")
    fun noClassDeclaresTheOldWizardHelpMethod() {
        assertNoUses(GET_HELP_ID)
    }

    @Test
    @DisplayName("No class references the service manager")
    fun noClassReferencesTheServiceManager() {
        assertNoUses(SERVICE_MANAGER)
    }

    @Test
    @DisplayName("The scan finds every planted use")
    fun theScanFindsEveryPlantedUse() {
        val fixture = classFiles(codeSource(RemovalApiFixture::class.java)).filterKeys { it.startsWith(FIXTURE_PREFIX) }
        assertTrue(fixture.isNotEmpty(), "no class file of $FIXTURE_PREFIX found")
        val missed = UI_AND_SERVICE_LOOKUP.filter { entry -> offenders(fixture, entry).isEmpty() }
        assertTrue(
            missed.isEmpty(),
            "entries that found no planted use in ${fixture.keys.sorted()}:\n" + missed.joinToString("\n") { it.label },
        )
    }

    @Test
    @DisplayName("No class calls the coroutine runBlocking builder")
    fun noClassCallsTheCoroutineRunBlockingBuilder() {
        assertNoUses(RUN_BLOCKING)
    }

    @Test
    @DisplayName("The scan finds a planted runBlocking call")
    fun theScanFindsAPlantedRunBlockingCall() {
        val fixture = classFiles(codeSource(RemovalApiFixture::class.java)).filterKeys { it.startsWith(FIXTURE_PREFIX) }
        assertEquals(listOf("$FIXTURE_PREFIX.class"), offenders(fixture, RUN_BLOCKING))
    }

    private fun assertNoUses(vararg forbidden: Forbidden) {
        val classes = pluginClassFiles()
        assertTrue(
            "com/intellij/cvsSupport2/actions/AbstractAction.class" in classes,
            "the scan did not read AbstractAction.class; read ${classes.size} class files",
        )
        val failures = forbidden.mapNotNull { entry ->
            offenders(classes, entry).takeIf { it.isNotEmpty() }
                ?.let { "classes using ${entry.label}:\n" + it.joinToString("\n") }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    /** The class files of [classes] (path -> bytes) that use [forbidden], sorted by path. */
    private fun offenders(classes: Map<String, ByteArray>, forbidden: Forbidden): List<String> =
        classes.filterValues { forbidden in forbiddenIn(it) }.keys.sorted()

    private fun platformClass(resource: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "$resource not found" }.use { it.readAllBytes() }

    /** Class files (path inside the output -> bytes) of the code sources of the upstream and the Kotlin classes. */
    private fun pluginClassFiles(): Map<String, ByteArray> {
        val result = mutableMapOf<String, ByteArray>()
        listOf(AbstractAction::class.java, CheckoutCompletion::class.java).map(::codeSource).distinct()
            .forEach { result.putAll(classFiles(it)) }
        return result
    }

    /** Class files (path inside [source] -> bytes) of a directory or jar. */
    private fun classFiles(source: Path): Map<String, ByteArray> {
        val result = mutableMapOf<String, ByteArray>()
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

    /** A forbidden use of a platform API; [label] names it in failure messages. */
    sealed interface Forbidden {
        val label: String
    }

    /** A class reference: a `CONSTANT_Utf8` equal to the internal [name] or holding it as a descriptor (`L<name>;`). */
    data class ClassRef(val name: String) : Forbidden {
        override val label get() = "class $name"
    }

    /** A method name: a `CONSTANT_Utf8` exactly equal to [name] (a call or a declaration of any method so named). */
    data class MethodName(val name: String) : Forbidden {
        override val label get() = "method name $name"
    }

    /**
     * A method call: a `CONSTANT_Methodref` or `CONSTANT_InterfaceMethodref` named [name] whose descriptor starts with
     * [descriptorPrefix] and, when [owner] is given, whose class is [owner]. Owner-agnostic by default because javac
     * and kotlinc write the receiver's static type as the owner of an inherited method.
     */
    data class MemberRef(val name: String, val descriptorPrefix: String, val owner: String? = null) : Forbidden {
        override val label get() = "call ${owner?.let { "$it." } ?: ""}$name$descriptorPrefix"
    }

    /**
     * A call of any method of [owner] whose name starts with [namePrefix] (a `CONSTANT_Methodref` or
     * `CONSTANT_InterfaceMethodref`), whatever its descriptor: catches every overload and compiled variant.
     */
    data class CallPrefix(val owner: String, val namePrefix: String) : Forbidden {
        override val label get() = "call $owner.$namePrefix*"
    }

    /** A declared method: a `method_info` of the class named [name] with exactly [descriptor]. */
    data class DeclaredMethod(val name: String, val descriptor: String) : Forbidden {
        override val label get() = "declared method $name$descriptor"
    }

    companion object {
        private const val FIXTURE_PREFIX = "by/devlab/cvs/RemovalApiFixture"

        val VCS_CONTEXT = ClassRef("com/intellij/openapi/vcs/actions/VcsContext")
        val VCS_CONTEXT_FACTORY_SERVICE = ClassRef("com/intellij/openapi/vcs/actions/VcsContextFactory\$SERVICE")

        val DO_CHECKOUT = MethodName("doCheckout")

        val DUMB_AWARE_ACTION_BUTTON = ClassRef("com/intellij/ui/DumbAwareActionButton")
        val ADD_EXTRA_ACTION_BUTTON = MemberRef("addExtraAction", "(Lcom/intellij/ui/AnActionButton;)")
        val INSTALL_POPUP_HANDLER = MemberRef("installPopupHandler", "(Ljavax/swing/JComponent;")
        val BROWSE_TITLE_AND_DESCRIPTION = MemberRef(
            "addBrowseFolderListener",
            "(Ljava/lang/String;Ljava/lang/String;Lcom/intellij/openapi/project/Project;" +
                "Lcom/intellij/openapi/fileChooser/FileChooserDescriptor;",
        )
        val SIMPLE_LIST_CELL_RENDERER_CREATE = MemberRef("create", "", owner = "com/intellij/ui/SimpleListCellRenderer")
        val GET_HELP_ID = DeclaredMethod("getHelpID", "()Ljava/lang/String;")
        val SERVICE_MANAGER = ClassRef("com/intellij/openapi/components/ServiceManager")

        /** The entries of "Plugin uses no UI or service lookup API scheduled for removal", proven by the fixture. */
        val UI_AND_SERVICE_LOOKUP: List<Forbidden> = listOf(
            DUMB_AWARE_ACTION_BUTTON, ADD_EXTRA_ACTION_BUTTON, INSTALL_POPUP_HANDLER, BROWSE_TITLE_AND_DESCRIPTION,
            SIMPLE_LIST_CELL_RENDERER_CREATE, GET_HELP_ID, SERVICE_MANAGER,
        )

        /**
         * kotlinx `runBlocking`: compiled against the coroutines library of 2026.3 it calls `runBlockingK`, which the
         * coroutines library of 2026.1 and 2026.2 lacks (verify-plugin-runblocking).
         */
        val RUN_BLOCKING = CallPrefix("kotlinx/coroutines/BuildersKt", "runBlocking")

        /** Every use no plugin class may make; follow-up changes add theirs. */
        val FORBIDDEN: List<Forbidden> =
            listOf(VCS_CONTEXT, VCS_CONTEXT_FACTORY_SERVICE, DO_CHECKOUT) + UI_AND_SERVICE_LOOKUP + RUN_BLOCKING

        /** The [FORBIDDEN] entries that a class file uses. */
        fun forbiddenIn(classFile: ByteArray): Set<Forbidden> {
            val contents = ClassFileContents.read(classFile)
            return FORBIDDEN.filter { entry ->
                when (entry) {
                    is ClassRef -> contents.strings.any { it == entry.name || it.contains("L${entry.name};") }
                    is MethodName -> entry.name in contents.strings
                    is MemberRef -> contents.calls.any { call ->
                        call.name == entry.name && call.descriptor.startsWith(entry.descriptorPrefix) &&
                            (entry.owner == null || call.owner == entry.owner)
                    }
                    is CallPrefix -> contents.calls.any { it.owner == entry.owner && it.name.startsWith(entry.namePrefix) }
                    is DeclaredMethod ->
                        contents.methods.any { it.name == entry.name && it.descriptor == entry.descriptor }
                }
            }.toSet()
        }
    }

    /** A method as named in a class file: its class (for a call), name and descriptor. */
    private data class Method(val owner: String?, val name: String, val descriptor: String)

    /**
     * What the scan reads from a class file (JVMS 4.1, 4.4, 4.6): the `CONSTANT_Utf8` strings of the constant pool,
     * the methods it calls (method and interface-method refs) and the methods it declares.
     */
    private class ClassFileContents(val strings: List<String>, val calls: List<Method>, val methods: List<Method>) {
        companion object {
            fun read(classFile: ByteArray): ClassFileContents {
                val input = DataInputStream(ByteArrayInputStream(classFile))
                check(input.readInt() == 0xCAFEBABE.toInt()) { "not a class file" }
                input.readUnsignedShort() // minor version
                input.readUnsignedShort() // major version
                val count = input.readUnsignedShort()
                val utf8 = arrayOfNulls<String>(count)
                val classNames = IntArray(count) // Class -> name index
                val nameAndTypes = arrayOfNulls<Pair<Int, Int>>(count) // NameAndType -> name, descriptor indexes
                val refs = mutableListOf<Pair<Int, Int>>() // method refs -> class, name-and-type indexes
                var index = 1
                while (index < count) {
                    when (val tag = input.readUnsignedByte()) {
                        1 -> utf8[index] = input.readUTF()
                        7 -> classNames[index] = input.readUnsignedShort()
                        12 -> nameAndTypes[index] = input.readUnsignedShort() to input.readUnsignedShort()
                        10, 11 -> refs += input.readUnsignedShort() to input.readUnsignedShort()
                        8, 16, 19, 20 -> input.skipNBytes(2)
                        15 -> input.skipNBytes(3)
                        3, 4, 9, 17, 18 -> input.skipNBytes(4)
                        5, 6 -> { input.skipNBytes(8); index++ }
                        else -> error("unknown constant pool tag $tag at index $index")
                    }
                    index++
                }
                val calls = refs.map { (classIndex, nameAndTypeIndex) ->
                    val (name, descriptor) = checkNotNull(nameAndTypes[nameAndTypeIndex])
                    Method(utf8[classNames[classIndex]], utf8[name]!!, utf8[descriptor]!!)
                }
                input.skipNBytes(6) // access flags, this class, super class
                input.skipNBytes(2L * input.readUnsignedShort()) // interfaces
                readMembers(input, utf8) // fields
                val methods = readMembers(input, utf8)
                return ClassFileContents(utf8.filterNotNull(), calls, methods)
            }

            /** Reads a fields or methods table, returning each member's name and descriptor. */
            private fun readMembers(input: DataInputStream, utf8: Array<String?>): List<Method> =
                List(input.readUnsignedShort()) {
                    input.readUnsignedShort() // access flags
                    val member = Method(null, utf8[input.readUnsignedShort()]!!, utf8[input.readUnsignedShort()]!!)
                    repeat(input.readUnsignedShort()) {
                        input.readUnsignedShort() // attribute name
                        input.skipNBytes(input.readInt().toLong() and 0xFFFFFFFFL)
                    }
                    member
                }
        }
    }
}
