import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import java.security.MessageDigest

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "by.devlab"
version = "1.0.12"

// OpenCVS (git subtree, see README.md) is compiled by this build, as its own build does: the Java sources, the
// resource bundles that sit next to them, and its bundled SSH library. Upstream's build script is not used.
val upstream = "upstream/opencvs"

sourceSets {
    main {
        java.srcDirs(
            "$upstream/cvs-core/src",
            "$upstream/cvs-plugin/src",
            "$upstream/javacvs-src",
            "$upstream/smartcvs-src",
        )
        resources.srcDirs(
            "$upstream/cvs-core/resources",
            "$upstream/cvs-plugin/resources",
            "$upstream/javacvs-src",
            "$upstream/smartcvs-src",
        )
        // The source trees double as resource dirs; only their non-Java files belong in the jar.
        resources.exclude("**/*.java")
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation(files("$upstream/lib/trilead-ssh2-build213.jar"))

    intellijPlatform {
        // IntelliJ IDEA downloaded by version, so the build does not depend on the installed IDE.
        intellijIdea("2026.3.0.1")
        // Where AppLocker blocks executables under ~/.gradle, the IDE-running tasks (test, runIde, verifyPlugin)
        // use a JetBrains Runtime from an allowed folder instead of the one bundled with the downloaded IDE.
        providers.gradleProperty("librecvs.jbr").orNull?.let { jetbrainsRuntimeLocal(it) }
        // The JUnit 5 framework needs the platform test framework too: the test application loads its
        // TestProjectManager, which test-framework-junit5 does not bring.
        testFramework(TestFrameworkType.Platform)
        testFramework(TestFrameworkType.JUnit5)
        // From build 263 the VCS API is the bundled plugin com.intellij.platform.vcs (its content modules, among them
        // vcs.impl with VcsRootErrorsFinder, come with it); VcsException and VcsKey stay in the core module vcs.core.
        bundledPlugin("com.intellij.platform.vcs")
        bundledModule("intellij.platform.vcs.core")
        bundledModule("intellij.platform.vcs.shared")
        bundledModule("intellij.platform.vcs.impl.shared")
        bundledLibrary("lib/intellij.libraries.microba.jar")
    }

    // The JUnit version the IDE's test framework is built against (tests-bootstrap of 2026.3.0.1 declares 6.1.3).
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    // Gradle 9 no longer provides the launcher; the test sources implement its LauncherSessionListener (ForkSandbox).
    testImplementation("org.junit.platform:junit-platform-launcher")
    // Workaround for IJPL-159134 from the IntelliJ Platform Gradle Plugin FAQ.
    testRuntimeOnly("junit:junit:4.13.2")
}

// The plugin's description and change notes: the descriptor and the generated updatePlugins.xml both take them from here.
// CHANGE-NOTES.html holds one <h2> section per released version, newest first ("What's New" in the IDE).
val pluginDescription = """
    <p><b>LibreCVS is truly committed to the Open Source movement and recognizes no sanctions.</b></p>
    <p>Plugin homepage: <a href="https://devlab.by">https://devlab.by</a></p>
    <p>Source code: <a href="https://github.com/LlibreCVS/LlibreCVS">https://github.com/LlibreCVS/LlibreCVS</a></p>
    <p>User guide: <a href="https://devlab.by/plugins/LibreCVS-guide-en.pdf">English (PDF)</a>, <a href="https://devlab.by/plugins/LibreCVS-guide-ru.pdf">Russian (PDF)</a></p>
    <p>LibreCVS takes part of the code of OpenCVS and reworks it to make working with branches in CVS simpler.
    It talks to CVS servers through Java libraries and never runs a <code>cvs</code> executable.</p>
    <p>Differences from OpenCVS:</p>
    <table border="1" cellpadding="4">
      <tr><th>Area</th><th>OpenCVS</th><th>LibreCVS</th></tr>
      <tr><td>IDE versions</td><td>2023.2 – 2026.2</td><td>2026.1 and later, no upper bound</td></tr>
      <tr><td>Branch popup</td><td>—</td><td>One popup with branch actions, the branches common to all CVS roots and a per-root list; search; the current branch is marked</td></tr>
      <tr><td>Switching branches</td><td>Per working copy</td><td>Switch to a branch or back to the trunk over all CVS roots at once, with a confirmation for uncommitted changes or Shelve and Switch; cancellable</td></tr>
      <tr><td>Creating a branch</td><td>Per working copy</td><td>Over all CVS roots at once; an existing branch name is decided by the user</td></tr>
      <tr><td>Branch indicator</td><td>—</td><td>Current branch in the main toolbar and the status bar, mixed working copies marked; the commit window names the branch</td></tr>
      <tr><td>Merging</td><td>Manual merge of a branch</td><td>Merge into Current over the roots with merge-point tags; an unfinished merge is shown and can be completed or forgotten</td></tr>
      <tr><td>Tagging a committed changeset</td><td>—</td><td>Put on Tag for a commit in the repository history (tags its files in the repository, no working copy needed)</td></tr>
      <tr><td>Updating to a committed changeset</td><td>—</td><td>Update to This Changeset for a commit in the repository history: the whole project or one folder to the trunk as of that commit, time-zone safe; Back to Trunk returns to the latest revisions</td></tr>
      <tr><td>Merging or undoing a committed changeset</td><td>—</td><td>Merge This Changeset into Current and Undo This Changeset for a trunk or branch commit in the repository history, keyword-safe, nothing committed</td></tr>
      <tr><td>Tags in the repository history</td><td>—</td><td>Each commit shows the tags of its files and how many carry none; the changed files show their tags, untagged ones in red; Copy File List copies a commit's files and those without the weekly tag</td></tr>
      <tr><td>Weekly tag</td><td>—</td><td>Commit and tag with the current week: tag <code>Dwwyyyy</code> (ISO 8601 week and year), moved on every commit of the week</td></tr>
      <tr><td>Local repositories (<code>:local:</code>)</td><td>Runs a <code>cvs</code> executable</td><td>Rejected: no external programs are ever run</td></tr>
      <tr><td>Cyrillic directory names</td><td>One encoding</td><td>Recognized in UTF-8 and in the encoding set in the CVS settings</td></tr>
      <tr><td>Directory mappings</td><td>Valid only on a working-copy root</td><td>Valid on any directory of a working copy</td></tr>
    </table>
""".trimIndent()
// The earliest supported build (IntelliJ IDEA 2026.1), in the descriptor and in updatePlugins.xml.
val sinceBuildNumber = "261"
val changeNotesFile = layout.projectDirectory.file("CHANGE-NOTES.html")
val pluginChangeNotes = providers.fileContents(changeNotesFile).asText.map { it.trim() }

intellijPlatform {
    pluginConfiguration {
        // The descriptor is OpenCVS's plugin.xml; the build gives it this plugin's identity.
        id = "librecvs"
        name = "LibreCVS"
        vendor {
            name = "Developer Lab"
        }
        description = pluginDescription
        changeNotes = pluginChangeNotes
        // Explicit, so that a change of the plugin's defaults cannot add an upper bound.
        ideaVersion {
            sinceBuild = sinceBuildNumber
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        // Internal API usages are checked against verifier-allowed-internal-api.txt after the run (task verifyPlugin
        // below) instead of failing on any of them; the other default failure levels stay.
        failureLevel = listOf(
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.OVERRIDE_ONLY_API_USAGES,
        )
        ides {
            // One pinned release of each supported line: 2026.1 (since-build 261), 2026.2 and 2026.3 (the build target).
            create("IU", "2026.1.5")
            create("IU", "2026.2.3")
            create("IU", "2026.3.0.1")
        }
    }
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        // Without compatibility bridges a Kotlin class implementing a platform interface does not override and call
        // the interface's deprecated default methods (StatusBarWidget.getPresentation(PlatformType)).
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
    }
}

// The plugin's own descriptor entries (actions, extensions) live in a fragment that is merged into OpenCVS's
// descriptor here instead of being packaged on its own (tag-committed-changeset design decision 17).
val descriptorAdditions = layout.projectDirectory.file("src/main/resources/META-INF/librecvs-additions.xml")

// Fails on any internal IDE API usage that verifier-allowed-internal-api.txt does not list (commit-mode-internal-api).
// The verifier writes one internal-api-usages.txt per checked IDE under the reports directory.
tasks.named<org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask>("verifyPlugin") {
    val reports = verificationReportsDirectory
    val allowedFile = layout.projectDirectory.file("verifier-allowed-internal-api.txt")
    inputs.file(allowedFile)
    doLast {
        val allowed = allowedFile.asFile.readLines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }.map(::Regex)
        val usages = reports.get().asFile.walk().filter { it.name == "internal-api-usages.txt" }
            .flatMap { file -> file.readLines().filter { it.isNotBlank() } }.toList()
        val unexpected = usages.filter { usage -> allowed.none { it.containsMatchIn(usage) } }
        if (unexpected.isNotEmpty()) {
            throw GradleException(
                "Internal IDE API usages not listed in verifier-allowed-internal-api.txt:\n" + unexpected.joinToString("\n")
            )
        }
        logger.lifecycle("Internal IDE API usages: ${usages.size}, all listed in verifier-allowed-internal-api.txt")
    }
}

