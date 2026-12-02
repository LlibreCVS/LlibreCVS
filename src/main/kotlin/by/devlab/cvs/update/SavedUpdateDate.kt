package by.devlab.cvs.update

import com.intellij.cvsSupport2.config.DateOrRevisionSettings
import com.intellij.cvsSupport2.cvsoperations.dateOrRevision.RevisionOrDate
import com.intellij.cvsSupport2.history.CvsRevisionNumber
import org.netbeans.lib.cvsclient.command.Command
import java.text.ParseException
import java.text.SimpleDateFormat
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The date of the saved Update settings as the server must read it. The Update dialog saves the picked date in the
 * IDE's time zone without a zone in the text, and OpenCVS sent that text as it is, so the server read it in its own
 * zone; here it becomes the same instant written in UTC, e.g. `2026-12-01 23:50:26 UTC`.
 */
object SavedUpdateDate {

    private const val DIALOG_FORMAT = "EEE MMM dd HH:mm:ss yyyy"
    private val UTC: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)

    /** The UTC date to send for [settings], or null when they hold no date (a tag wins, as in OpenCVS) or an unreadable one. */
    @JvmStatic
    fun utc(settings: DateOrRevisionSettings): RevisionOrDate? {
        if (!settings.USE_DATE || settings.USE_BRANCH) return null
        val picked = try {
            // The Update dialog's own format: the IDE's default zone, US month and day names.
            SimpleDateFormat(DIALOG_FORMAT, Locale.US).parse(settings.date)
        } catch (_: ParseException) {
            return null
        }
        return UtcDate(UTC.format(picked.toInstant()) + " UTC")
    }

    private class UtcDate(private val date: String) : RevisionOrDate {
        override fun setForCommand(command: Command) = command.setUpdateByRevisionOrDate(null, date)
        override fun getRevision(): String = "HEAD"
        override fun getCvsRevisionNumber(): CvsRevisionNumber? = null
        override fun toString(): String = date
    }
}
