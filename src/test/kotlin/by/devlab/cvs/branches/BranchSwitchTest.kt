package by.devlab.cvs.branches

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.CvsTestSession.UpdateOptions
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchFixtures.stillUpdating
import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.notification.NotificationType
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vcs.AbstractVcsHelper
import com.intellij.openapi.vcs.impl.AbstractVcsHelperImpl
import com.intellij.openapi.vcs.merge.MergeDialogCustomizer
import com.intellij.openapi.vcs.merge.MergeProvider
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeList
import com.intellij.openapi.vcs.changes.ChangeListListener
import com.intellij.openapi.vcs.changes.ChangeListManagerImpl
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.changes.shelf.ShelveChangesManager
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Capability cvs-branch-popup, requirements "Switching and going back to the trunk over the roots" and "One report per
 * action" (design decisions 7, 9, 14, 19): [BranchSwitcher] over two modules checked out from the throwaway server.
 */
@TestApplication
class BranchSwitchTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val ONE = "one.txt"
        const val TWO = "dir/two.txt"
        const val GONE = "gone.txt"
        const val HEADER = "header.txt"
        const val ADDED = "added.txt"
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)
    private val prompts = TestPrompts()

    @Test
    @DisplayName("Switch all roots; Report without conflicts offers no Resolve Conflicts; No warning without changes")
    fun switchAllRoots() {
        val (a, b) = roots("all", branches = listOf("BR_RELEASE"))

        val report = switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

        println(report?.text())
        assertEquals(emptyList<String>(), prompts.asked, "[No warning without changes] questions asked")
        assertSticky(a, "BR_RELEASE", "Switch all roots")
        assertSticky(b, "BR_RELEASE", "Switch all roots")
        assertEquals(listOf(a.fileName.toString(), b.fileName.toString()), report!!.switched, "[Switch all roots] switched roots")
        assertTrue(report.failed.isEmpty(), "[Switch all roots] failed roots: ${report.failed}")
        assertTrue(
            report.actions.none { it is ReportAction.ResolveConflicts },
            "[Report without conflicts offers no Resolve Conflicts] ${report.actions}",
        )
    }

    @Test
    @DisplayName("Switch one root; Back to trunk")
    fun switchOneRootAndBackToTrunk() {
        val (a, b) = roots("one", branches = listOf("BR_FIX", "BR_RELEASE"))

        switcher().switch(SwitchTarget.Branch("BR_FIX"), listOf(a))

        assertSticky(a, "BR_FIX", "Switch one root")
        assertSticky(b, "", "Switch one root")

        switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a))
        assertSticky(a, "BR_RELEASE", "Back to trunk")
        assertSticky(b, "", "Back to trunk")

        val report = switcher().switch(SwitchTarget.Trunk, listOf(a, b))

        println(report?.text())
        assertSticky(a, "", "Back to trunk")
        assertSticky(b, "", "Back to trunk")
        assertEquals(listOf(a.fileName.toString()), report!!.switched, "[Back to trunk] switched roots")
        assertEquals(listOf(b.fileName.toString() to "already on the trunk"), report.skipped, "[Back to trunk] skipped roots")
    }

    // Review focus: a root that lacks the branch keeps its files.
    @Test
    @DisplayName("Root without the branch is left as it is")
    fun rootWithoutTheBranchIsLeftAsItIs() {
        val (a, b) = roots("lacks", branches = emptyList())
        session.branch(a.fileName.toString(), "BR_FIX")
        BranchListService.getInstance(project.get()).set(a, listOf("BR_FIX"), System.currentTimeMillis())
        val filesBefore = session.workingFiles(b)

        val report = switcher().switch(SwitchTarget.Branch("BR_FIX"), listOf(a, b))

        println(report?.text())
        assertSticky(a, "BR_FIX")
        assertEquals(filesBefore, session.workingFiles(b))
        assertSticky(b, "")
        assertEquals(listOf(b.fileName.toString() to "lacks the branch BR_FIX"), report!!.skipped)
    }

    @Test
    @DisplayName("Mixed root is switched")
    fun mixedRootIsSwitched() {
        val (a, _) = roots("mixed", branches = listOf("BR_RELEASE"))
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_RELEASE"))
        session.updateWith(project.get(), a.resolve(ONE), UpdateOptions(resetSticky = true))
        assertEquals("", session.stickyTag(a.resolve(ONE)))
        refreshed(project.get())

        val report = switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a))

        println(report?.text())
        assertSticky(a, "BR_RELEASE")
        assertEquals(listOf(a.fileName.toString()), report!!.switched)
    }

    @Test
    @DisplayName("Failure in one root; Failed switch reloads the whole root")
    fun failureInOneRoot() {
        val (a, b) = roots("failure", branches = listOf("BR_RELEASE"))
        unreachable(a)
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val behind = BranchFixtures.BehindVfs(a)
        prompts.onAsk = { behind.changeOnDisk() }

        val report = switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

        println(report?.text())
        assertEquals(1, prompts.asked.size, "[Failed switch reloads the whole root] questions asked: ${prompts.asked}")
        assertSticky(b, "BR_RELEASE", "Failure in one root")
        assertEquals(listOf(b.fileName.toString()), report!!.switched, "[Failure in one root] switched roots")
        assertEquals(listOf(a.fileName.toString()), report.failed.map { it.first }, "[Failure in one root] failed roots")
        assertEquals(BranchFixtures.BehindVfs.NEW, behind.vfsTimestamp(), "[Failed switch reloads the whole root] VFS timestamp")
    }

    @Test
    @DisplayName("Report of a switch; Switch report offers Resolve Conflicts; No Show Merge without an unfinished merge")
    fun reportOfASwitch() {
        val (a, b) = conflictingRoots("report")
        val module = a.fileName.toString()

        val (report, notification) = notified { switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }

        println("${notification.title}\n${notification.content}")
        assertEquals(listOf(module), report!!.switched)
        assertEquals(listOf(b.fileName.toString() to "already on BR_RELEASE"), report.skipped)
        assertEquals(listOf("$module/$ONE"), report.conflicts)
        val text = "${notification.title}\n${notification.content}"
        assertTrue(text.contains("Switched: $module"), text)
        assertTrue(text.contains("${b.fileName}: already on BR_RELEASE"), text)
        assertTrue(text.contains("Conflicts: $module/$ONE"), text)
        val conflicting = a.resolve(ONE).toAbsolutePath().normalize()
        assertEquals(listOf(conflicting), report.conflictFiles)
        assertTrue(ReportAction.ResolveConflicts(listOf(conflicting)) in report.actions, "${report.actions}")
        assertTrue("Resolve Conflicts…" in notification.actions.map { it.templateText }, "${notification.actions}")
        // The "already on" skip is no unfinished merge.
        assertTrue(ReportAction.ShowMerge !in report.actions, "${report.actions}")
    }

    @Test
    @DisplayName("Resolve Conflicts opens the merge dialog; Resolved files are not offered again; Resolved file chosen again at once")
    fun resolveConflictsOpensTheMergeDialog() {
        val (a, b) = conflictingRoots("resolve")
        val (_, notification) = notified { switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }
        val dialogs = recordMergeDialogs()
        val conflicting = BranchFixtures.virtualFile(a.resolve(ONE))
        val provider = checkNotNull(CvsVcs2.getInstance(project.get()).mergeProvider)

        // Clicked at once, before the change list took in the switch: the conflict is still found.
        BranchFixtures.click(notification, "Resolve Conflicts…")
        awaitUntil { dialogs.isNotEmpty() || notification.isExpired }

        assertEquals(listOf(listOf(conflicting) to provider), dialogs)
        assertFalse(notification.isExpired, "the report stays while conflicts may remain")

        // Resolved the way the merge dialog does it: the file without markers, then the provider told.
        dialogs.clear()
        TestData.edit(a.resolve(ONE), "one, resolved\n".toByteArray())
        provider.conflictResolvedForFile(BranchFixtures.virtualFile(a.resolve(ONE)))

        // The change list tells its listeners, the IDE's file statuses among them, on its own queue after the update
        // the click waits for. Held there until the click has decided: the order in which it offered the file again.
        holdChangeListEvents { dialogs.isNotEmpty() || notification.isExpired }.use {
            BranchFixtures.click(notification, "Resolve Conflicts…")
            awaitUntil { dialogs.isNotEmpty() || notification.isExpired }
        }

        assertEquals(emptyList<Any>(), dialogs)
        assertTrue(notification.isExpired, "the report closes when no conflict is left")

        // A report whose conflicting file is deleted meanwhile drops it quietly. A binary conflict is kept while its
        // file exists, so here only the deletion drops it.
        val gone = a.resolve(TWO).toAbsolutePath().normalize()
        val (_, other) = notified {
            CvsRunner.notify(project.get(), BranchReport("Switch to BR_RELEASE", listOf(a.fileName.toString()), emptyList(),
                listOf("${a.fileName}/$TWO"), emptyList(), conflictFiles = listOf(gone), binaryConflictFiles = listOf(gone)))
        }
        Files.delete(gone)

        BranchFixtures.click(other, "Resolve Conflicts…")
        awaitUntil { dialogs.isNotEmpty() || other.isExpired }

        assertEquals(emptyList<Any>(), dialogs)
        assertTrue(other.isExpired)
    }

    @Test
    @DisplayName("Show Merge opens the branch popup")
    fun showMergeOpensTheBranchPopup() {
        val (a, b) = roots("show-merge", branches = listOf("BR_RELEASE"))
        MergeService.getInstance(project.get()).record(
            a, MergeService.UnfinishedMerge("BR_FIX", MergeService.TRUNK, mapOf(ONE to "1.1"), emptyMap()),
        )
        val (report, notification) = notified { switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }
        assertEquals(listOf(a.fileName.toString() to "unfinished merge of BR_FIX"), report!!.skipped)
        val opened = mutableListOf<Project>()
        val showPopup = CvsRunner.showPopup
        CvsRunner.showPopup = { opened += it }
        try {
            BranchFixtures.click(notification, "Show Merge")
        } finally {
            CvsRunner.showPopup = showPopup
        }

        assertEquals(listOf(project.get()), opened)
    }

    @Test
    @DisplayName("Warning before a switch")
    fun warningBeforeASwitch() {
        val (a, b) = roots("warn", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val stickyWhenAsked = mutableListOf<String>()
        prompts.onAsk = { stickyWhenAsked += listOf(a, b).map { session.stickyTag(it.resolve(ONE)) } }

        switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

        println(prompts.asked)
        assertEquals(listOf("switch to BR_RELEASE: {${a.fileName}=2}"), prompts.asked)
        assertEquals(listOf("", ""), stickyWhenAsked, "no root is switched before the answer")
        assertSticky(a, "BR_RELEASE")
        assertSticky(b, "BR_RELEASE")
    }

    @Test
    @DisplayName("Switch asks while the change list is still updating; Switch cancelled")
    fun switchAsksWhileTheChangeListIsStillUpdating() {
        val (a, b) = roots("lag", branches = listOf("BR_RELEASE"))
        prompts.confirmSwitch = SwitchChoice.CANCEL
        val shelvesBefore = shelves()

        val report = stillUpdating(project.get()) {
            TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
            TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
            switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))
        }

        println(prompts.asked)
        assertEquals(1, prompts.asked.size, "${prompts.asked}")
        assertTrue(
            prompts.asked.single().endsWith(STILL_UPDATING),
            "[Switch asks while the change list is still updating] ${prompts.asked.single()}",
        )
        assertEquals(null, report, "[Switch cancelled] report")
        assertEquals(shelvesBefore, shelves(), "[Switch cancelled] no shelf is created")
        assertSticky(a, "", "Switch cancelled")
        assertSticky(b, "", "Switch cancelled")
        assertEquals("one, alice's edit\n", TestData.text(a.resolve(ONE), Charsets.UTF_8), "[Switch cancelled] $ONE")
        assertEquals("two, alice's edit\n", TestData.text(a.resolve(TWO), Charsets.UTF_8), "[Switch cancelled] $TWO")
    }

    @Test
    @DisplayName("Switch reloads only what the update touched")
    fun switchReloadsOnlyWhatTheUpdateTouched() {
        val (a, _) = roots("touched", branches = listOf("BR_RELEASE"))
        commitAsBob(a, "BR_RELEASE", ONE, "one\nrelease\n")
        assertEquals("one\n", BranchFixtures.vfsText(a.resolve(ONE)))
        // The VFS knows every child of dir/CVS: a Tag file it was not told about stays unknown.
        BranchFixtures.virtualFile(a.resolve("dir/CVS")).children
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val behind = BranchFixtures.BehindVfs(a)
        prompts.onAsk = { behind.changeOnDisk() }

        val report = switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a))

        println(report?.text())
        assertEquals(1, prompts.asked.size, "${prompts.asked}")
        assertEquals(listOf(a.fileName.toString()), report!!.switched)
        assertEquals("one\nrelease\n", BranchFixtures.vfsText(a.resolve(ONE)))
        assertEquals("TBR_RELEASE", BranchFixtures.vfsText(a.resolve("dir/CVS/Tag")).trim())
        assertEquals(BranchFixtures.BehindVfs.OLD, behind.vfsTimestamp(), "the rest of the root is not reloaded")
    }

    @Test
    @DisplayName("Edits come back after a switch; Unsaved editor text is shelved")
    fun editsComeBackAfterASwitch() {
        val (a, b) = roots("shelve", branches = listOf("BR_RELEASE"), header = true)
        commitAsBob(a, "BR_RELEASE", HEADER, header("line 2 on the branch"))
        editLine(a.resolve(HEADER), 8, "line 8, alice's edit")
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val trunkRevision = session.revision(a.resolve(HEADER))
        val file = BranchFixtures.virtualFile(a.resolve(HEADER))
        runInEdtAndWait {
            val document = FileDocumentManager.getInstance().getDocument(file)!!
            WriteCommandAction.runWriteCommandAction(project.get()) {
                document.replaceString(document.getLineStartOffset(6), document.getLineEndOffset(6), "line 7, alice's unsaved edit")
            }
        }
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH

        val (report, notification) = notified { switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }

        val text = shown(notification)
        println(text)
        assertSticky(a, "BR_RELEASE", "Edits come back after a switch")
        assertSticky(b, "BR_RELEASE", "Edits come back after a switch")
        val branchRevision = session.revision(a.resolve(HEADER))
        assertTrue(branchRevision != trunkRevision, "[Edits come back after a switch] bob's branch revision $branchRevision")
        val lines = TestData.text(a.resolve(HEADER), Charsets.UTF_8).lines()
        assertTrue(
            lines[0].startsWith("\$Header: ") && lines[0].contains(" $branchRevision "),
            "[Edits come back after a switch] the header names the branch revision: ${lines[0]}",
        )
        val expected = header("line 2 on the branch", "line 8, alice's edit").lines().drop(1).toMutableList()
        expected[5] = "line 7, alice's unsaved edit"
        assertEquals(expected, lines.drop(1), "[Edits come back after a switch; Unsaved editor text is shelved] $HEADER below line 1")
        runInEdtAndWait {
            assertFalse(FileDocumentManager.getInstance().isFileModified(file), "[Unsaved editor text is shelved] nothing is left unsaved")
        }
        assertEquals("two, alice's edit\n", TestData.text(a.resolve(TWO), Charsets.UTF_8), "[Edits come back after a switch] $TWO")
        assertTrue(text.contains("Shelved as 'LibreCVS: before switch to BR_RELEASE': restored"), "[Edits come back after a switch] $text")
        assertTrue("LibreCVS: before switch to BR_RELEASE" in shelves(), "[Edits come back after a switch] ${shelves()}")
        assertEquals(emptyList<String>(), report!!.conflicts, "[Edits come back after a switch] conflicts")
        val lists = changeListsTaken(a)
        for (name in listOf(HEADER, TWO)) {
            assertTrue(
                lists.getChange(BranchFixtures.virtualFile(a.resolve(name))) != null,
                "[Edits come back after a switch] CVS sees $name as modified",
            )
        }
    }

    @Test
    @DisplayName("Edits come back after Back to Trunk")
    fun editsComeBackAfterBackToTrunk() {
        val (a, _) = roots("shelve-trunk", branches = listOf("BR_RELEASE"), header = true)
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_RELEASE"))
        commitAsBob(a, null, HEADER, header("line 2 on the trunk"))
        editLine(a.resolve(HEADER), 8, "line 8, alice's edit")
        refreshed(project.get())
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH

        val (report, notification) = notified { switcher().switch(SwitchTarget.Trunk, listOf(a)) }

        val text = shown(notification)
        println(text)
        assertSticky(a, "")
        val lines = TestData.text(a.resolve(HEADER), Charsets.UTF_8).lines()
        assertTrue(lines[0].contains(" 1.2 ") && session.revision(a.resolve(HEADER)) == "1.2", "the header names the trunk revision: ${lines[0]}")
        assertEquals(header("line 2 on the trunk", "line 8, alice's edit").lines().drop(1), lines.drop(1))
        assertTrue(text.contains("Shelved as 'LibreCVS: before switch to the trunk': restored"), text)
        assertEquals(emptyList<String>(), report!!.conflicts)
    }

    @Test
    @DisplayName("Edits come back into their change list")
    fun editsComeBackIntoTheirChangeList() {
        val (a, b) = roots("shelve-lists", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val lists = changeListsTaken(a)
        val default = lists.defaultChangeList.name
        val second = lists.addChangeList("Second", null)
        lists.moveChangesTo(second, lists.getChange(BranchFixtures.virtualFile(a.resolve(TWO)))!!)
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH

        val report = recording(a).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

        println("${report?.text()}\n$shelved")
        assertSticky(a, "BR_RELEASE")
        assertEquals("one, alice's edit\n", TestData.text(a.resolve(ONE), Charsets.UTF_8))
        assertEquals("two, alice's edit\n", TestData.text(a.resolve(TWO), Charsets.UTF_8))
        awaitChangeLists(a, mapOf(ONE to default, TWO to "Second"))
        assertEquals(
            mapOf("LibreCVS: before switch to BR_RELEASE ($default)" to listOf(ONE), "LibreCVS: before switch to BR_RELEASE (Second)" to listOf(TWO)),
            shelved,
        )
    }

    // Review focus 4: with change lists disabled every edit is in the default list.
    @Test
    @DisplayName("Change lists disabled")
    fun changeListsDisabled() {
        val (a, b) = roots("shelve-nolists", branches = listOf("BR_RELEASE"))
        val disposable = Disposer.newDisposable()
        try {
            runInEdtAndWait { Registry.get("vcs.disable.changelists").setValue(true, disposable) }
            TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
            TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
            val lists = changeListsTaken(a)
            assertFalse(lists.areChangeListsEnabled(), "change lists are disabled")
            prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH

            val report = recording(a).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

            println("${report?.text()}\n$shelved")
            assertSticky(a, "BR_RELEASE")
            assertEquals("one, alice's edit\n", TestData.text(a.resolve(ONE), Charsets.UTF_8))
            assertEquals("two, alice's edit\n", TestData.text(a.resolve(TWO), Charsets.UTF_8))
            assertEquals(mapOf("LibreCVS: before switch to BR_RELEASE" to listOf(ONE, TWO).sorted()), shelved)
            awaitChangeLists(a, mapOf(ONE to lists.defaultChangeList.name, TWO to lists.defaultChangeList.name))
            assertEquals(listOf("Shelved as 'LibreCVS: before switch to BR_RELEASE': restored"), report!!.notes)
        } finally {
            runInEdtAndWait { Disposer.dispose(disposable) }
        }
    }

    // Review focus 1: a file scheduled for removal is neither shelved nor reverted and stays scheduled.
    @Test
    @DisplayName("Added file is carried over; Removed file is carried over")
    fun addedAndRemovedFilesAreCarriedOver() {
        val (a, b) = roots("shelve-added", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        val added = a.resolve(ADDED)
        TestData.write(added, "added by alice\n".toByteArray())
        BranchFixtures.virtualFile(a).refresh(false, true)
        session.add(project.get(), added)
        assertEquals("0", session.revision(added), "scheduled for addition")
        val removed = a.resolve(TWO)
        Files.delete(removed)
        // The IDE sees the deletion before the remove handler reads the directory.
        BranchFixtures.virtualFile(removed.parent)
        session.run(CommandCvsHandler.createRemoveFilesHandler(project.get(), listOf(removed.toFile())), project.get())
        assertTrue(session.revision(removed).startsWith("-"), "scheduled for removal")
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH

        val report = recording(a).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

        println("${report?.text()}\n$shelved")
        assertEquals(
            mapOf("LibreCVS: before switch to BR_RELEASE" to listOf(ONE)), shelved,
            "[Added file is carried over; Removed file is carried over] only the modified file is shelved",
        )
        assertEquals("one, alice's edit\n", TestData.text(a.resolve(ONE), Charsets.UTF_8))
        assertEquals("BR_RELEASE", session.stickyTag(a.resolve(ONE)))
        assertEquals("added by alice\n", TestData.text(added, Charsets.UTF_8), "[Added file is carried over] content")
        assertEquals("0", session.revision(added), "[Added file is carried over] still scheduled for addition")
        assertFalse(Files.exists(removed), "[Removed file is carried over] the removed file stays deleted")
        assertTrue(
            session.revision(removed).startsWith("-"),
            "[Removed file is carried over] still scheduled for removal: ${session.revision(removed)}",
        )
    }

    @Test
    @DisplayName("Skipped root keeps its edits in place")
    fun skippedRootKeepsItsEditsInPlace() {
        val (a, b) = roots("shelve-skipped", branches = emptyList())
        session.branch(a.fileName.toString(), "BR_RELEASE")
        BranchListService.getInstance(project.get()).set(a, listOf("BR_RELEASE"), System.currentTimeMillis())
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        TestData.edit(b.resolve(ONE), "one, alice's edit in b\n".toByteArray())
        val untouched = session.workingFiles(b).associateWith { Files.getLastModifiedTime(it) }
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH

        val report = recording(a).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

        println("${report?.text()}\n$shelved")
        assertEquals(mapOf("LibreCVS: before switch to BR_RELEASE" to listOf(ONE)), shelved, "only module-a's edits are shelved")
        assertSticky(a, "BR_RELEASE")
        assertEquals("one, alice's edit\n", TestData.text(a.resolve(ONE), Charsets.UTF_8))
        assertEquals(untouched, session.workingFiles(b).associateWith { Files.getLastModifiedTime(it) }, "module-b is never reverted")
        assertEquals("one, alice's edit in b\n", TestData.text(b.resolve(ONE), Charsets.UTF_8))
        assertEquals(listOf(b.fileName.toString() to "lacks the branch BR_RELEASE"), report!!.skipped)
        assertEquals(listOf("Shelved as 'LibreCVS: before switch to BR_RELEASE': restored"), report.notes)
    }

    @Test
    @DisplayName("Shelving failure changes nothing")
    fun shelvingFailureChangesNothing() {
        val (a, b) = roots("shelve-fails", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        // A shelf written before a later shelf fails does not stay behind: TWO is in a second change list, and the
        // second shelf fails after the first was written (a failure of the first shelf takes the same path, with
        // nothing to clean up).
        val lists = changeListsTaken(a)
        lists.moveChangesTo(lists.addChangeList("Second", null), lists.getChange(BranchFixtures.virtualFile(a.resolve(TWO)))!!)
        val manager = ShelveChangesManager.getInstance(project.get())
        val activeBefore = manager.shelvedChangeLists.map { it.description }
        val before = (session.workingFiles(a) + session.workingFiles(b)).associateWith { Files.getLastModifiedTime(it) to Files.readString(it) }
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH
        var calls = 0
        val failingSecond = ShelvedSwitch(project.get()) { changes, name ->
            if (++calls == 2) throw IOException("the shelf cannot be written")
            manager.shelveChanges(changes, name, false)
        }

        val (report, notification) = notified { BranchSwitcher(project.get(), prompts, failingSecond).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }

        val text = shown(notification)
        println("$text\nactive: ${manager.shelvedChangeLists.map { it.description }}")
        assertEquals(2, calls, "the second shelf is the one that fails")
        assertEquals(before, (session.workingFiles(a) + session.workingFiles(b)).associateWith { Files.getLastModifiedTime(it) to Files.readString(it) })
        assertSticky(a, "")
        assertSticky(b, "")
        val error = "could not shelve: the shelf cannot be written"
        assertEquals(listOf(a.fileName.toString() to error, b.fileName.toString() to error), report!!.failed)
        assertEquals(emptyList<String>(), report.switched)
        assertTrue(text.contains(error), text)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (manager.shelvedChangeLists.map { it.description } != activeBefore && System.nanoTime() < deadline) Thread.sleep(100)
        assertEquals(activeBefore, manager.shelvedChangeLists.map { it.description }, "no shelf is left on the shelf")
    }

    @Test
    @DisplayName("Cancel while shelving leaves no shelf")
    fun cancelWhileShelvingLeavesNoShelf() {
        val (a, b) = roots("cancel-shelve", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        // Two change lists, so two shelves: the cancel comes while the second one is written.
        val lists = changeListsTaken(a)
        lists.moveChangesTo(lists.addChangeList("Second", null), lists.getChange(BranchFixtures.virtualFile(a.resolve(TWO)))!!)
        val manager = ShelveChangesManager.getInstance(project.get())
        val activeBefore = manager.shelvedChangeLists.map { it.description }
        val before = (session.workingFiles(a) + session.workingFiles(b)).associateWith { Files.getLastModifiedTime(it) to Files.readString(it) }
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH
        var calls = 0
        val cancelOnSecond = ShelvedSwitch(project.get()) { changes, name ->
            if (++calls == 2) {
                ProgressManager.getInstance().progressIndicator!!.cancel()
                ProgressManager.checkCanceled()
            }
            manager.shelveChanges(changes, name, false)
        }

        val (report, notification) = notified {
            runCancellable(com.intellij.openapi.progress.util.ProgressIndicatorBase()) {
                BranchSwitcher(project.get(), prompts, cancelOnSecond).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))
            }
        }

        val text = shown(notification)
        println("$text\nactive: ${manager.shelvedChangeLists.map { it.description }}")
        assertEquals(2, calls)
        assertEquals(before, (session.workingFiles(a) + session.workingFiles(b)).associateWith { Files.getLastModifiedTime(it) to Files.readString(it) })
        assertSticky(a, "")
        assertSticky(b, "")
        assertEquals(listOf(a.fileName.toString() to "cancelled", b.fileName.toString() to "cancelled"), report!!.skipped)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (manager.shelvedChangeLists.map { it.description } != activeBefore && System.nanoTime() < deadline) Thread.sleep(100)
        assertEquals(activeBefore, manager.shelvedChangeLists.map { it.description }, "no shelf is left on the shelf")
    }

    @Test
    @DisplayName("Cancel while shelving keeps a shelf whose files changed")
    fun cancelWhileShelvingKeepsAShelfWhoseFilesChanged() {
        val (a, b) = roots("cancel-kept", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val lists = changeListsTaken(a)
        lists.moveChangesTo(lists.addChangeList("Second", null), lists.getChange(BranchFixtures.virtualFile(a.resolve(TWO)))!!)
        val manager = ShelveChangesManager.getInstance(project.get())
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH
        val first = "LibreCVS: before switch to BR_RELEASE (Changes)"
        var calls = 0
        // The second call finds one.txt (shelved by the first) no longer holding its edit, then the cancel comes.
        val changeThenCancel = ShelvedSwitch(project.get()) { changes, name ->
            if (++calls == 2) {
                Files.writeString(a.resolve(ONE), "one\n")
                ProgressManager.getInstance().progressIndicator!!.cancel()
                ProgressManager.checkCanceled()
            }
            manager.shelveChanges(changes, name, false)
        }

        val (report, notification) = notified {
            runCancellable(com.intellij.openapi.progress.util.ProgressIndicatorBase()) {
                BranchSwitcher(project.get(), prompts, changeThenCancel).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))
            }
        }

        val text = shown(notification)
        println("$text\nactive: ${manager.shelvedChangeLists.map { it.description }}")
        assertEquals(2, calls)
        assertSticky(a, "")
        assertSticky(b, "")
        assertEquals(listOf(a.fileName.toString() to "cancelled", b.fileName.toString() to "cancelled"), report!!.skipped)
        assertTrue(first in manager.shelvedChangeLists.map { it.description }, "the first shelf stays on the shelf")
        assertEquals(listOf("Shelved as '$first': ${ShelvedSwitch.KEPT}"), report.notes)
        assertTrue(text.contains("Shelved as '$first': ${ShelvedSwitch.KEPT}"), text)
    }

    @Test
    @DisplayName("Cancel while reverting keeps the restore notes")
    fun cancelWhileRevertingKeepsTheRestoreNotes() {
        val (a, b) = roots("cancel-revert", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH
        // The cancel comes right after the shelf is written, so the revert's CVS command runs cancelled.
        val shelf = ShelvedSwitch(project.get()) { changes, name ->
            ShelveChangesManager.getInstance(project.get()).shelveChanges(changes, name, false)
                .also { ProgressManager.getInstance().progressIndicator!!.cancel() }
        }

        val (report, notification) = notified {
            runCancellable(com.intellij.openapi.progress.util.ProgressIndicatorBase()) {
                BranchSwitcher(project.get(), prompts, shelf).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))
            }
        }

        val text = shown(notification)
        println(text)
        assertSticky(a, "")
        assertSticky(b, "")
        assertEquals("one, alice's edit\n", TestData.text(a.resolve(ONE), Charsets.UTF_8))
        assertEquals(emptyList<String>(), report!!.switched)
        assertEquals(listOf(a.fileName.toString() to "cancelled", b.fileName.toString() to "cancelled"), report.skipped)
        assertEquals(listOf("Shelved as 'LibreCVS: before switch to BR_RELEASE': restored"), report.notes)
        assertTrue(text.contains("Shelved as 'LibreCVS: before switch to BR_RELEASE': restored"), text)
    }

    @Test
    @DisplayName("Revert failure brings the edits back")
    fun revertFailureBringsTheEditsBack() {
        val (a, b) = roots("shelve-revert", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH
        // The shelf reads the base revision from the server, so the server goes away once the shelf is written; a fresh
        // checkout keeps no copy of the base revision, so returning the file to it needs the server.
        val shelf = ShelvedSwitch(project.get()) { changes, name ->
            ShelveChangesManager.getInstance(project.get()).shelveChanges(changes, name, false).also { unreachable(a) }
        }

        val (report, notification) = notified { BranchSwitcher(project.get(), prompts, shelf).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }

        val text = shown(notification)
        println(text)
        assertSticky(a, "")
        assertSticky(b, "")
        assertEquals("one, alice's edit\n", TestData.text(a.resolve(ONE), Charsets.UTF_8))
        assertEquals(listOf(a.fileName.toString(), b.fileName.toString()), report!!.failed.map { it.first })
        assertTrue(report.failed.all { it.second.startsWith("could not revert the shelved files: ") }, "${report.failed}")
        assertEquals(emptyList<String>(), report.switched)
        assertTrue(text.contains("could not revert the shelved files: "), text)
        assertTrue(text.contains("Shelved as 'LibreCVS: before switch to BR_RELEASE': restored"), text)
    }

    // Review focus 3: only the root with edits has a shelf, and the failed root names none.
    @Test
    @DisplayName("Edits come back after a failed update")
    fun editsComeBackAfterAFailedUpdate() {
        val (a, b) = roots("shelve-update", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        unreachable(b)
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH

        val (report, notification) = notified { switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }

        val text = shown(notification)
        println(text)
        assertSticky(a, "BR_RELEASE")
        assertEquals("one, alice's edit\n", TestData.text(a.resolve(ONE), Charsets.UTF_8))
        assertEquals(listOf(a.fileName.toString()), report!!.switched)
        assertEquals(listOf(b.fileName.toString()), report.failed.map { it.first })
        assertEquals(listOf("Shelved as 'LibreCVS: before switch to BR_RELEASE': restored"), report.notes)
        assertTrue(text.contains("Failed: ${b.fileName}: "), text)
        assertTrue(text.contains("Shelved as 'LibreCVS: before switch to BR_RELEASE': restored"), text)
    }

    @Test
    @DisplayName("Partial branch confirmed")
    fun partialBranchConfirmed() {
        val (a, _) = partialRoots("partial")
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val stickyWhenAsked = mutableListOf<String>()
        prompts.onAsk = { stickyWhenAsked += session.stickyTag(a.resolve(TWO)) }

        val report = switcher().switch(SwitchTarget.Branch("BR_SUB"), listOf(a))

        println("${prompts.asked}\n${report?.text()}")
        // The partial branch is asked first, then the uncommitted changes (design decision 20).
        assertEquals(listOf("partial BR_SUB: {${a.fileName}=1 of 2}", "switch to BR_SUB: {${a.fileName}=1}"), prompts.asked)
        assertEquals(listOf("", ""), stickyWhenAsked, "nothing is switched before the answers")
        assertSticky(a, "BR_SUB")
        assertFalse(Files.exists(a.resolve(ONE)), "a file without the branch leaves the working copy")
    }

    // Review focus: a branch on part of a root keeps the other files unless confirmed.
    @Test
    @DisplayName("Partial root skipped")
    fun partialRootSkipped() {
        val (a, b) = partialRoots("skip")
        val filesBefore = session.workingFiles(a)
        prompts.partial = PartialBranchChoice.SKIP

        val report = switcher().switch(SwitchTarget.Branch("BR_SUB"), listOf(a, b))

        println("${prompts.asked}\n${report?.text()}")
        // module-b's removed file (in the Attic) is not one of its files: BR_SUB covers all of module-b.
        assertEquals(listOf("partial BR_SUB: {${a.fileName}=1 of 2}"), prompts.asked)
        assertSticky(b, "BR_SUB")
        assertEquals(filesBefore, session.workingFiles(a))
        assertSticky(a, "")
        assertEquals(listOf(b.fileName.toString()), report!!.switched)
        assertEquals(listOf(a.fileName.toString() to "branch covers only part of the root"), report.skipped)
    }

    @Test
    @DisplayName("Partial switch cancelled; Branch without counts covers the root")
    fun partialSwitchCancelled() {
        val (a, b) = partialRoots("partialcancel")
        val filesBefore = session.workingFiles(a)
        prompts.partial = PartialBranchChoice.CANCEL

        val report = switcher().switch(SwitchTarget.Branch("BR_SUB"), listOf(a, b))

        println(prompts.asked)
        assertEquals(1, prompts.asked.size, "[Partial switch cancelled] ${prompts.asked}")
        assertEquals(null, report, "[Partial switch cancelled] report")
        assertEquals(filesBefore, session.workingFiles(a), "[Partial switch cancelled] files of ${a.fileName}")
        assertSticky(a, "", "Partial switch cancelled")
        assertSticky(b, "", "Partial switch cancelled")

        // A list without counts: remembered before the counts, or a branch made through New Branch….
        prompts.asked.clear()
        BranchListService.getInstance(project.get()).set(a, listOf("BR_SUB"), System.currentTimeMillis())

        switcher().switch(SwitchTarget.Branch("BR_SUB"), listOf(a))

        assertEquals(emptyList<String>(), prompts.asked, "[Branch without counts covers the root] questions asked")
        assertSticky(a, "BR_SUB", "Branch without counts covers the root")
    }

    @Test
    @DisplayName("Files added after branching do not make a branch partial")
    fun filesAddedAfterBranchingDoNotMakeABranchPartial() {
        val (a, _) = roots("added", branches = listOf("BR_RELEASE"))
        val added = a.resolve("dir/new.txt")
        TestData.write(added, "new on the trunk\n".toByteArray())
        BranchFixtures.virtualFile(a).refresh(false, true)
        session.add(project.get(), added)
        session.commit(project.get(), listOf(added), "alice adds new on the trunk")
        val lists = BranchListService.getInstance(project.get())
        lists.load(listOf(a))
        lists.awaitLoad()
        println("list: ${lists.list(a)}")
        refreshed(project.get())

        switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a))

        assertEquals(emptyList<String>(), prompts.asked)
        assertSticky(a, "BR_RELEASE")
    }

    @Test
    @DisplayName("Second operation refused; Merge refused during an operation")
    fun secondOperationRefused() {
        val (a, b) = roots("refused", branches = listOf("BR_RELEASE"))
        val bob = session.checkout("bob", a.fileName.toString(), session.newDirectory("refused-bob"), tag = "BR_RELEASE")
        session.mapToCvs(project.get(), bob)
        TestData.edit(bob.resolve(ONE), "one on the branch\n".toByteArray())
        session.commit(project.get(), listOf(bob.resolve(ONE)), "bob changes one on the branch")
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val operations = BranchOperations.getInstance(project.get())
        assertTrue(operations.tryStart())
        try {
            for ((scenario, start) in listOf<Pair<String, () -> Unit>>(
                "Second operation refused" to { switcher().start(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) },
                "Second operation refused" to { BranchCreator(project.get(), prompts).start(listOf(a, b)) },
                "Merge refused during an operation" to {
                    BranchMerger(project.get(), prompts).start(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))
                },
            )) {
                val (_, notification) = notified(start)
                val text = "${notification.title}\n${notification.content}"
                println(text)
                assertTrue(text.contains("CVS branch operation is already running"), "[$scenario] $text")
            }
            assertEquals(emptyList<String>(), prompts.asked)
            assertSticky(a, "", "Second operation refused")
            assertSticky(b, "", "Second operation refused")
            assertEquals(
                null, session.tagOf("${a.fileName}/$ONE", "BR_RELEASE_MERGING_TRUNK"),
                "[Merge refused during an operation] no snapshot tag",
            )
            assertEquals("one\n", TestData.text(a.resolve(ONE), Charsets.UTF_8), "[Merge refused during an operation] $ONE")
            assertTrue(operations.isRunning, "the running operation keeps the flag")
        } finally {
            operations.finish()
        }
    }

    @Test
    @DisplayName("Switch cancelled before any root")
    fun switchCancelledBeforeAnyRoot() {
        val (a, b) = roots("cancel-before", branches = listOf("BR_RELEASE"))
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        val filesBefore = session.workingFiles(a) + session.workingFiles(b)

        val (report, notification) = notified {
            runCancellable(CancellingIndicator.atOnce()) { switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }
        }

        println(report?.text())
        // Cancelled during the preparation: the question about the edit is not asked.
        assertEquals(emptyList<String>(), prompts.asked)
        assertEquals(NotificationType.WARNING, notification.type)
        assertSticky(a, "")
        assertSticky(b, "")
        assertEquals(filesBefore, session.workingFiles(a) + session.workingFiles(b))
        assertEquals(emptyList<String>(), report!!.switched)
        assertEquals(listOf(a.fileName.toString() to "cancelled", b.fileName.toString() to "cancelled"), report.skipped)
        assertTrue(report.failed.isEmpty(), "${report.failed}")
    }

    // Review focus: a cancel OpenCVS notices only after the small module's command still reports the root as cancelled;
    // the interrupted root is reloaded from disk, and the re-run finishes it.
    @Test
    @DisplayName("Switch cancelled during a root; Switch run again after a cancel")
    fun switchCancelledDuringARoot() {
        val (a, b) = roots("cancel-during", branches = listOf("BR_RELEASE"))
        // A file the switch rewrites with other content, so that a root not reloaded shows a stale size and time.
        commitAsBob(a, "BR_RELEASE", ONE, "one on the branch, longer\n")
        val (cancelled, _) = notified {
            runCancellable(CancellingIndicator.onFileOf(a)) { switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b)) }
        }

        checkNotNull(cancelled) { "[Switch cancelled during a root] no report" }
        println(cancelled.text())
        assertSticky(b, "", "Switch cancelled during a root")
        assertEquals(
            listOf(a.fileName.toString() to BranchSwitcher.PARTLY_SWITCHED), cancelled.cancelled,
            "[Switch cancelled during a root] cancelled roots",
        )
        assertEquals(listOf(b.fileName.toString() to "cancelled"), cancelled.skipped, "[Switch cancelled during a root] skipped roots")
        assertEquals(emptyList<String>(), cancelled.switched, "[Switch cancelled during a root] switched roots")
        assertTrue(cancelled.failed.isEmpty(), "[Switch cancelled during a root] failed roots: ${cancelled.failed}")
        // The interrupted root is reloaded: the IDE's view of each file matches the disk without another refresh.
        val fileSystem = LocalFileSystem.getInstance()
        for (file in session.workingFiles(a)) {
            val cached = checkNotNull(fileSystem.findFileByNioFile(file)) { "[Switch cancelled during a root] $file unknown to the IDE" }
            assertEquals(
                Files.getLastModifiedTime(file).toMillis() to Files.size(file), cached.timeStamp to cached.length,
                "[Switch cancelled during a root] $file",
            )
        }

        val report = switcher().switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

        println(report?.text())
        assertSticky(a, "BR_RELEASE", "Switch run again after a cancel")
        assertSticky(b, "BR_RELEASE", "Switch run again after a cancel")
    }

    // Review focus: the switch holds the operation flag while it asks, and the slot is released when the task ends
    // cancelled.
    @Test
    @DisplayName("New operation after a cancel")
    fun newOperationAfterACancel() {
        val (a, b) = roots("cancel-slot", branches = listOf("BR_RELEASE"))
        val operations = BranchOperations.getInstance(project.get())
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        val runningWhenAsked = mutableListOf<Boolean>()
        // The question about the edit comes on the task's thread: the user cancels the task's progress there.
        prompts.onAsk = {
            runningWhenAsked += operations.isRunning
            checkNotNull(ProgressManager.getInstance().progressIndicator).cancel()
        }
        val first = BranchFixtures.notified(project.get()) {
            switcher().start(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))
            awaitIdle(operations)
        }.second
        println(shown(first))
        assertEquals(listOf(true), runningWhenAsked, "[New operation after a cancel] the switch holds the flag while it asks")
        assertSticky(b, "")
        prompts.onAsk = {}

        val shown = mutableListOf<Notification>()
        val disposable = Disposer.newDisposable()
        try {
            project.get().messageBus.connect(disposable).subscribe(Notifications.TOPIC, object : Notifications {
                override fun notify(notification: Notification) {
                    shown += notification
                }
            })
            switcher().start(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))
            awaitIdle(operations)
        } finally {
            Disposer.dispose(disposable)
        }

        assertSticky(a, "BR_RELEASE")
        assertSticky(b, "BR_RELEASE")
        assertTrue(shown.none { "${it.title} ${it.content}".contains("already running") }, shown.joinToString { it.content })
    }

    @Test
    @DisplayName("Delete Branch cannot be cancelled")
    fun deleteBranchCannotBeCancelled() {
        val project = project.get()
        val operations = BranchOperations.getInstance(project)
        val root = session.newDirectory("not-cancellable")
        prompts.confirmDelete = false
        val cancellable = listOf<Pair<String, () -> Unit>>(
            "switch" to { switcher().start(SwitchTarget.Branch("BR_RELEASE"), emptyList()) },
            "back to trunk" to { switcher().start(SwitchTarget.Trunk, emptyList()) },
            "merge" to { BranchMerger(project, prompts).start(SwitchTarget.Branch("BR_RELEASE"), emptyList()) },
            "delete branch" to { BranchDeleter(project, prompts).start("BR_RELEASE", emptyList()) },
            "new branch" to { BranchCreator(project, prompts).start(emptyList()) },
            "complete merge" to { BranchPopup.perform(project, BranchChoice.CompleteMerge(root), null) },
            "forget merge" to { BranchPopup.perform(project, BranchChoice.ForgetMerge(root), null) },
        ).associate { (name, start) ->
            // Null unless this start queued a task.
            operations.lastCancellable = null
            start()
            val flag = operations.lastCancellable
            awaitIdle(operations)
            name to flag
        }

        assertEquals(
            mapOf(
                "switch" to true, "back to trunk" to true, "merge" to true, "delete branch" to false,
                "new branch" to false, "complete merge" to false, "forget merge" to false,
            ),
            cancellable,
        )
    }

    /** Waits up to a minute until [condition] holds: the click acts once the change list is up to date. */
    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(50)
    }

    private fun awaitIdle(operations: BranchOperations) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        while (operations.isRunning) {
            check(System.nanoTime() < deadline) { "the branch operation did not finish" }
            Thread.sleep(50)
        }
    }

    private fun switcher() = BranchSwitcher(project.get(), prompts)

    /** What [recording] shelved: shelf name → the shelved files below their root, in order. */
    private val shelved = LinkedHashMap<String, List<String>>()

    /** A switcher whose shelving records into [shelved] what it writes to the shelf, the files named below [root]. */
    private fun recording(root: Path): BranchSwitcher {
        val project = project.get()
        val shelf = ShelvedSwitch(project) { changes, name ->
            shelved[name] = changes.map { change ->
                root.relativize(change.afterRevision!!.file.ioFile.toPath()).toString().replace('\\', '/')
            }.sorted()
            ShelveChangesManager.getInstance(project).shelveChanges(changes, name, false)
        }
        return BranchSwitcher(project, prompts, shelf)
    }

    /** The change list manager after it took in the disk state of [root]. */
    private fun changeListsTaken(root: Path): ChangeListManagerImpl {
        CvsRunner.refresh(project.get(), root)
        return ChangeListManagerImpl.getInstanceImpl(project.get()).apply { waitForUpdate() }
    }

    /** Waits until each file of [root] in [expected] (path below the root → change list name) is in that list. */
    private fun awaitChangeLists(root: Path, expected: Map<String, String>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        var actual: Map<String, String?>
        while (true) {
            val lists = changeListsTaken(root)
            actual = expected.keys.associateWith { lists.getChangeList(BranchFixtures.virtualFile(root.resolve(it)))?.name }
            if (actual == expected || System.nanoTime() > deadline) break
            Thread.sleep(100)
        }
        assertEquals(expected, actual)
    }

    /** The names of every shelf of the project, active and recycled. */
    private fun shelves(): List<String> =
        ShelveChangesManager.getInstance(project.get()).allLists.map { it.description }

    /**
     * Two modules `<prefix>-a` and `<prefix>-b` with [ONE] and [TWO], checked out as alice and mapped to CVS;
     * `<prefix>-b` also had `gone.txt`, removed on the trunk before branching (a file in the Attic). `BR_SUB` is branched
     * on `<prefix>-a/dir` only and on all of `<prefix>-b`; both lists are loaded from the server.
     */
    private fun partialRoots(prefix: String): Pair<Path, Path> {
        val parent = session.newDirectory("$prefix-wc")
        val (a, b) = listOf("$prefix-a", "$prefix-b").map { module ->
            val seed = session.newDirectory("$module-seed")
            TestData.write(seed.resolve(ONE), "one\n".toByteArray())
            TestData.write(seed.resolve(TWO), "two\n".toByteArray())
            if (module.endsWith("-b")) TestData.write(seed.resolve(GONE), "gone\n".toByteArray())
            session.importModule("alice", seed, module)
            session.checkout("alice", module, parent)
        }
        session.mapToCvs(project.get(), a, b)
        refreshed(project.get())
        session.removeAndCommit(project.get(), b.resolve(GONE), "alice removes gone")
        session.branch("${a.fileName}/dir", "BR_SUB")
        session.branch(b.fileName.toString(), "BR_SUB")
        val lists = BranchListService.getInstance(project.get())
        lists.load(listOf(a, b))
        lists.awaitLoad()
        println("lists: ${lists.list(a)}, ${lists.list(b)}")
        refreshed(project.get())
        return a to b
    }

    /**
     * Two modules `<prefix>-a` and `<prefix>-b` with [ONE] and [TWO], [branches] made on both, checked out side by side
     * as alice, mapped to CVS, with both lists remembered as [branches].
     */
    private fun roots(prefix: String, branches: List<String>, header: Boolean = false): Pair<Path, Path> {
        val parent = session.newDirectory("$prefix-wc")
        val roots = listOf("$prefix-a", "$prefix-b").map { module ->
            val seed = session.newDirectory("$module-seed")
            TestData.write(seed.resolve(ONE), "one\n".toByteArray())
            TestData.write(seed.resolve(TWO), "two\n".toByteArray())
            // With [header], also [HEADER]: a file whose first line the server expands (`$Header$`).
            if (header) TestData.write(seed.resolve(HEADER), header().toByteArray())
            session.importModule("alice", seed, module)
            branches.forEach { session.branch(module, it) }
            session.checkout("alice", module, parent)
        }
        session.mapToCvs(project.get(), *roots.toTypedArray())
        refreshed(project.get())
        roots.forEach { BranchListService.getInstance(project.get()).set(it, branches, System.currentTimeMillis()) }
        return roots[0] to roots[1]
    }

    /**
     * [roots] `<prefix>-a` and `<prefix>-b` with `BR_RELEASE`, where bob changed [ONE] on the branch and alice has her
     * own uncommitted edit of that line, so that a switch of `<prefix>-a` merges with a conflict; `<prefix>-b` is on
     * `BR_RELEASE` already.
     */
    private fun conflictingRoots(prefix: String): Pair<Path, Path> {
        val (a, b) = roots(prefix, branches = listOf("BR_RELEASE"))
        commitAsBob(a, "BR_RELEASE", ONE, "one on the branch\n")
        TestData.edit(a.resolve(ONE), "one, alice's edit\n".toByteArray())
        session.updateWith(project.get(), b, UpdateOptions(branch = "BR_RELEASE"))
        refreshed(project.get())
        return a to b
    }

    /**
     * Holds the change-list events delivered to the project's listeners until [released] (at most 30 seconds): the
     * change list delivers them one after another on its own queue, so the IDE's file statuses take in an update only
     * after [released]. Closing it stops holding.
     */
    private fun holdChangeListEvents(released: () -> Boolean): AutoCloseable {
        val disposable = Disposer.newDisposable()
        val closed = AtomicBoolean()
        fun hold() {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!released() && !closed.get() && System.nanoTime() < deadline) Thread.sleep(20)
        }
        project.get().messageBus.connect(disposable).subscribe(ChangeListListener.TOPIC, object : ChangeListListener {
            override fun changeListChanged(list: ChangeList) = hold()
            override fun changesAdded(changes: Collection<Change>, toList: ChangeList) = hold()
            override fun changesRemoved(changes: Collection<Change>, fromList: ChangeList) = hold()
            override fun changedFileStatusChanged(upToDate: Boolean) = hold()
            override fun unchangedFileStatusChanged(upToDate: Boolean) = hold()
            override fun changeListUpdateDone() = hold()
        })
        return AutoCloseable {
            closed.set(true)
            Disposer.dispose(disposable)
        }
    }

    /**
     * The merge dialogs opened in the project from now on, as the files and the provider each was opened for: the IDE's
     * VCS helper is replaced by one that records them and opens nothing.
     */
    private fun recordMergeDialogs(): MutableList<Pair<List<VirtualFile>, MergeProvider>> {
        val project = project.get()
        val opened = mutableListOf<Pair<List<VirtualFile>, MergeProvider>>()
        val recorder = object : AbstractVcsHelperImpl(project) {
            // From build 263 every merge dialog call ends here; the two-argument showMergeDialog is final.
            override fun showMergeDialogWithResult(
                files: List<VirtualFile>,
                provider: MergeProvider,
                customizer: MergeDialogCustomizer,
            ): MergeDialogResult {
                opened += files.toList() to provider
                return object : MergeDialogResult {
                    override fun getProcessedFiles(): List<VirtualFile> = emptyList()
                    override fun shouldFinishMerge(): Boolean = false
                }
            }
        }
        val disposable = Disposer.newDisposable()
        Disposer.register(project, disposable)
        project.replaceService(AbstractVcsHelper::class.java, recorder, disposable)
        return opened
    }

    /** [HEADER]'s content: `$Header$`, then lines 2 to 8, with [second] and [last] in place of lines 2 and 8. */
    private fun header(second: String = "line 2", last: String = "line 8"): String =
        (listOf("\$Header\$", second) + (3..7).map { "line $it" } + last).joinToString("\n", postfix = "\n")

    /** Replaces line [number] (from 1) of [file] with [text] as alice's edit, keeping the other lines as they are. */
    private fun editLine(file: Path, number: Int, text: String) {
        val raw = Files.readString(file)
        val separator = if (raw.contains("\r\n")) "\r\n" else "\n"
        val lines = raw.split(separator).toMutableList()
        lines[number - 1] = text
        TestData.edit(file, lines.joinToString(separator).toByteArray())
    }

    /** bob commits [content] as [file] of [root]'s module on [branch] (the trunk when null), from his own checkout. */
    private fun commitAsBob(root: Path, branch: String?, file: String, content: String) {
        val module = root.fileName.toString()
        val bob = session.checkout("bob", module, session.newDirectory("$module-bob"), tag = branch)
        session.mapToCvs(project.get(), bob)
        TestData.edit(bob.resolve(file), content.toByteArray())
        session.commit(project.get(), listOf(bob.resolve(file)), "bob changes $file")
    }

    /** The notification's title and text as the user reads them (the content is escaped HTML). */
    private fun shown(notification: Notification): String =
        "${notification.title}\n${StringUtil.unescapeXmlEntities(notification.content)}"

    private fun unreachable(root: Path) = BranchFixtures.unreachable(root)

    private fun <T> notified(action: () -> T): Pair<T, Notification> = BranchFixtures.notified(project.get(), action)

    /** Asserts that every working file of [root] carries [tag]; a failure names [scenario] when given. */
    private fun assertSticky(root: Path, tag: String, scenario: String? = null) {
        val prefix = scenario?.let { "[$it] " } ?: ""
        val files = session.workingFiles(root)
        assertFalse(files.isEmpty(), "${prefix}files of $root")
        for (file in files) assertEquals(tag, session.stickyTag(file), "${prefix}sticky tag of $file")
    }
}