// The vendor block can set the vendor's name but cannot drop the email and url of OpenCVS's vendor element, so
// they are removed from the patched descriptor, which also gets the plugin homepage (the url attribute of the root
// element, which the plugin configuration cannot set); the upstream file stays untouched (design decision 8).
tasks.named<org.jetbrains.intellij.platform.gradle.tasks.PatchPluginXmlTask>("patchPluginXml") {
    inputs.file(descriptorAdditions)
    doLast {
        val descriptor = outputFile.get().asFile
        val additions = descriptorAdditions.asFile.readText()
            .replace(Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL), "")
            .let { Regex("""<idea-plugin>(.*)</idea-plugin>""", RegexOption.DOT_MATCHES_ALL).find(it) }
            ?.groupValues?.get(1)
            ?: throw GradleException("no <idea-plugin> element in $descriptorAdditions")
        val patched = descriptor.readText().replace(Regex("""<vendor\b[^>]*>"""), "<vendor>")
            .replaceFirst(Regex("""<idea-plugin\b[^>]*>"""), """<idea-plugin url="https://devlab.by">""")
        val end = patched.lastIndexOf("</idea-plugin>")
        if (end < 0) throw GradleException("no </idea-plugin> in $descriptor")
        descriptor.writeText(patched.substring(0, end) + additions.trim('\n') + "\n" + patched.substring(end))
    }
}

