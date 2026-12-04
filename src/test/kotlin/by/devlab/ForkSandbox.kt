package by.devlab

import org.junit.platform.launcher.LauncherSession
import org.junit.platform.launcher.LauncherSessionListener
import java.nio.channels.FileLock
import java.nio.file.Path
import java.util.Properties

/** RED stub. */
class ForkSandbox : LauncherSessionListener {

    override fun launcherSessionOpened(session: LauncherSession) {
        configure(System.getProperties())
    }

    companion object {
        fun configure(properties: Properties) {
            val system = properties.getProperty("idea.system.path") ?: return
            properties.setProperty("idea.system.path", "$system-slot1")
        }

        fun claimSlot(base: Path): Pair<Int, FileLock> = TODO("stub")
    }
}
