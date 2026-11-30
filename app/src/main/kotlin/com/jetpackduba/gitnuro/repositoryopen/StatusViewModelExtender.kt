package com.jetpackduba.gitnuro.repositoryopen

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.jetpackduba.gitnuro.collectLatestInCoroutineScope
import com.jetpackduba.gitnuro.common.OS
import com.jetpackduba.gitnuro.common.currentOs
import com.jetpackduba.gitnuro.common.extensions.nullIf
import com.jetpackduba.gitnuro.domain.errors.Either
import com.jetpackduba.gitnuro.domain.interfaces.IGetWorktreePathGitAction
import com.jetpackduba.gitnuro.domain.models.*
import com.jetpackduba.gitnuro.domain.repositories.CloseableView
import com.jetpackduba.gitnuro.domain.repositories.DataState
import com.jetpackduba.gitnuro.domain.repositories.RepositoryDataRepository
import com.jetpackduba.gitnuro.domain.repositories.dataOrNull
import com.jetpackduba.gitnuro.domain.services.GlobalSettingsService
import com.jetpackduba.gitnuro.domain.usecases.*
import com.jetpackduba.gitnuro.extensions.stateIn
import com.jetpackduba.gitnuro.ui.CommitAuthorRequestHolder
import com.jetpackduba.gitnuro.ui.status.*
import com.jetpackduba.gitnuro.ui.toUiDataState
import com.jetpackduba.gitnuro.ui.tree_files.TreeItem
import com.jetpackduba.gitnuro.ui.tree_files.allDirectoriesOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

private const val PERSIST_MESSAGE_DELAY_IN_MS = 1_000L