tasks.processResources {
    exclude("META-INF/librecvs-additions.xml")
}

// Apache 2.0 section 4 and the Sun Public License attach to the distributed binary: the notice and every
// license travel in the jar (design decision 16).
tasks.processResources {
    into("META-INF") {
        from("NOTICE")
        from("$upstream/LICENSE")
        from("$upstream/javacvs-src/sun-public-license.txt")
        from("$upstream/trilead-ssh2-build213/LICENSE.txt") { rename { "trilead-ssh2-LICENSE.txt" } }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // Upstream code is compiled as published; its lint warnings are upstream's business.
    options.compilerArgs.add("-Xlint:none")
}

// The custom plugin repository file that https://devlab.by/plugins/ serves: written next to the plugin ZIP from the
// same version, since-build, description and change notes as the descriptor, so a release edits none of it by hand.
val updatePluginsXml by tasks.registering {
    group = "intellij platform"
    description = "Writes build/distributions/updatePlugins.xml for https://devlab.by/plugins/."
    val pluginVersion = project.version.toString()
    val descriptionText = pluginDescription
    val notes = pluginChangeNotes
    val output = layout.buildDirectory.file("distributions/updatePlugins.xml")
    inputs.property("version", pluginVersion)
    inputs.property("sinceBuild", sinceBuildNumber)
    inputs.property("description", descriptionText)
    inputs.file(changeNotesFile)
    outputs.file(output)
    doLast {
        fun cdata(text: String): String {
            if ("]]>" in text) throw GradleException("']]>' cannot go into a CDATA section of updatePlugins.xml")
            return "<![CDATA[\n$text\n]]>"
        }
        output.get().asFile.writeText(
            """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<plugin-repository>
            |  <category name="VCS">
            |    <idea-plugin url="https://devlab.by">
            |      <name>LibreCVS</name>
            |      <id>librecvs</id>
            |      <version>$pluginVersion</version>
            |      <idea-version since-build="$sinceBuildNumber"/>
            |      <vendor url="https://devlab.by">Developer Lab</vendor>
            |      <download-url>https://devlab.by/plugins/LibreCVS-$pluginVersion.zip</download-url>
            |      <tags>VCS</tags>
            |      <description>${cdata(descriptionText)}</description>
            |      <change-notes>${cdata(notes.get())}</change-notes>
            |    </idea-plugin>
            |  </category>
            |</plugin-repository>
            |""".trimMargin(),
            Charsets.UTF_8,
        )
    }
}

// The release notes and the upload need the ZIP's SHA-256; the repository file is written with every ZIP.
tasks.named<Zip>("buildPlugin") {
    finalizedBy(updatePluginsXml)
    doLast {
        val zip = archiveFile.get().asFile
        val sha256 = MessageDigest.getInstance("SHA-256").digest(zip.readBytes())
            .joinToString("") { "%02x".format(it) }
        logger.lifecycle("${zip.name} SHA-256: $sha256")
    }
}

// The user guide PDFs, printed from docs/guide/ with headless Edge by docs/guide/print.mjs, which fills in the version.
// Node.js comes from PATH (Program Files) or -Plibrecvs.node=<node.exe>; never npm or npx (CLAUDE.md "Workstation").
// docs/guide/ stays in the private repository (tools/mirror-public.sh), so the task runs only there.
val nodeExecutable = providers.gradleProperty("librecvs.node").orElse("node")
val userGuideTasks = listOf("en", "ru").map { lang ->
    tasks.register<Exec>("userGuide${lang.replaceFirstChar { it.uppercase() }}") {
        group = "documentation"
        description = "Prints build/distributions/LibreCVS-guide-$lang.pdf from docs/guide/guide-$lang.html."
        val guide = layout.projectDirectory.dir("docs/guide")
        val pdf = layout.buildDirectory.file("distributions/LibreCVS-guide-$lang.pdf")
        val pluginVersion = project.version.toString()
        inputs.property("version", pluginVersion)
        inputs.files(guide.file("guide-$lang.html"), guide.file("guide.css"), guide.file("print.mjs"), guide.dir("img"))
        outputs.file(pdf)
        doFirst { pdf.get().asFile.parentFile.mkdirs() }
        executable(nodeExecutable.get())
        args(guide.file("print.mjs").asFile, guide.file("guide-$lang.html").asFile, pdf.get().asFile, pluginVersion)
    }
}
tasks.register("userGuide") {
    group = "documentation"
    description = "Prints the English and Russian user guide PDFs into build/distributions."
    dependsOn(userGuideTasks)
}

tasks.test {
    useJUnitPlatform()
    // Two test JVMs in parallel; ForkSandbox (test sources) gives each its own IDE system and log directory.
    maxParallelForks = 2
    // PackagingTest compares the repository file with the loaded plugin.
    val repositoryFile = layout.buildDirectory.file("distributions/updatePlugins.xml")
    dependsOn(updatePluginsXml)
    inputs.file(repositoryFile)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dlibrecvs.updatePluginsXml=${repositoryFile.get().asFile}") })
    // Upstream reads $userdir/.cvspass whenever it builds pserver settings, also in background status updates;
    // the tests must never read the real one (design decision 19).
    val testHome = layout.buildDirectory.dir("test-home").get().asFile
    doFirst { testHome.mkdirs() }
    systemProperty("user.home", testHome.absolutePath)
    // The version is declared once, above; the tests compare the loaded plugin with it.
    systemProperty("librecvs.version", project.version.toString())
    // The cvs 1.11 program that runs the throwaway test server, when PATH finds another one (e.g. CVSNT) first.
    providers.gradleProperty("librecvs.cvs").orNull?.let { systemProperty("librecvs.cvs", it) }
    // UpstreamEditsRecordTest checks the README "Upstream edits" table against the edited upstream files.
    inputs.file("README.md")
    // PackagingTest inspects the plugin jar that goes into the distribution.
    val pluginJar = tasks.named<org.jetbrains.intellij.platform.gradle.tasks.ComposedJarTask>("composedJar").flatMap { it.archiveFile }
    inputs.file(pluginJar)
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dlibrecvs.jar=${pluginJar.get().asFile}") })
}
