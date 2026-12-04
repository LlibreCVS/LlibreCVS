package by.devlab

import com.intellij.CvsBundle
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.testFramework.junit5.TestApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The packaged plugin jar: OpenCVS's resources are in it, its sources are not, and the licenses travel with it
 * (design decision 16).
 */
@TestApplication
class PackagingTest {

    @Test
    @DisplayName("Resource bundles resolve at runtime")
    fun resourceBundlesResolveAtRuntime() {
        assertEquals("Commit Transaction", CvsBundle.message("operation.name.commit.changes"))
    }

    @Test
    @DisplayName("Bundles from the source trees are packaged")
    fun bundlesFromTheSourceTreesArePackaged() {
        val entries = jarEntries()

        assertTrue("messages/JavaCvsSrcBundle.properties" in entries)
        assertTrue("messages/SmartCvsSrcBundle.properties" in entries)
    }

    @Test
    @DisplayName("Jar contains no Java sources")
    fun jarContainsNoJavaSources() {
        assertEquals(emptyList<String>(), jarEntries().filter { it.endsWith(".java") })
    }

    @Test
    @DisplayName("Jar carries the notice and the licenses")
    fun jarCarriesTheNoticeAndTheLicenses() {
        val entries = jarEntries()

        for (name in listOf(
            "META-INF/NOTICE",
            "META-INF/LICENSE",
            "META-INF/sun-public-license.txt",
            "META-INF/trilead-ssh2-LICENSE.txt",
        )) {
            assertTrue(name in entries, "$name missing")
        }
    }

    @Test
    @DisplayName("Action sits in the Repository toolbar and menu")
    fun actionSitsInTheRepositoryToolbarAndMenu() {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(InputSource(StringReader(jarEntry("META-INF/plugin.xml")))).documentElement
        assertEquals("idea-plugin", root.tagName)
        // Only children of the root count: the platform ignores anything nested deeper.
        val actions = root.children("actions").flatMap { it.children("action") }
        val action = actions.singleOrNull { it.getAttribute("id") == "LibreCVS.PutOnTag" }
        checkNotNull(action) { "no action LibreCVS.PutOnTag under <actions> of the packaged descriptor" }
        assertEquals("by.devlab.cvs.tagging.PutOnTagAction", action.getAttribute("class"))
        assertEquals("Put on Tag...", action.getAttribute("text"))
        assertEquals(
            setOf("CommittedChangesToolbar", "ChangesViewPopupMenu"),
            action.children("add-to-group").map { it.getAttribute("group-id") }.toSet(),
        )
        val groups = root.children("extensions").flatMap { it.children("notificationGroup") }
        assertTrue(groups.any { it.getAttribute("id") == "LibreCVS" }, "no notification group LibreCVS")
    }

    @Test
    @DisplayName("Branch widget sits in the main toolbar")
    fun branchWidgetSitsInTheMainToolbar() {
        val root = descriptor()
        val action = root.children("actions").flatMap { it.children("action") }
            .singleOrNull { it.getAttribute("id") == "LibreCVS.BranchWidget" }
        checkNotNull(action) { "no action LibreCVS.BranchWidget under <actions> of the packaged descriptor" }
        assertEquals("by.devlab.cvs.branches.BranchToolbarAction", action.getAttribute("class"))
        val group = action.children("add-to-group").single()
        assertEquals("MainToolbarLeft", group.getAttribute("group-id"))
        assertEquals("before", group.getAttribute("anchor"))
        assertEquals("MainToolbarGeneralActionsGroup", group.getAttribute("relative-to-action"))
        val factories = root.children("extensions").flatMap { it.children("statusBarWidgetFactory") }
        val factory = factories.singleOrNull { it.getAttribute("id") == "LibreCVS.BranchWidget" }
        checkNotNull(factory) { "no statusBarWidgetFactory LibreCVS.BranchWidget" }
        assertEquals("by.devlab.cvs.branches.BranchStatusBarWidgetFactory", factory.getAttribute("implementation"))
    }

    @Test
    @DisplayName("Toolbar actions carry their icons")
    fun toolbarActionsCarryTheirIcons() {
        val actions = descriptorActions().associateBy { it.getAttribute("id") }
        for ((id, icon) in listOf(
            "LibreCVS.PutOnTag" to "AllIcons.Nodes.Tag",
            "LibreCVS.UpdateToChangeset" to "AllIcons.Actions.CheckOut",
            "LibreCVS.MergeChangeset" to "AllIcons.Vcs.Merge",
            "LibreCVS.UndoChangeset" to "AllIcons.Actions.Undo",
            "LibreCVS.BranchWidget" to "AllIcons.Vcs.Branch",
        )) {
            val action = checkNotNull(actions[id]) { "no action $id in the packaged descriptor" }
            assertEquals(icon, action.getAttribute("icon"), "icon of $id")
        }
    }