class StatusViewModelExtender @AssistedInject constructor(
    private val unstageUseCase: StatusUnstageUseCase,
    private val stageUseCase: StatusStageUseCase,
    private val stageAllUseCase: StatusStageAllUseCase,
    private val unstageAllUseCase: StatusUnstageAllUseCase,
    private val discardEntriesUseCase: DiscardEntriesUseCase,
    private val deleteFileUseCase: DeleteFileUseCase,
    private val resetRepositoryStateUseCase: ResetRepositoryStateUseCase,
    private val abortRebaseUseCase: AbortRebaseUseCase,
    private val continueRebaseUseCase: ContinueRebaseUseCase,
    private val skipRebaseUseCase: SkipRebaseUseCase,
    private val doCommitUseCase: DoCommitUseCase,
    private val pushBranchUseCase: PushBranchUseCase,
    private val getAuthorUseCase: GetAuthorUseCase,
    private val saveAuthorUseCase: SaveAuthorUseCase,
    private val appSettings: GlobalSettingsService,
    private val addSelectedDiffUseCase: AddSelectedDiffUseCase,
    private val stageByDirectoryUseCase: StageByDirectoryUseCase,
    private val unstageByDirectoryUseCase: UnstageByDirectoryUseCase,
    private val persistCommitMessageUseCase: PersistCommitMessageUseCase,
    private val repositoryDataRepository: RepositoryDataRepository,
    private val commitAuthorRequestHolder: CommitAuthorRequestHolder,
    private val statusFileActions: StatusFileActions,
    private val getWorktreePathGitAction: IGetWorktreePathGitAction,
    @Assisted private val viewModelScope: CoroutineScope,
    @Assisted private val showAsTree: Flow<Boolean>,
    @Assisted private val diffSelected: StateFlow<DiffSelected?>,
    @Assisted private val rebaseInteractiveState: StateFlow<RebaseInteractiveState>,
    @Assisted private val onOpenFileInFolder: (String) -> Unit,
    @Assisted private val onDiffSelected: (DiffSelected) -> Unit,
    @Assisted private val onRemoveEntriesFromSelection: (Set<DiffType.UncommittedDiff>, EntryType) -> Unit,
    @Assisted private val onAlternateShowAsTree: () -> Unit,
    @Assisted("addCloseableView") private val addCloseableView: (CloseableView) -> Unit,
    @Assisted("removeCloseableView") private val removeCloseableView: (CloseableView) -> Unit,
    @Assisted private val onCommitWithoutRemainingChanges: (Commit) -> Unit,
) : CoroutineScope by viewModelScope {

    @AssistedFactory
    interface Factory {
        fun create(
            viewModelScope: CoroutineScope,
            showAsTree: Flow<Boolean>,
            diffSelected: StateFlow<DiffSelected?>,
            rebaseInteractiveState: StateFlow<RebaseInteractiveState>,
            onOpenFileInFolder: (String) -> Unit,
            onDiffSelected: (DiffSelected) -> Unit,
            onRemoveEntriesFromSelection: (Set<DiffType.UncommittedDiff>, EntryType) -> Unit,
            onAlternateShowAsTree: () -> Unit,
            @Assisted("addCloseableView") addCloseableView: (CloseableView) -> Unit,
            @Assisted("removeCloseableView") removeCloseableView: (CloseableView) -> Unit,
            onCommitWithoutRemainingChanges: (Commit) -> Unit,
        ): StatusViewModelExtender
    }

    private val stagedLazyListState = LazyListState()
    private val unstagedLazyListState = LazyListState()

    val showSearchUnstaged: StateFlow<Boolean>
        field = MutableStateFlow(false)

    val showSearchStaged: StateFlow<Boolean>
        field = MutableStateFlow(false)

    val searchFilterUnstaged: StateFlow<TextFieldValue>
        field = MutableStateFlow(TextFieldValue(""))

    val searchFilterStaged: StateFlow<TextFieldValue>
        field = MutableStateFlow(TextFieldValue(""))

    private val treeContractedDirectories = MutableStateFlow(emptyList<String>())
    private val sortDescending = MutableStateFlow(false)


    val swapUncommittedChanges = appSettings.swapStatusPanes

    // The draft of a normal commit is only restored once, when the repository is opened. Applying it on every refresh
    // could bring back the message of the commit that has just been made, right after its field was cleared.
    private val normalCommitMessage = persistedCommitMessageFlow(restoreOnlyOnce = true) { it.commitMessage }

    // Git writes the merge message when a merge starts, at any moment
    private val mergeCommitMessage = persistedCommitMessageFlow(restoreOnlyOnce = false) { it.mergeMessage }

    private val commitMessage = combine(
        normalCommitMessage,
        mergeCommitMessage,
        repositoryDataRepository.repositoryState,
    ) { normalCommitMessage, mergeCommitMessage, repositoryState ->
        val state = repositoryState.dataOrNull()

        if (state?.isMerging == true) {
            mergeCommitMessage
        } else {
            normalCommitMessage
        }
    }.stateIn(TextFieldValue(""))


    private fun persistedCommitMessageFlow(
        restoreOnlyOnce: Boolean,
        filter: (PersistedCommitMessage) -> String?,
    ): MutableStateFlow<TextFieldValue> {
        val textFlow = MutableStateFlow(TextFieldValue(""))

        viewModelScope.launch {
            val persistedMessages = if (restoreOnlyOnce) {
                // Only the first loaded value
                repositoryDataRepository
                    .persistedCommitMessage
                    .filter { it is DataState.Loaded }
                    .take(1)
            } else {
                repositoryDataRepository.persistedCommitMessage
            }

            persistedMessages
                .map {
                    it
                        .dataOrNull()
                        ?.let { persistedCommitMessage -> filter(persistedCommitMessage) }
                }
                .distinctUntilChanged()
                .collect {
                    if (textFlow.value.text.isBlank()) {
                        val newText = it.orEmpty()
                        textFlow.value = TextFieldValue(newText, selection = TextRange(newText.count()))
                    }
                }
        }

        return textFlow
    }


    // When false, disable "amend previous commit"
    // TODO This should be improved in case it's a dangling branch, shouldn't happen often but could be a thing
    val previousCommitMessage = combine(
        repositoryDataRepository.currentBranch.toUiDataState(),
        repositoryDataRepository.log.toUiDataState(),
    ) { branchState, log ->
        val branch = branchState.data ?: return@combine null

        val commits = log.data ?: GraphCommits()
        commits[branch.hash]?.message
    }

    val committerDataRequestState = commitAuthorRequestHolder.requestState

    val isAmend: StateFlow<Boolean>
        field = MutableStateFlow(false)

    val isAmendRebaseInteractive: StateFlow<Boolean>
        field = rebaseInteractiveState
            .map {
                it is RebaseInteractiveState.ProcessingCommits
            }
            .mutableStateIn(viewModelScope, false)


    private var persistMessageJob: Job? = null

    val selectedStagedDiffEntries = diffSelected
        .map { diffSelected ->
            getDiffSelectedEntriesByEntryType(diffSelected, EntryType.STAGED)
        }
        .stateIn(emptyList())

    val selectedUnstagedDiffEntries = diffSelected
        .map { diffSelected ->
            getDiffSelectedEntriesByEntryType(diffSelected, EntryType.UNSTAGED)
        }
        .stateIn(emptyList())


    /**
     * Working tree of the repository (the selection state holds the .git directory)
     */
    private val repositoryPath = repositoryDataRepository
        .repositorySelectionState
        .map {
            if (it is RepositorySelectionState.Open) {
                when (val worktree = getWorktreePathGitAction(it.path)) {
                    is Either.Ok -> worktree.value
                    is Either.Err -> it.path
                }
            } else {
                null
            }
        }

    val statusState = combineStatusState(
        repositoryDataRepository.status.toUiDataState(),
        showSearchStaged,
        searchFilterStaged,
        showSearchUnstaged,
        searchFilterUnstaged,
        showAsTree,
        sortDescending,
        treeContractedDirectories,
        swapUncommittedChanges,
        isAmend,
        isAmendRebaseInteractive,
        committerDataRequestState,
        rebaseInteractiveState,
        selectedUnstagedDiffEntries,
        selectedStagedDiffEntries,
        commitMessage,
        previousCommitMessage,
        repositoryDataRepository.repositoryState.toUiDataState(),
        repositoryPath,
        stagedLazyListState,
        unstagedLazyListState
    )
        .stateIn(
            StatusState(
                stagedLazyListState = stagedLazyListState,
                unstagedLazyListState = unstagedLazyListState,
            )
        )

    init {
        showSearchStaged.collectLatestInCoroutineScope {
            if (it) {
                addStagedSearchToCloseableView()
            } else {
                removeStagedSearchToCloseableView()
            }
        }

        showSearchUnstaged.collectLatestInCoroutineScope {
            if (it) {
                addUnstagedSearchToCloseableView()
            } else {
                removeUnstagedSearchToCloseableView()
            }
        }



        diffSelected
            .combine(statusState) { diffSelected, state ->
                diffSelected to state
            }
            .collectLatestInCoroutineScope { (diffSelected, state) ->
                if (diffSelected is DiffSelected.UncommittedChanges) {
                    val entries = state.getEntriesByEntryType(diffSelected.entryType)

                    val diffSelectedToRemove = diffSelected.items
                        .asSequence()
                        .filter { diff ->
                            entries.none { statusEntry ->
                                statusEntry.filePath == diff.statusEntry.filePath &&
                                        statusEntry.entryType == diff.statusEntry.entryType
                            }
                        }
                        .toSet()

                    if (diffSelectedToRemove.isNotEmpty()) {
                        onRemoveEntriesFromSelection(diffSelectedToRemove, diffSelected.entryType)
                    }
                }
            }

    }

    /**
     * Called right before [entry] leaves its list (it's going to be staged, unstaged or discarded). If it's the only
     * selected file, the selection moves to the file that follows it (or to the previous one if it's the last), so
     * its diff takes the place of the one that was being displayed instead of closing the diff.
     *
     * It's done before the operation and not when the status changes: by then the diff of the old file has already
     * failed to load, which closes the diff and clears the selection.
     */
    private fun selectNextEntryOf(entry: StatusEntry) {
        val selection = diffSelected.value as? DiffSelected.UncommittedChanges ?: return
        val selectedEntry = selection.items.singleOrNull()?.statusEntry ?: return

        if (selection.entryType != entry.entryType || selectedEntry.filePath != entry.filePath) {
            return
        }

        val files = statusState.value
            .getVisibleEntries(entry.entryType)
            .mapNotNull { (it as? TreeItem.File)?.data }

        val index = files.indexOfFirst { it.filePath == entry.filePath }

        if (index < 0) {
            return
        }

        val nextEntry = files.getOrNull(index + 1) ?: files.getOrNull(index - 1) ?: return

        onDiffSelected(
            DiffSelected.UncommittedChanges(
                entry.entryType,
                setOf(DiffType.UncommittedDiff(nextEntry, entry.entryType)),
            )
        )
    }

    /**
     * Actions over a whole list (stage all, unstage all, discard all) aren't about the selected file: it's
     * deselected, which also closes its diff.
     */
    private fun clearSelection() {
        val selection = diffSelected.value as? DiffSelected.UncommittedChanges ?: return

        if (selection.items.isNotEmpty()) {
            onRemoveEntriesFromSelection(selection.items, selection.entryType)
        }
    }

    fun onAction(action: StatusAction) = when (action) {
        is StatusAction.EntryAction -> {
            selectNextEntryOf(action.statusEntry)

            when (action.statusEntry.entryType) {
                EntryType.STAGED -> unstage(action.statusEntry)
                EntryType.UNSTAGED -> stage(action.statusEntry)
            }
        }

        is StatusAction.Reset -> {
            selectNextEntryOf(action.statusEntry)
            reset(action.statusEntry)
        }

        StatusAction.DiscardAll -> {
            clearSelection()
            statusFileActions.discardAll()
        }

        is StatusAction.AllEntriesAction -> {
            clearSelection()

            when (action.entryType) {
                EntryType.STAGED -> unstageAll()
                EntryType.UNSTAGED -> stageAll()
            }
        }

        is StatusAction.Delete -> deleteFile(action.statusEntry)
        is StatusAction.DirectoryAction -> when (action.entryType) {
            EntryType.STAGED -> unstageByDirectory(action.path)
            EntryType.UNSTAGED -> stageByDirectory(action.path)
        }

        is StatusAction.OpenInFolder -> onOpenFileInFolder(action.path)
        is StatusAction.IgnoreFile -> statusFileActions.ignoreFile(action.statusEntry)
        is StatusAction.IgnoreExtension -> statusFileActions.ignoreExtension(action.extension)
        is StatusAction.StashFile -> statusFileActions.stashFile(action.statusEntry)
        is StatusAction.OpenInDiffTool -> statusFileActions.openInDiffTool(action.statusEntry)
        is StatusAction.OpenInExternalEditor -> statusFileActions.openInExternalEditor(action.statusEntry)
        is StatusAction.OpenInDefaultProgram -> statusFileActions.openInDefaultProgram(action.statusEntry)
        is StatusAction.ShowInFileManager -> statusFileActions.showInFileManager(action.statusEntry)
        is StatusAction.CreatePatch -> statusFileActions.createPatch(action.statusEntry)
        is StatusAction.SearchFilterChanged -> when (action.entryType) {
            EntryType.STAGED -> onSearchFilterChangedStaged(action.filter)
            EntryType.UNSTAGED -> onSearchFilterChangedUnstaged(action.filter)
        }

        is StatusAction.SelectEntry -> selectEntries(
            action.isCtrlPressed,
            action.isMetaPressed,
            action.isShiftPressed,
            diffEntries = action.diffEntries,
            selectedEntries = action.selectedEntries,
            entry = action.statusEntry
        )

        StatusAction.ToggleShowAsTree -> onAlternateShowAsTree()
        StatusAction.ToggleSortOrder -> sortDescending.value = !sortDescending.value
        StatusAction.ExpandAllDirectories -> treeContractedDirectories.value = emptyList()
        StatusAction.CollapseAllDirectories -> collapseAllDirectories()
        is StatusAction.TreeDirectoryToggle -> toggleTreeDirectoryVisibility(action.path)
        is StatusAction.DiscardSelected -> when (action.entryType) {
            EntryType.STAGED -> discardSelectedStaged()
            EntryType.UNSTAGED -> discardSelectedUnstaged()
        }

        is StatusAction.SelectedEntriesAction -> when (action.entryType) {
            EntryType.STAGED -> unstageAll()
            EntryType.UNSTAGED -> stageAll()
        }

        StatusAction.AbortRebase -> abortRebase()
        StatusAction.AddStagedSearchToCloseableView -> addStagedSearchToCloseableView()
        StatusAction.AddUnstagedSearchToCloseableView -> addUnstagedSearchToCloseableView()
        is StatusAction.Commit -> commit(action.message, action.pushAfterCommit)
        is StatusAction.ContinueRebase -> continueRebase(action.message)
        StatusAction.ResetRepositoryState -> resetRepoState()
        is StatusAction.SearchFilterToggledStaged -> searchFilterToggledStaged()
        is StatusAction.SearchFilterToggledUnstaged -> searchFilterToggledUnstaged()
        StatusAction.SkipRebase -> skipRebase()
        is StatusAction.ToggleAmend -> amend(action.toggle)
        is StatusAction.ToggleAmendRebaseInteractive -> amendRebaseInteractive(action.toggle)
        is StatusAction.UpdateCommitMessage -> updateCommitMessage(action.message)
    }

    private fun reset(statusEntry: StatusEntry) = when {
        statusEntry.entryType == EntryType.STAGED -> discardStaged(listOf(statusEntry))
        // Untracked files have nothing to restore, discarding them means deleting them
        statusEntry.statusType == StatusType.ADDED -> deleteFile(statusEntry)
        else -> discardUnstaged(listOf(statusEntry))
    }

    fun updateCommitMessage(message: TextFieldValue) {
        val repositoryState = repositoryDataRepository.repositoryState.value.dataOrNull()

        if (repositoryState?.isMerging == true) {
            mergeCommitMessage.value = message
        } else {
            normalCommitMessage.value = message
        }

        persistMessage(message.text)
    }

    private fun persistMessage(newMessage: String?) {
        persistMessageJob?.cancel()

        persistMessageJob = viewModelScope.launch {
            delay(PERSIST_MESSAGE_DELAY_IN_MS.milliseconds)
            persistCommitMessageUseCase(newMessage)
        }
    }

    private fun getDiffSelectedEntriesByEntryType(
        diffSelected: DiffSelected?,
        entryType: EntryType
    ): List<DiffType.UncommittedDiff> {
        val diffUncommited = diffSelected as? DiffSelected.UncommittedChanges

        return if (diffUncommited?.entryType == entryType) {
            diffUncommited.items
        } else {
            emptySet()
        }.toList()
    }


    fun searchFilterToggledStaged(visible: Boolean? = null) {
        showSearchStaged.value = visible ?: !showSearchStaged.value
    }

    fun onSearchFilterChangedStaged(filter: TextFieldValue) {
        searchFilterStaged.value = filter
    }

    fun searchFilterToggledUnstaged(visible: Boolean? = null) {
        showSearchUnstaged.value = visible ?: !showSearchUnstaged.value
    }

    fun onSearchFilterChangedUnstaged(filter: TextFieldValue) {
        searchFilterUnstaged.value = filter
    }

    private fun discardSelectedStaged() {
        discardStaged(selectedStagedDiffEntries.value.map { it.statusEntry })
    }

    private fun discardSelectedUnstaged() {
        discardUnstaged(selectedUnstagedDiffEntries.value.map { it.statusEntry })
    }

    private fun stageByDirectory(dir: String) = stageByDirectoryUseCase(dir)

    private fun unstageByDirectory(dir: String) = unstageByDirectoryUseCase(dir)

    fun selectEntries(
        isCtrlPressed: Boolean,
        isMetaPressed: Boolean,
        isShiftPressed: Boolean,
        diffEntries: List<TreeItem<StatusEntry>>,
        selectedEntries: List<DiffType.UncommittedDiff>,
        entry: StatusEntry,
    ) {
        val selectionType = getEntriesToSelect(
            isCtrlPressed = isCtrlPressed,
            isMetaPressed = isMetaPressed,
            isShiftPressed = isShiftPressed,
            diffEntries = diffEntries,
            selectedEntries = selectedEntries,
            entry = entry,
        )

        when (selectionType) {
            is SelectionType.AddMultipleEntries -> this.selectEntries(
                entry.entryType,
                selectionType.entries,
                addToExisting = true
            )

            is SelectionType.AppendSingleEntry -> this.selectEntries(
                entry.entryType,
                listOf(selectionType.entry),
                addToExisting = true,
            )

            is SelectionType.RemoveSingleEntry -> this.onRemoveEntriesFromSelection(
                setOf(DiffType.UncommittedDiff(selectionType.entry, entry.entryType)),
                entry.entryType,
            )

            is SelectionType.SetSingleEntry -> this.selectEntries(
                entry.entryType,
                listOf(selectionType.entry),
                addToExisting = false,
            )
        }
    }

    private fun getEntriesToSelect(
        isCtrlPressed: Boolean,
        isMetaPressed: Boolean,
        isShiftPressed: Boolean,
        diffEntries: List<TreeItem<StatusEntry>>,
        selectedEntries: List<DiffType.UncommittedDiff>,
        entry: StatusEntry,
    ): SelectionType<StatusEntry> {
        return when {
            isShiftPressed -> {
                val entries =
                    getEntriesInBetween(
                        diffEntries,
                        selectedEntries,
                        entry,
                    )

                SelectionType.AddMultipleEntries(entries)
            }

            currentOs == OS.MAC && isMetaPressed || isCtrlPressed -> {
                val isAlreadyPresent = selectedEntries.any { it.statusEntry == entry }

                if (isAlreadyPresent) {
                    SelectionType.RemoveSingleEntry(entry)
                } else {
                    SelectionType.AppendSingleEntry(entry)
                }
            }

            else -> SelectionType.SetSingleEntry(entry)
        }
    }

    private fun getEntriesInBetween(
        diffEntries: List<TreeItem<StatusEntry>>,
        selectedEntries: List<DiffType>,
        entry: StatusEntry,
    ): List<StatusEntry> {
        val entries = diffEntries
            .filterIsInstance<TreeItem.File<StatusEntry>>()
            .map { it.data }

        val last = selectedEntries.lastOrNull()

        return if (last == null) {
            listOf(entry)
        } else {
            // Should always be uncommitted diff at this point
            val statusEntry = (last as DiffType.UncommittedDiff).statusEntry
            val lastItemIndex = entries.indexOf(statusEntry)
            val selectedItemIndex = entries.indexOf(entry)

            val entriesToSelect =
                entries.subList(min(lastItemIndex, selectedItemIndex), max(lastItemIndex, selectedItemIndex) + 1)

            entriesToSelect
        }
    }

    private fun selectEntries(entryType: EntryType, entries: List<StatusEntry>, addToExisting: Boolean) {
        val newValue = addSelectedDiffUseCase(
            diffSelected.value,
            entries.map {
                DiffType.UncommittedDiff(
                    statusEntry = it,
                    entryType = entryType,
                )
            },
            addToExisting,
            entryType,
        )

        onDiffSelected(newValue)
    }


    private fun stageAll() {
        val entries = selectedUnstagedDiffEntries
            .value
            .ifEmpty { null }
            ?.map { it.statusEntry }
            ?.nullIf { it.count() == 1 }

        stageAllUseCase(entries)
    }

    private fun discardStaged(statusEntries: List<StatusEntry>) {
        discardEntriesUseCase(statusEntries, isStaged = true)
    }

    private fun discardUnstaged(statusEntries: List<StatusEntry>) {
        discardEntriesUseCase(statusEntries, isStaged = false)
    }

    private fun stage(statusEntry: StatusEntry) = stageUseCase(statusEntry)
    private fun unstage(statusEntry: StatusEntry) = unstageUseCase(statusEntry)

    private fun unstageAll() {
        val entries = selectedStagedDiffEntries
            .value
            .ifEmpty { null }
            ?.map { it.statusEntry }
            ?.nullIf { it.count() == 1 }

        unstageAllUseCase(entries)
    }

    fun addStagedSearchToCloseableView() {
        addSearchToCloseView(CloseableView.STAGED_CHANGES_SEARCH)
    }

    private fun removeStagedSearchToCloseableView() {
        removeSearchFromCloseView(CloseableView.STAGED_CHANGES_SEARCH)
    }

    fun addUnstagedSearchToCloseableView() {
        addSearchToCloseView(CloseableView.UNSTAGED_CHANGES_SEARCH)
    }

    private fun removeUnstagedSearchToCloseableView() {
        removeSearchFromCloseView(CloseableView.UNSTAGED_CHANGES_SEARCH)
    }

    private fun removeSearchFromCloseView(view: CloseableView) = viewModelScope.launch {
        removeCloseableView(view)
    }

    private fun collapseAllDirectories() = viewModelScope.launch {
        val status = repositoryDataRepository.status.first().dataOrNull()
        val filePaths = (status?.staged.orEmpty() + status?.unstaged.orEmpty()).map { it.filePath }

        treeContractedDirectories.value = allDirectoriesOf(filePaths)
    }

    fun toggleTreeDirectoryVisibility(directoryPath: String) {
        val contractedDirectories = treeContractedDirectories.value

        if (contractedDirectories.contains(directoryPath)) {
            treeContractedDirectories.value -= directoryPath
        } else {
            treeContractedDirectories.value += directoryPath
        }
    }


    private fun addSearchToCloseView(view: CloseableView) = viewModelScope.launch {
        addCloseableView(view)
    }

    private fun continueRebase(message: String) = viewModelScope.launch {
        continueRebaseUseCase(
            message = message,
            isAmendRebaseInteractive = isAmendRebaseInteractive.value,
            repositoryState = repositoryDataRepository.repositoryState.value.dataOrNull() ?: RepositoryState.SAFE,
            rebaseInteractiveState = rebaseInteractiveState.value,
            onIdentityRequest = { getIdentity() }
        )
    }

    private fun abortRebase() = abortRebaseUseCase()
    private fun skipRebase() = skipRebaseUseCase()
    private fun resetRepoState() = resetRepositoryStateUseCase()

    private fun deleteFile(statusEntry: StatusEntry) = deleteFileUseCase(statusEntry.filePath)

    fun amend(isAmend: Boolean) {
        this.isAmend.value = isAmend

        // Amending loads the summary/description of the commit being amended; unchecking clears them.
        val newMessage = if (isAmend) {
            this.statusState.value.previousCommitMessage.orEmpty().trimEnd()
        } else {
            ""
        }

        updateCommitMessage(
            TextFieldValue(
                newMessage,
                selection = TextRange(newMessage.count())
            )
        )
    }

    /**
     * If the summary (first line) is left empty, the description is promoted so its first line becomes the summary.
     */
    private fun normalizeCommitMessage(message: String): String {
        val normalized = message.replace("\r\n", "\n")
        val lines = normalized.lines()

        return if (lines.firstOrNull().isNullOrBlank()) {
            lines.dropWhile { it.isBlank() }.joinToString("\n")
        } else {
            normalized
        }
    }

    fun amendRebaseInteractive(isAmend: Boolean) {
        isAmendRebaseInteractive.value = isAmend
    }

    fun commit(rawMessage: String, pushAfterCommit: Boolean = false) = viewModelScope.launch {
        val message = normalizeCommitMessage(rawMessage)
        val amend = isAmend.value

        val personIdent = getIdentity()

        // Unstaged files are not affected by the commit, so if there are none now, there won't be any uncommitted
        // changes left after committing. This has to be checked before committing, as the status is refreshed
        // asynchronously once the commit has finished.
        val hasUnstagedFiles = statusState.value.hasUnstagedFiles

        // If someone clicks on commit before persisting the message (as it has a delay), cancel it.
        val hadOngoingPersistJob = persistMessageJob?.isActive == true
        persistMessageJob?.cancelAndJoin()

        val doCommitResult = doCommitUseCase(message, amend, personIdent).await()

        if (doCommitResult is Either.Ok) {
            updateCommitMessage(TextFieldValue(""))
            isAmend.value = false

            if (pushAfterCommit) {
                pushBranchUseCase(force = false, pushTags = false)
            }

            if (!hasUnstagedFiles) {
                onCommitWithoutRemainingChanges(doCommitResult.value)
            }
        } else {
            // If committing failed and the message was going to be persisted before the commit, restart the
            // persistence task
            if (hadOngoingPersistJob) {
                persistMessage(rawMessage)
            }
        }
    }

    private suspend fun getIdentity(): Identity? {
        val author = when (val data = getAuthorUseCase()) {
            is Either.Err -> AuthorInfo(Identity(null, null), Identity(null, null))
            is Either.Ok -> data.value
        }

        return if (
            author.repositoryIdentity.name.isNullOrEmpty() && author.globalIdentity.name.isNullOrEmpty() ||
            author.repositoryIdentity.email.isNullOrEmpty() && author.globalIdentity.email.isNullOrEmpty()
        ) {
            commitAuthorRequestHolder.setStateToWaiting(author)

            var committerData = committerDataRequestState.value

            while (committerData is CommitterDataRequestState.WaitingInput) {
                committerData = committerDataRequestState.value
            }

            if (committerData is CommitterDataRequestState.Accepted) {
                val authorInfo = committerData.authorInfo

                if (committerData.persist) {
                    saveAuthorUseCase(authorInfo)
                }

                Identity(authorInfo.globalIdentity.name.orEmpty(), authorInfo.globalIdentity.email.orEmpty())
            } else {
                throw CancellationException("Author info request cancelled")
            }
        } else
            null
    }

}