# LibreCVS

CVS support for IntelliJ IDEA 2026.1 and later: browse repositories, check out and update working copies,
commit with an optional tag, annotate files, inspect history, and work with branches and tags. The plugin
talks to CVS servers (`pserver`, `ext`, `ssh`) through Java libraries and never runs a `cvs` executable, so
local repositories (`:local:` or a bare path as CVSROOT) are rejected.

The plugin cannot be installed next to OpenCVS or JetBrains' CVS plugin: they register the same actions.

## Installation

The plugin is published in a custom plugin repository. Add it once; after that the IDE offers updates by itself.

1. Open **Settings → Plugins**, click the gear icon next to the tabs and choose **Manage Plugin Repositories…**.
2. Click **+**, enter `https://devlab.by/plugins/updatePlugins.xml` and click **OK**.
3. On the **Marketplace** tab find **LibreCVS**, click **Install** and restart the IDE.

To install without the repository, download [LibreCVS-1.0.16.zip](https://devlab.by/plugins/LibreCVS-1.0.16.zip)
and choose **Install Plugin from Disk…** in the same gear menu.

## User guide

- [English (PDF)](https://devlab.by/plugins/LibreCVS-guide-en.pdf)
- [Russian (PDF)](https://devlab.by/plugins/LibreCVS-guide-ru.pdf)

## Where the code comes from

Almost all of the code is [OpenCVS](https://github.com/jieyuexing/intellij-cvs-plugin) release `262.0.8`, a
maintained fork of JetBrains' CVS plugin, kept as a squashed git subtree under `upstream/opencvs/`:

| Part | Origin | License |
|---|---|---|
| `cvs-core`, `cvs-plugin` | OpenCVS / JetBrains CVS plugin | Apache License 2.0 (`upstream/opencvs/LICENSE`) |
| `javacvs-src`, `smartcvs-src` | NetBeans JavaCVS client library, modified | Sun Public License 1.0 (`upstream/opencvs/javacvs-src/sun-public-license.txt`) |
| `lib/trilead-ssh2-build213.jar` | Trilead SSH-2 for Java | BSD-style (`upstream/opencvs/trilead-ssh2-build213/LICENSE.txt`) |

`NOTICE` names them; the build packages `NOTICE` and the three licenses into the plugin jar under `META-INF/`.

This repository adds:

- `build.gradle.kts`: compiles the upstream sources (upstream's own Gradle build is not used) and gives
  upstream's `plugin.xml` this plugin's identity at build time (ID `librecvs`, name "LibreCVS",
  vendor "Developer Lab", since-build 261, no until-build). The upstream descriptor itself is not edited.
  The version is declared only here; `buildPlugin` also writes `build/distributions/updatePlugins.xml` for the
  plugin repository and logs the ZIP's SHA-256.
- `CHANGE-NOTES.html`: the change notes ("What's New" in the IDE and in `updatePlugins.xml`), one `<h2>` section
  per version, newest first; a release adds its section at the top.
- `src/test/kotlin`: tests of root detection, registration, connections and packaging.

## Upstream edits

Upstream files are changed only where this plugin needs different behavior. Each edit is a commit whose message
starts with `upstream-patch:` (some earlier edits were committed under `feat`/`fix` subjects; the table names those
commits), each edited file is named in the table, and each edited place is marked with an `LibreCVS upstream-patch`
comment (GUI Designer `.form` files excepted). `UpstreamEditsRecordTest` fails when an edited file is unmarked or
missing from the table:

| Commit subject | File | Why |
|---|---|---|
| `upstream-patch: match tracked directory names in the usual CVS encodings` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/FindAllRootsHelper.java` | Cyrillic directory names stored in UTF-8 or windows-1251 stay part of their parent's root |
| `upstream-patch: accept mappings on any CVS working-copy directory` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/CvsRootChecker.java` | the IDE does not report a mapping of a tracked subdirectory as invalid |
| `upstream-patch: reject local CVS repositories instead of running cvs` | `cvs-plugin/src/com/intellij/cvsSupport2/connections/IDEARootFormatter.java`, `cvs-plugin/src/com/intellij/cvsSupport2/config/ui/CvsRootFieldByFieldConfigurationPanel.java` | a local connection would launch a `cvs` executable |
| `upstream-patch: expose a committed changeset's environment and repository paths`, `feat(changeset-update): revision time on FileRevision and the changeset cut-off` | `cvs-plugin/src/com/intellij/cvsSupport2/changeBrowser/CvsChangeList.java` | Put on Tag tags a changeset's files in the repository (`rtag`) without a working copy; each file also carries its revision time, the cut-off of Update to This Changeset |
| `upstream-patch: commit and tag with the current week` | `cvs-plugin/src/com/intellij/cvsSupport2/checkinProject/AdditionalOptionsPanel.java` and `.form`, `cvs-plugin/src/com/intellij/cvsSupport2/checkinProject/CvsCheckinEnvironment.java`, `cvs-plugin/src/com/intellij/cvsSupport2/cvshandlers/CommandCvsHandler.java`, `cvs-plugin/src/com/intellij/cvsSupport2/config/CvsConfiguration.java`, `cvs-core/resources/messages/CvsBundle.properties` | the commit options tag the committed files with the current week's tag `Dwwyyyy` and move it on every commit |
| `upstream-patch: create the admin reader per command operation` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/CvsCommandOperation.java` | the class initializer requested IDE services, which IntelliJ IDEA 2026.x reports as an error on the first CVS operation |
| `upstream-patch: report a restore of deleted files without false errors` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/cvsMessages/CvsMessagesTranslator.java`, `cvs-plugin/src/com/intellij/cvsSupport2/checkinProject/CvsRollbackEnvironment.java` | Rollback of deleted files showed a red balloon and logged the server's protocol pieces as warnings although the files were restored |
| `upstream-patch: roll back a modified file from Local History and name the cause of a failed restore` | `cvs-plugin/src/com/intellij/cvsSupport2/checkinProject/CvsRollbackEnvironment.java`, `cvs-core/resources/messages/CvsBundle.properties` | Rollback of a modified file needed the server unless its diff base had been downloaded, and a failed restore only said "See the IDE log for details" |
| `upstream-patch: read and set the read-only state of received files on disk` | `cvs-plugin/src/com/intellij/cvsSupport2/javacvsImpl/FileReadOnlyHandler.java` | `File.canWrite()` took half of a checkout's time on Windows, and changing the attribute through the VFS failed outside a write action |
| `upstream-patch: commit CVS projects from the Commit tool window` | `cvs-plugin/src/com/intellij/cvsSupport2/CvsVcs2.java` | the IDE offers the Commit tool window only to distributed VCSs; CVS asks for it through `getForcedCommitMode` |
| `upstream-patch: save the Import into CVS settings as a persistent state component` | `cvs-plugin/src/com/intellij/cvsSupport2/config/ImportConfiguration.java` | IntelliJ IDEA 2026.x reported the `JDOMExternalizable` component as deprecated (a plugin error) when the Import into CVS wizard opened |
| `upstream-patch: save the SSH passwords as a persistent state component` | `cvs-plugin/src/com/intellij/cvsSupport2/connections/ssh/SSHPasswordProviderImpl.java` | the same deprecation error on the first SSH connection |
| `upstream-patch: fall back to the IDE's commit mode when the non-modal one cannot be created` | `cvs-plugin/src/com/intellij/cvsSupport2/CvsVcs2.java` | the non-modal commit mode is created through an internal IDE constructor (agreed, `verifier-allowed-internal-api.txt`); if an IDE build changes it, CVS keeps the IDE's own commit mode instead of failing |
| `upstream-patch: run CVS operations outside a read action by default` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/CvsOperation.java` | operations such as `rtag`, `rlog`, Annotate and Tag held the read lock during the whole server exchange, so a slow server froze the IDE (a pending write action blocked the UI thread) |
| `upstream-patch: offer the CVS merge provider and load conflicts in the file's encoding` | `cvs-plugin/src/com/intellij/cvsSupport2/CvsVcs2.java`, `cvs-plugin/src/com/intellij/cvsSupport2/actions/merge/CvsMergeProvider.java`, `cvs-plugin/src/com/intellij/cvsSupport2/actions/merge/CvsConflictsParser.java` | an inverted null check left CVS without a merge provider, so Resolve did nothing; the conflict versions were read as UTF-8 and lost the final line break |
| `upstream-patch: clamp CVS progress to the indicator's range` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/CvsCommandOperation.java`, `cvs-plugin/src/com/intellij/cvsSupport2/cvshandlers/CvsHandler.java` | javacvs and the operation handler can count more files than they expected; IntelliJ IDEA 2026.x reports a progress fraction above 1.0 as an error blaming the plugin (seen after Update Project) |
| `upstream-patch: show the Update options when a date or tag is saved`, `upstream-patch: show the Update options when a merge is saved` | `cvs-plugin/src/com/intellij/cvsSupport2/CvsUpdateEnvironment.java`, `cvs-plugin/src/com/intellij/cvsSupport2/actions/update/UpdateSettingsOnCvsConfiguration.java` | a date, tag or merge (`update -j`) saved once in the Update dialog was re-applied by every later update while the dialog stayed hidden (it opens only with Shift), and the date went to the server without a zone; the Update options now open first, and the date is sent in UTC |
| `upstream-patch: replace CVS/Entries atomically` | `javacvs-src/org/netbeans/lib/cvsclient/admin/Entries.java` | javacvs rewrote Entries by deleting it and renaming a temporary file; in between, the IDE took a tracked subdirectory for a new root (auto-registered it and rescanned) and root scans read incomplete admin files. The temporary file now replaces Entries in one atomic move, retried briefly while another process holds Entries open |
| `upstream-patch: read CVS/Entries~ while CVS/Entries is being replaced` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/FindAllRootsHelper.java` | even the atomic move leaves Entries missing for 30-76 ms on Windows under load; the root checker and root discovery then saw no working copy in the parent and took its tracked subdirectory for a separate root. While Entries is missing, the complete `Entries~` being moved over it is read instead (also by LibreCVS `TrackedDirectories`) |
| `upstream-patch: match tracked directory names regardless of case on case-insensitive file systems` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/FindAllRootsHelper.java` | a repository can hold two directories whose names differ only in case (`TIN` and `tin`); Windows checks both out into one directory whose CVS/Repository ends with the spelling written last, and the case-sensitive comparison then made it a separate root after every other update |
| `upstream-patch: run the automatic add after the write action that created the file` | `cvs-plugin/src/com/intellij/cvsSupport2/application/AddHandler.java` | a file the IDE writes outside a command (its own `.iml`) triggered OpenCVS's automatic add inside the VFS write action: the document save under a modal progress and the add question ran while write access was held, which IntelliJ IDEA 2026.x reports as two errors blaming the plugin and which stalled the VFS update for about 7 s; the add is now posted to run once the write action ends |
| `upstream-patch: replace the IDE's SyncDateFormat with a local synchronized date format` | `javacvs-src/org/netbeans/lib/cvsclient/util/SyncDateFormat.java` (new); the imports of `javacvs-src/org/netbeans/lib/cvsclient/admin/Entry.java`, `.../command/annotate/AnnotateMessageParser.java`, `.../command/log/LogMessageParser.java`, `.../command/reservedcheckout/EditorsMessageParser.java`, `.../request/NotifyRequest.java`, `.../response/ResponseUtils.java`, `cvs-plugin/src/com/intellij/cvsSupport2/CvsUtil.java`, `.../changeBrowser/LoadHistoryOperation.java`, `.../cvsoperations/cvsAnnotate/Annotation.java`, `.../cvsoperations/cvsEdit/EditorInfo.java`, `.../cvsoperations/dateOrRevision/ui/DateOrRevisionOrTagSettings.java` | the IDE's `com.intellij.util.text.SyncDateFormat` (and `DateFormatUtil.getDateTimeFormat()`, which returns it) is deprecated for removal and is created in static initializers on every CVS date path; once the IDE drops it, update, status, history, annotate, branches and changesets would fail with `NoClassDefFoundError`. The Update dialog's date picker now uses the JVM locale's short date-time format instead of the IDE's date/time settings |
| `upstream-patch: get the file-path factory without the SERVICE holder` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsstatuses/CvsChangeProvider.java`, `.../annotate/CvsAnnotationProvider.java`, `.../changeBrowser/CvsCommittedChangesProvider.java`, `.../changeBrowser/CvsContentRevision.java`, `.../cvsoperations/cvsUpdate/UpdateOperation.java`, `.../CvsCheckinHandlerFactory.java`, `.../cvsoperations/cvsTagOrBranch/TagsHelper.java`, `.../CvsRevisionSelector.java`, `.../actions/RemoveLocallyFileOrDirectoryAction.java` | `VcsContextFactory.SERVICE` is scheduled for removal in IntelliJ IDEA 2026.x; `VcsContextFactory.getInstance()` returns the same service |
| `upstream-patch: CVS actions take the CVS context`, `upstream-patch: CVS actions read the IDE selection without VcsContext` | `cvs-plugin/src/com/intellij/cvsSupport2/actions/`: `AbstractAction.java`, `AbstractWatchAction.java`, `AbstractWatchOnOffAction.java`, `ActionOnSelectedElement.java`, `AddFileOrDirectoryAction.java`, `BranchAction.java`, `BrowseCvsRepositoryAction.java`, `CheckoutFileAction.java`, `CreateTagAction.java`, `DeleteTagAction.java`, `EditAction.java`, `GetFileFromRepositoryAction.java`, `ImportAction.java`, `MigrateCvsRootAction.java`, `RestoreFileAction.java`, `UneditAction.java`, `UnmarkAddedAction.java`, `ViewEditorsAction.java`, `ViewWatchersAction.java`, `WatchAddAction.java`, `WatchOffAction.java`, `WatchOnAction.java`, `WatchRemoveAction.java`, `merge/MergeAction.java`, `cvsContext/CachedCvsContext.java`, `cvsContext/CvsContext.java`, `cvsContext/CvsContextWrapper.java`; `cvs-plugin/src/com/intellij/cvsSupport2/checkout/CheckoutAction.java` | the platform's `VcsContext` interface that the CVS context extended is scheduled for removal in IntelliJ IDEA 2026.x; the CVS context now reads the IDE's action data itself, through the same public helper as the platform. |
| `upstream-patch: read and write sticky dates in 24-hour UTC` | `javacvs-src/org/netbeans/lib/cvsclient/admin/Entry.java` | `STICKY_DATE_FORMAT` used the 12-hour `yyyy.MM.dd.hh.mm.ss` in the default time zone, while CVS writes sticky dates (CVS/Tag and CVS/Entries `D...`, e.g. after Update to This Changeset) in 24-hour form and in UTC; an afternoon date was read 12 hours off and shifted by the local zone, and written back wrong. It now uses `HH` in UTC, like LibreCVS `BranchState` |
| `upstream-patch: build the CVS page of Get from Version Control instead of overriding doCheckout` | `cvs-plugin/src/com/intellij/cvsSupport2/checkout/CvsCheckoutProvider.java` | `CheckoutProvider.doCheckout` is scheduled for removal in IntelliJ IDEA 2026.x; the CVS entry of "Get from Version Control" now builds its own page whose Clone opens the CVS checkout wizard |
| `upstream-patch: add the CVS roots Copy action as a plain action`, `upstream-patch: install the browser popup and browse buttons without removed overloads`, `upstream-patch: render checkout modes and name wizard help without removed methods` | `cvs-plugin/src/com/intellij/cvsSupport2/`: `config/ui/CvsConfigurationsListEditor.java`, `config/ui/CvsConfigurationPanel.java`, `cvsBrowser/ui/BrowserPanel.java`, `ui/MigrateRootDialog.java`, `ui/experts/checkout/ChooseCheckoutMode.java`, `ui/experts/CvsWizard.java`, `ui/experts/checkout/CheckoutWizard.java`, `ui/experts/importToCvs/ImportWizard.java` | the toolbar action button (`DumbAwareActionButton`, `addExtraAction(AnActionButton)`), the popup-handler installer, the browse-listener overloads with a title and a description, `SimpleListCellRenderer.create` and `AbstractWizard.getHelpID()` are scheduled for removal in IntelliJ IDEA 2026.x; the CVS Roots dialog, repository browser, settings and Migrate CVS Root browse buttons, checkout-mode list and wizard help topics behave as before |
| `upstream-patch: look up services without ServiceManager` | `cvs-plugin/src/com/intellij/cvsSupport2/`: `application/CvsEntriesManager.java`, `application/CvsStorageSupportingDeletionComponent.java`, `config/CvsApplicationLevelConfiguration.java`, `config/CvsConfiguration.java`, `config/ImportConfiguration.java`, `connections/ssh/SSHPasswordProviderImpl.java`, `ui/CvsTabbedWindow.java`; `cvs-plugin/src/com/intellij/openapi/cvsIntegration/CvsServices.java`; `cvs-core/src/com/intellij/cvsSupport2/connections/ssh/`: `SocksAuthenticatorManager.java`, `SshConnectionPool.java`, `EmptyPool.java` | `ServiceManager` is deprecated; the application's and the project's `getService` return the same services |
| `upstream-patch: throttle progress text updates` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/ProgressTextThrottle.java` (new), `cvs-plugin/src/com/intellij/cvsSupport2/cvshandlers/CvsHandler.java`, `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/CvsRootDiscovery.java` | in IntelliJ IDEA 2026.x every progress text change dispatches a coroutine on the small default pool; root discovery changed it for every directory and CVS operations for every server message or file, and pool-exhaustion dumps caught the CVS thread there. The texts now change at most once per 150 ms, and the last one is shown when the walk or operation ends |
| `upstream-patch: parse each directory's CVS admin files once`, `perf(working-copy-detection): read each parent's CVS admin files once per walk`, `fix(branch-indicator): code review findings of admin-file-snapshot` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/CvsAdminSnapshot.java` (new), `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/FindAllRootsHelper.java` | root discovery read each directory's CVS/Root and CVS/Repository twice (once as a subdirectory, once as a parent) and rebuilt the candidate encodings per directory; a shared snapshot now reads and parses each admin file of a directory at most once per walk, and the root checker and LibreCVS's mixed scan match tracked subdirectories through the same snapshot |
| `upstream-patch: reuse an unchanged parent's CVS admin data in root checks` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/FindAllRootsHelper.java` | the IDE's root checker read a parent's four admin files again for every subdirectory it checked; the parent's parsed data is now kept (at most 256 parents) and reused while the size and modification time of its Entries, Entries.Log, Root and Repository and the candidate encodings stay the same |
| `fix(checkout): isolate each received file in javacvs with a bounded stream`, `feat(checkout): report a file that could not be received as a checkout problem`, `fix(checkout): the checkout handler always reaches its final step`, `feat(checkout): one problems dialog that asks before creating the project`, `fix(checkout): keep cancellation, stream failures and listener errors out of the per-file report`, `fix(checkout): call the checkout listener off the EDT so the project opens` | `javacvs-src/org/netbeans/lib/cvsclient/response/DefaultResponseHandler.java`, `javacvs-src/org/netbeans/lib/cvsclient/util/BoundedInputStream.java` (new), `cvs-plugin/src/com/intellij/cvsSupport2/javacvsImpl/io/StoringLineSeparatorsLocalFileWriter.java`, `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/cvsMessages/CvsMessagesTranslator.java`, `cvs-plugin/src/com/intellij/cvsSupport2/cvshandlers/CommandCvsHandler.java`, `cvs-plugin/src/com/intellij/cvsSupport2/checkout/CvsCheckoutProvider.java` | a file javacvs could not write (for example one held open on Windows) ended the whole checkout and could leave the protocol out of step; each file is now read through a stream bounded to its length, a failed one is skipped and reported, the problems are shown in one dialog that asks before the project is created, and the project opens after the checkout |
| `feat(working-copy-detection): store the last CVS root discovery result in the workspace file`, `feat(working-copy-detection): reuse the stored CVS root discovery result at start`, `feat(working-copy-detection): handle mapping and content-root changes within their subtree`, `feat(working-copy-detection): CVS root discovery waits for running CVS commands`, `feat(working-copy-detection): retry a failed CVS root discovery a bounded number of times`, `fix(working-copy-detection): address code review findings of root-discovery-incremental` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/common/`: `CvsRootDiscovery.java`, `CvsRootDiscoveryState.java` (new), `CvsRootScanPlanner.java` (new), `CvsRootRetryPolicy.java` (new), `FindAllRootsHelper.java`; `cvs-plugin/src/com/intellij/cvsSupport2/cvsExecution/`: `CvsOperationActivity.java` (new), `CvsOperationExecutor.java`; `cvs-plugin/src/com/intellij/cvsSupport2/CvsVcs2.java`, `cvs-plugin/resources/META-INF/plugin.xml` (the two project services) | root discovery walked the whole project at every start and mapping change, ran while CVS commands rewrote admin files (and then took tracked subdirectories for roots), and dropped a failed walk; the last result is now stored and reused, a change rescans only its subtree, discovery waits for running CVS commands, and a failed walk is retried a bounded number of times |
| `upstream-patch: show the tags of commits and files in the Repository view` | `cvs-plugin/src/com/intellij/cvsSupport2/changeBrowser/CvsCommittedChangesProvider.java`, `.../changeBrowser/CvsChangeList.java`, `cvs-plugin/src/com/intellij/cvsSupport2/checkinProject/CvsCheckinEnvironment.java`, `cvs-core/resources/messages/CvsBundle.properties`, `CvsBundle_zh.properties` | the Repository view shows the tags of each commit's file revisions (a row decorator installed by `createActions`, and a Tags column); each changed file of a commit is a change that shows the tags of its revision and is red without one; every history load of a CVS root reads the tags of its module in the background (one `rlog -h`) while a Repository panel is open; a commit with a tag updates the shown tags at once, from the new revisions in `CVS/Entries` |
| `upstream-patch: end a cancelled pserver login at once` | `javacvs-src/org/netbeans/lib/cvsclient/connection/PServerConnection.java`, `cvs-core/src/com/intellij/cvsSupport2/connections/CvsConnectionUtil.java`, `cvs-plugin/src/com/intellij/cvsSupport2/connections/pserver/PServerCvsSettings.java` | the login answer was read from the plain socket with no cancel check, so a cancel (or project close) waited for the connection timeout (300 s); it is now awaited in 200 ms slices with the operation's cancel checked between them |
| `upstream-patch: let CVS be deactivated and activated again` | `cvs-plugin/src/com/intellij/cvsSupport2/application/CvsStorageSupportingDeletionComponent.java` | deactivation released the listener registration and the next activation registered the VFS listener with a null parent (an IDE error when the last CVS mapping was removed and one added again); each activation now registers under a fresh disposable, and an activation while active changes nothing |
| `upstream-patch: report the errors of CVS commands in a user-oriented form` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsExecution/CvsOperationExecutor.java` | the "CVS Error" dialog, the error tab and the errors returned to the IDE say what happened and what to do instead of the library's raw text |
| `upstream-patch: word a failed rollback restore with the error presenter and offer Retry` | `cvs-plugin/src/com/intellij/cvsSupport2/checkinProject/CvsRollbackEnvironment.java`, `cvs-core/resources/messages/CvsBundle.properties`, `cvs-core/resources/messages/CvsBundle_zh.properties` | the notification of a failed repository restore says what happened and what to do in the same words as every other CVS error, and offers Retry and Show Details |
| `upstream-patch: show Browse CVS Repository and password file failures in a user-oriented form` | `cvs-plugin/src/com/intellij/cvsSupport2/actions/BrowseCvsRepositoryAction.java`, `cvs-plugin/src/com/intellij/cvsSupport2/connections/pserver/PServerLoginProviderImpl.java` | a failed login of Browse CVS Repository and a password that cannot be stored are LibreCVS notifications that say what to do and offer Show Details, instead of balloons with the raw exception text |
| `upstream-patch: report an offline CVS root in Update and Commit` | `cvs-plugin/src/com/intellij/cvsSupport2/CvsUpdateEnvironment.java`, `cvs-plugin/src/com/intellij/cvsSupport2/checkinProject/CvsCheckinEnvironment.java` | on a CVS root in offline mode Update and Commit sent nothing and returned no error, so the IDE showed them as successful; they now return the offline-root error, and Commit does not record its tag |
| `upstream-patch: report an offline CVS root in every stock command` | `cvs-plugin/src/com/intellij/cvsSupport2/cvshandlers/CommandCvsHandler.java` | on a CVS root in offline mode the login of a stock command answered "no" without an error and the command never started, so Annotate gave an empty annotation, the tag chooser said "No tags found", and Tag, Branch, Edit, Get, Check Status and the repository restore of Rollback ended as if they had succeeded; the command handler now adds the offline-root error, and each caller shows it the way it shows any of its errors |
| `upstream-patch: give an unusable CVS root its reason` | `cvs-core/src/com/intellij/cvsSupport2/connections/CvsRootException.java`, `cvs-core/src/com/intellij/cvsSupport2/connections/CvsRootParser.java`, `cvs-core/src/com/intellij/cvsSupport2/connections/RootFormatter.java`, `cvs-plugin/src/com/intellij/cvsSupport2/connections/IDEARootFormatter.java` | a failure of reading a CVS root carries its reason (empty, method, address, local) and the root, so the error presenter words it without matching on the message text; `show()` shows that wording |
| `upstream-patch: show a failed login in the wizards' repository step` | `cvs-plugin/src/com/intellij/cvsSupport2/ui/experts/SelectCvsElementStep.java` | Next of the Checkout, Import and module wizards did nothing when the login failed; it now shows a "CVS Login" error dialog (a cancelled password prompt stays silent), and an invalid root and a failed repository tree are shown in their user-oriented form |
| `upstream-patch: word the failures of Test Connection for the user`, `upstream-patch: word a Test Connection failure after the login as what it is` | `cvs-plugin/src/com/intellij/cvsSupport2/config/ui/Cvs2SettingsEditPanel.java` | Test Connection showed "Authentication canceled" and raw exception messages; it shows the error presenter's texts, logs the technical text, and leaves an invalid root to the "Invalid CVS Root" dialog; a failure of the test command after a successful login is not worded as a refused login |
| `upstream-patch: word baseline failures for the user and report an offline root in Verify` | `cvs-plugin/src/com/intellij/cvsSupport2/actions/ClearLocalContentBaselineAction.java`, `cvs-plugin/src/com/intellij/cvsSupport2/actions/CreateLocalContentBaselineAction.java`, `cvs-plugin/src/com/intellij/cvsSupport2/actions/VerifyLocalContentWithRepositoryAction.java`, `cvs-plugin/src/com/intellij/cvsSupport2/cvsstatuses/CvsRepositoryContentVerifier.java` | a file system error of a baseline action was shown as a bare path; the dialogs say what to do and log the technical text. Verify Local Content on an offline root blamed the login (or said nothing next to an online root); it reports the offline root |
| `upstream-patch: report a damaged CVS/Entries by a notification and word a failed entry restore` | `cvs-plugin/src/com/intellij/cvsSupport2/CvsUtil.java` | a damaged `CVS/Entries` opened a modal dialog with the whole file on every background read; it raises one LibreCVS notification per directory with the content behind Show Details. The "Restore Entry" dialog says what happened and what to do |
| `upstream-patch: report a failed tag loading once` | `cvs-plugin/src/com/intellij/cvsSupport2/cvsoperations/cvsTagOrBranch/TagsHelper.java` | the tag chooser's executor showed the failure (error tab or "CVS Error" dialog) and then the chooser showed it again; only the chooser's "Select Tag" dialog reports it |

List the edited files with

```
git diff --name-only $(git log -1 --format=%H --grep="^Squashed 'upstream/opencvs/'") HEAD:upstream/opencvs
```

It compares `upstream/opencvs` with the content of the last OpenCVS import, so it works in the development and the
public repository and after a later `git subtree pull`.

## Updating OpenCVS

1. On a branch, with a clean working tree, pull the new release tag:

   ```
   git subtree pull --prefix=upstream/opencvs https://github.com/jieyuexing/intellij-cvs-plugin.git <tag> --squash
   ```

2. Conflicts can only occur in the files listed under "Upstream edits". Resolve them so that each edit still
   does what the table says; drop an edit if upstream now does the same.
3. Check upstream's `build.gradle.kts` for new source dirs, bundled modules or libraries and mirror them in
   `build.gradle.kts`.
4. Run `./gradlew clean build verifyPlugin` and a `./gradlew runIde` smoke check, then update the version in
   `NOTICE` and this README.

## Building

Build from Git Bash with `./gradlew buildPlugin`; the ZIP lands in `build/distributions/`. Tests:
`./gradlew test`; compatibility: `./gradlew verifyPlugin`. The optional JetBrains Runtime property is described in
`build.gradle.kts`.

## Publishing the source

The public repository is a mirror of the development repository without its development-process files and the
user guide sources (`docs/guide/`).
`tools/mirror-public.sh` replays the new commits from Git Bash, run inside the development repository:

```
bash tools/mirror-public.sh --public <public-repo> --dry-run         # list what would be mirrored
bash tools/mirror-public.sh --public <public-repo> --tag v1.0.N      # mirror and tag a release
bash tools/mirror-public.sh --public <public-repo> --tag v1.0.N --push
```

It walks the first-parent line of `main` after the sync point (the ref `refs/mirror/public`; the first run names
it with `--since <commit>`) and replays each commit as a commit by `librecvs` at the original author date, without
`Co-Authored-By` trailers and without commits left empty. A merge replays the commits of its branch one by one,
plus one commit with the merge's message for its own conflict resolution; when a branch commit does not apply on
its own (parallel branches edited the same lines), the branch is folded into one commit with the merge's change.
The public `main` moves only when its tree then equals the development tree without those files; `--align` adds
one commit that makes them equal, and lets a change that meets a drifted public file take the development copy. Nothing is pushed without `--push`,
and then only `main` and the tag of this run. `bash tools/test-mirror-public.sh` checks the script against
throwaway repositories.