    @Test
    @DisplayName("No toolbar action lacks an icon")
    fun noToolbarActionLacksAnIcon() {
        val toolbarActions = descriptorActions().filter { action ->
            action.children("add-to-group").any { it.getAttribute("group-id").contains("Toolbar") }
        }
        assertTrue(toolbarActions.isNotEmpty(), "no action of the packaged descriptor is added to a toolbar")
        val problems = toolbarActions.mapNotNull { action ->
            val id = action.getAttribute("id")
            val icon = action.getAttribute("icon")
            when {
                icon.isEmpty() -> "$id has no icon"
                !resolvesToAllIconsField(icon) -> "$id has icon $icon, which is no field of AllIcons"
                else -> null
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    /** Whether [icon], written `AllIcons.<Class>.<Field>`, names a static field of the platform's `AllIcons`. */
    private fun resolvesToAllIconsField(icon: String): Boolean {
        val parts = icon.split('.')
        if (parts.size != 3 || parts[0] != "AllIcons") return false
        return runCatching { Class.forName("com.intellij.icons.AllIcons\$${parts[1]}").getField(parts[2]) }.isSuccess
    }

    /** Every `<action>` of the packaged descriptor, also those nested in a `<group>`. */
    private fun descriptorActions(): List<Element> =
        descriptor().children("actions").flatMap { actions ->
            val nodes = actions.getElementsByTagName("action")
            (0 until nodes.length).map { nodes.item(it) as Element }
        }

    @Test
    @DisplayName("Packaged descriptor carries no former name")
    fun packagedDescriptorCarriesNoFormerName() {
        val text = jarEntry("META-INF/plugin.xml")
        // Split so that a search of the sources for the former name finds nothing.
        val formerName = "IntelliJ" + "CVS"
        assertFalse(text.contains(formerName, ignoreCase = true), "the packaged descriptor still names $formerName")
        val groups = descriptor().children("extensions").flatMap { it.children("notificationGroup") }
        assertTrue(groups.any { it.getAttribute("id") == "LibreCVS" }, "no notification group LibreCVS")
    }

    @Test
    @DisplayName("Repository file describes the built plugin")
    fun repositoryFileDescribesTheBuiltPlugin() {
        val file = Path.of(checkNotNull(System.getProperty("librecvs.updatePluginsXml")) { "librecvs.updatePluginsXml is not set" })
        check(Files.isRegularFile(file)) { "no repository file at $file" }
        val repository = Files.newInputStream(file).use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }.documentElement
        assertEquals("plugin-repository", repository.tagName)
        val category = repository.children("category").single()
        assertEquals("VCS", category.getAttribute("name"))
        val entry = category.children("idea-plugin").single()
        val plugin = checkNotNull(PluginManagerCore.getPlugin(PluginId.getId("librecvs"))) { "plugin librecvs not loaded" }

        assertEquals("https://devlab.by", entry.getAttribute("url"))
        assertEquals(plugin.name, entry.text("name"))
        assertEquals("librecvs", entry.text("id"))
        assertEquals(plugin.version, entry.text("version"))
        val ideaVersion = entry.children("idea-version").single()
        assertEquals("261", ideaVersion.getAttribute("since-build"))
        assertFalse(ideaVersion.hasAttribute("until-build"))
        val vendor = entry.children("vendor").single()
        assertEquals("Developer Lab", vendor.textContent)
        assertEquals("https://devlab.by", vendor.getAttribute("url"))
        assertEquals("https://devlab.by/plugins/LibreCVS-${plugin.version}.zip", entry.text("download-url"))
        assertEquals("VCS", entry.text("tags"))
        assertEquals(plugin.description.orEmpty().trim(), entry.text("description").trim())
        assertEquals(plugin.changeNotes.orEmpty().trim(), entry.text("change-notes").trim())
    }

    private fun Element.text(tag: String): String = children(tag).single().textContent

    /** The root element of the packaged plugin descriptor. */
    private fun descriptor(): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(InputSource(StringReader(jarEntry("META-INF/plugin.xml")))).documentElement

    private fun Element.children(tag: String): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }

    /** The text of [name] in the plugin jar. */
    private fun jarEntry(name: String): String =
        ZipFile(pluginJar().toFile()).use { zip ->
            zip.getInputStream(checkNotNull(zip.getEntry(name)) { "no $name in the jar" }).readBytes().toString(Charsets.UTF_8)
        }

    /** Entry names of the plugin jar that the build passes in system property `librecvs.jar`. */
    private fun jarEntries(): Set<String> =
        ZipFile(pluginJar().toFile()).use { zip -> zip.entries().asSequence().map { it.name }.toSet() }

    /** The plugin jar that the build passes in system property `librecvs.jar`. */
    private fun pluginJar(): Path {
        val jar = Path.of(checkNotNull(System.getProperty("librecvs.jar")) { "librecvs.jar is not set" })
        check(Files.isRegularFile(jar)) { "no plugin jar at $jar" }
        return jar
    }
}
