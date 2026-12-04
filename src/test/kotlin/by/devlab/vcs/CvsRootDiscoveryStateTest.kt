package by.devlab.vcs

import com.intellij.cvsSupport2.cvsoperations.common.CvsRootDiscoveryState
import com.intellij.openapi.components.State
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.util.xmlb.XmlSerializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Requirement "Discovery reuses its last result at start" of capability working-copy-detection: the stored result
 * of the plugin's CVS root discovery and where it is kept.
 */
@TestApplication
class CvsRootDiscoveryStateTest {

    @Test
    @DisplayName("Stored result is kept in the workspace file")
    fun storedResultIsKeptInTheWorkspaceFile() {
        val input = listOf(VcsDirectoryMapping("", "CVS"))
        val mappings = listOf(VcsDirectoryMapping("", "CVS"), VcsDirectoryMapping("C:/work/top", "CVS"),
                              VcsDirectoryMapping("C:/work/git", "Git"))
        val walked = listOf("C:/work", "C:/work/module")
        val roots = listOf("C:/work/top")
        val stored = CvsRootDiscoveryState()
        stored.store(input, mappings, walked, roots)

        val loaded = CvsRootDiscoveryState()
        loaded.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(stored.state!!),
                                                   CvsRootDiscoveryState.Result::class.java))

        val result = loaded.result!!
        assertEquals(input, result.inputMappings())
        assertEquals(mappings, result.resultMappings())
        assertEquals(walked, result.walked)
        assertEquals(roots, result.roots)
        val storage = CvsRootDiscoveryState::class.java.getAnnotation(State::class.java).storages.map { it.value }
        assertEquals(listOf(StoragePathMacros.WORKSPACE_FILE), storage)
    }

    // Review finding: a stored path this file system cannot parse must not stop discovery; it counts as no result.
    @Test
    @DisplayName("Stored result is kept in the workspace file (unreadable path counts as none)")
    fun storedResultIsKeptInTheWorkspaceFileUnreadablePathCountsAsNone() {
        val stored = CvsRootDiscoveryState.Result().apply { roots.add("C:/work/to\u0000p") }
        val loaded = CvsRootDiscoveryState()

        loaded.loadState(stored)

        assertEquals(null, loaded.result)
    }
}
