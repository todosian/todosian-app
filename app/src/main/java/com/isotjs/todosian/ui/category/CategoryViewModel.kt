package com.isotjs.todosian.ui.category

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.isotjs.todosian.R
import com.isotjs.todosian.data.FileRepository
import com.isotjs.todosian.data.model.Todo
import com.isotjs.todosian.data.settings.AppSettingsRepository
import com.isotjs.todosian.ui.components.awaitMinimumPullRefreshDuration
import com.isotjs.todosian.utils.MarkdownParser
import com.isotjs.todosian.utils.TaskMarkers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class CategoryUiState(
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val title: String = "",
    val activeTodos: List<Todo> = emptyList(),
    val completedTodos: List<Todo> = emptyList(),
    val lines: List<String> = emptyList(),
    val moveTargets: List<MoveTarget>? = null,
    val isLoadingMoveTargets: Boolean = false,
    val isArchived: Boolean = false,
)

data class MoveTarget(
    val title: String,
    val uri: Uri,
)

class CategoryViewModel(
    private val fileRepository: FileRepository,
    private val categoryUri: Uri,
    private val appSettingsRepository: AppSettingsRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CategoryUiState(isLoading = true))
    val uiState: StateFlow<CategoryUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<Event>()
    val events = _events.asSharedFlow()

    private val inFlightWrites = AtomicInteger(0)
    private val pendingRefreshFromObserver = AtomicBoolean(false)

    init {
        observeExternalChanges()
        refreshFromDisk(showLoading = true)
    }

    private fun observeExternalChanges() {        @OptIn(FlowPreview::class)
        viewModelScope.launch {
            fileRepository.observeDocumentChanges(categoryUri)
                .debounce(250)
                .catch {
                    // TODO: Pull to refresh.
                }
                .collectLatest {
                    if (inFlightWrites.get() > 0) {
                        pendingRefreshFromObserver.set(true)
                        return@collectLatest
                    }
                    refreshFromDisk(showLoading = false)
                }
        }
    }

    fun refreshFromDisk(showLoading: Boolean = false, pullRefresh: Boolean = false) {
        if (pullRefresh && _uiState.value.isRefreshing) return
        viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            if (pullRefresh) {
                _uiState.value = _uiState.value.copy(isRefreshing = true)
            }
            try {
                val markers = currentMarkers()
                if (showLoading) {
                    _uiState.value = _uiState.value.copy(isLoading = true)
                }

                val isArchived = fileRepository.isCategoryArchived(categoryUri)
                val nameResult = fileRepository.getDisplayName(categoryUri)
                val title = nameResult.getOrNull()?.removeSuffix(".md").orEmpty()

                val linesResult = fileRepository.readLines(categoryUri)
                if (linesResult.isFailure) {
                    _events.emit(Event.ShowMessage(R.string.error_read_failed))
                    _uiState.value = _uiState.value.copy(isLoading = false, title = title)
                    return@launch
                }

                val lines = linesResult.getOrThrow()
                if (!showLoading && lines == _uiState.value.lines && isArchived == _uiState.value.isArchived) {
                    return@launch
                }

                val todos = MarkdownParser.parse(lines, markers)
                val (completed, active) = todos.partition { it.isDone }

                _uiState.value = CategoryUiState(
                    isLoading = false,
                    isRefreshing = _uiState.value.isRefreshing,
                    title = title,
                    activeTodos = active.sortedBy { it.lineIndex },
                    completedTodos = completed.sortedBy { it.lineIndex },
                    lines = lines,
                    moveTargets = _uiState.value.moveTargets,
                    isArchived = isArchived,
                )
            } finally {
                if (pullRefresh) {
                    awaitMinimumPullRefreshDuration(startedAt)
                    _uiState.value = _uiState.value.copy(isRefreshing = false)
                }
            }
        }
    }

    fun loadMoveTargets() {
        val state = _uiState.value
        if (state.moveTargets != null || state.isLoadingMoveTargets) return

        _uiState.value = state.copy(isLoadingMoveTargets = true)
        viewModelScope.launch {
            val targets = fileRepository.getCategories()
                .getOrElse { emptyList() }
                .filterNot { it.uri == categoryUri }
                .map { MoveTarget(title = it.displayName, uri = it.uri) }
                .sortedBy { it.title.lowercase() }

            _uiState.value = _uiState.value.copy(
                moveTargets = targets,
                isLoadingMoveTargets = false,
            )
        }
    }

    /** Toggles [todo] between open and done, or sets [newStatus] when given. */
    fun toggleTodo(todo: Todo, enableTasksPluginSupport: Boolean, newStatus: Char? = null) {
        viewModelScope.launch {
            val settings = appSettingsRepository.settings.first()
            val markers = settings.toTaskMarkers()
            val previousLines = _uiState.value.lines
            val currentTodo = resolveCurrentTodo(todo, previousLines, markers) ?: run {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }
            val newLines = if (newStatus == null) {
                MarkdownParser.tryToggleTodoWithSubtasks(
                    lines = previousLines,
                    lineIndex = currentTodo.lineIndex,
                    enableTasksPlugin = enableTasksPluginSupport,
                    markers = markers,
                    moveToBottomOnDoneChange = settings.moveToggledTodosToBottom,
                )
            } else {
                MarkdownParser.tryToggleLine(
                    lines = previousLines,
                    lineIndex = currentTodo.lineIndex,
                    enableTasksPlugin = enableTasksPluginSupport,
                    markers = markers,
                    newStatus = newStatus,
                    moveToBottomOnDoneChange = settings.moveToggledTodosToBottom,
                )
            }
            if (newLines == null) {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }

            applyLines(newLines, markers)

            inFlightWrites.incrementAndGet()
            try {
                val write = fileRepository.writeLines(categoryUri, newLines)
                if (write.isFailure) {
                    if (_uiState.value.lines == newLines) {
                        applyLines(previousLines, markers)
                    }
                    _events.emit(Event.ShowMessage(R.string.error_write_failed))
                }
            } finally {
                onWriteFinishedMaybeRefresh()
            }
        }
    }

    fun addTodo(
        text: String,
        meta: MarkdownParser.TasksMeta?,
        enableTasksPluginSupport: Boolean,
        addAtStart: Boolean = false,
        notes: List<String> = emptyList(),
    ) {
        viewModelScope.launch {
            val markers = currentMarkers()
            val previousLines = _uiState.value.lines
            val newLines = MarkdownParser.addTodo(
                lines = previousLines,
                text = text,
                meta = meta,
                enableTasksPlugin = enableTasksPluginSupport,
                addAtStart = addAtStart,
                notes = notes,
                markers = markers,
            )
            if (newLines == previousLines) return@launch

            applyLines(newLines, markers)

            inFlightWrites.incrementAndGet()
            try {
                val write = fileRepository.writeLines(categoryUri, newLines)
                if (write.isFailure) {
                    if (_uiState.value.lines == newLines) {
                        applyLines(previousLines, markers)
                    }
                    _events.emit(Event.ShowMessage(R.string.error_write_failed))
                }
            } finally {
                onWriteFinishedMaybeRefresh()
            }
        }
    }

    fun addSubTodo(
        parent: Todo,
        text: String,
        meta: MarkdownParser.TasksMeta?,
        enableTasksPluginSupport: Boolean,
    ) {
        viewModelScope.launch {
            val markers = currentMarkers()
            val previousLines = _uiState.value.lines
            val currentParent = resolveCurrentTodo(parent, previousLines, markers) ?: run {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }
            val newLines = MarkdownParser.addSubTodo(
                lines = previousLines,
                parentLineIndex = currentParent.lineIndex,
                text = text,
                meta = meta,
                enableTasksPlugin = enableTasksPluginSupport,
                markers = markers,
            )
            if (newLines == null) {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }

            applyLines(newLines, markers)

            inFlightWrites.incrementAndGet()
            try {
                val write = fileRepository.writeLines(categoryUri, newLines)
                if (write.isFailure) {
                    if (_uiState.value.lines == newLines) {
                        applyLines(previousLines, markers)
                    }
                    _events.emit(Event.ShowMessage(R.string.error_write_failed))
                }
            } finally {
                onWriteFinishedMaybeRefresh()
            }
        }
    }

    fun editTodo(
        todo: Todo,
        newText: String,
        meta: MarkdownParser.TasksMeta?,
        enableTasksPluginSupport: Boolean,
        notes: List<String>,
    ) {
        viewModelScope.launch {
            val markers = currentMarkers()
            val previousLines = _uiState.value.lines
            val currentTodo = resolveCurrentTodo(todo, previousLines, markers) ?: run {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }
            val newLines = if (enableTasksPluginSupport) {
                MarkdownParser.editTodo(
                    lines = previousLines,
                    lineIndex = currentTodo.lineIndex,
                    newText = newText,
                    meta = meta,
                    enableTasksPlugin = true,
                    markers = markers,
                )
            } else {
                val updated = MarkdownParser.tryEditTodoText(previousLines, currentTodo.lineIndex, newText, markers)
                if (updated == null) {
                    _events.emit(Event.ShowMessage(R.string.error_read_failed))
                    refreshFromDisk(showLoading = false)
                    return@launch
                }
                updated
            }
            val finalLines = MarkdownParser.tryEditTodoNotes(newLines, currentTodo.lineIndex, notes) ?: newLines

            applyLines(finalLines, markers)

            inFlightWrites.incrementAndGet()
            try {
                val write = fileRepository.writeLines(categoryUri, finalLines)
                if (write.isFailure) {
                    if (_uiState.value.lines == finalLines) {
                        applyLines(previousLines, markers)
                    }
                    _events.emit(Event.ShowMessage(R.string.error_write_failed))
                }
            } finally {
                onWriteFinishedMaybeRefresh()
            }
        }
    }

    fun deleteTodo(todo: Todo) {
        viewModelScope.launch {
            val markers = currentMarkers()
            val previousLines = _uiState.value.lines
            val currentTodo = resolveCurrentTodo(todo, previousLines, markers) ?: run {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }
            val newLines = MarkdownParser.tryDeleteTodoWithSubtasks(previousLines, currentTodo.lineIndex)
            if (newLines == null) {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }

            applyLines(newLines, markers)

            inFlightWrites.incrementAndGet()
            try {
                val write = fileRepository.writeLines(categoryUri, newLines)
                if (write.isFailure) {
                    if (_uiState.value.lines == newLines) {
                        applyLines(previousLines, markers)
                    }
                    _events.emit(Event.ShowMessage(R.string.error_write_failed))
                }
            } finally {
                onWriteFinishedMaybeRefresh()
            }
        }
    }

    fun moveTodo(todo: Todo, targetUri: Uri) {
        viewModelScope.launch {
            val markers = currentMarkers()
            val previousLines = _uiState.value.lines
            val currentTodo = resolveCurrentTodo(todo, previousLines, markers) ?: run {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }
            if (currentTodo.indentLevel > 0) {
                _events.emit(Event.ShowMessage(R.string.category_move_subtask_disabled))
                return@launch
            }
            val newLines = MarkdownParser.tryDeleteTodoWithSubtasks(previousLines, currentTodo.lineIndex)
            if (newLines == null) {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }

            applyLines(newLines, markers)

            inFlightWrites.incrementAndGet()
            try {
                val result = fileRepository.moveTodoLine(categoryUri, targetUri, currentTodo, previousLines, markers)
                if (result.isFailure) {
                    if (_uiState.value.lines == newLines) {
                        applyLines(previousLines, markers)
                    }
                    _events.emit(Event.ShowMessage(R.string.error_write_failed))
                } else {
                    _events.emit(Event.ShowMessage(R.string.category_move_success))
                }
            } finally {
                onWriteFinishedMaybeRefresh()
            }
        }
    }

    fun copyTodo(todo: Todo, targetUri: Uri) {
        viewModelScope.launch {
            val markers = currentMarkers()
            val previousLines = _uiState.value.lines
            val currentTodo = resolveCurrentTodo(todo, previousLines, markers) ?: run {
                _events.emit(Event.ShowMessage(R.string.error_read_failed))
                refreshFromDisk(showLoading = false)
                return@launch
            }
            inFlightWrites.incrementAndGet()
            try {
                val result = fileRepository.copyTodoLine(categoryUri, targetUri, currentTodo, previousLines, markers)
                if (result.isFailure) {
                    _events.emit(Event.ShowMessage(R.string.error_write_failed))
                } else {
                    _events.emit(Event.ShowMessage(R.string.category_copy_success))
                }
            } finally {
                onWriteFinishedMaybeRefresh()
            }
        }
    }

    private fun resolveCurrentTodo(todo: Todo, lines: List<String>, markers: TaskMarkers): Todo? {
        val state = _uiState.value
        val isCurrentSnapshotSelection =
            (state.activeTodos + state.completedTodos).any { it === todo }
        return MarkdownParser.resolveTodoForMutation(
            lines = lines,
            selectedTodo = todo,
            markers = markers,
            isCurrentSnapshotSelection = isCurrentSnapshotSelection,
        )
    }

    private fun onWriteFinishedMaybeRefresh() {
        val remaining = inFlightWrites.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0 && pendingRefreshFromObserver.getAndSet(false)) {
            refreshFromDisk(showLoading = false)
        }
    }

    private fun applyLines(lines: List<String>, markers: TaskMarkers) {
        val todos = MarkdownParser.parse(lines, markers)
        val (completed, active) = todos.partition { it.isDone }
        _uiState.value = _uiState.value.copy(
            activeTodos = active.sortedBy { it.lineIndex },
            completedTodos = completed.sortedBy { it.lineIndex },
            lines = lines,
            moveTargets = _uiState.value.moveTargets,
        )
    }

    private suspend fun currentMarkers(): TaskMarkers =
        appSettingsRepository.settings.first().toTaskMarkers()

    sealed interface Event {
        data class ShowMessage(@param:StringRes val messageResId: Int) : Event
    }
}
