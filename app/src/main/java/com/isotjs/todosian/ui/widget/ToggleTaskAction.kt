package com.isotjs.todosian.ui.widget

import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import androidx.core.net.toUri
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import com.isotjs.todosian.TodosianApplication
import com.isotjs.todosian.data.model.Todo
import com.isotjs.todosian.utils.MarkdownParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@Keep
class ToggleTaskAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val categoryUriString = parameters[PARAM_CATEGORY_URI] ?: return
        val lineIndex = parameters[PARAM_LINE_INDEX] ?: return
        val expectedText = parameters[PARAM_TODO_TEXT] ?: return
        val expectedIdentity = parameters[PARAM_TODO_IDENTITY] ?: ""

        Log.d(TAG, "Toggle requested for line=$lineIndex")

        val app = context.applicationContext as? TodosianApplication
        val fileRepository = app?.fileRepository
        val settingsRepository = app?.appSettingsRepository
        if (fileRepository == null || settingsRepository == null) {
            Log.w(TAG, "Unable to access application repositories")
            return
        }

        val settings = settingsRepository.settings.first()
        Log.d(TAG, "enableTasksPluginSupport=${settings.enableTasksPluginSupport}")
        val markers = settings.toTaskMarkers()

        withContext(Dispatchers.IO) {
            val categoryUri = categoryUriString.toUri()
            
            val updateResult = fileRepository.updateLines(categoryUri) { lines ->
                val currentTodo = resolveTodoForToggle(
                    todos = MarkdownParser.parse(lines, markers),
                    identityKey = expectedIdentity,
                    expectedText = expectedText,
                )
                if (currentTodo == null) {
                    Log.w(TAG, "Todo no longer matches the widget snapshot; aborting toggle.")
                    return@updateLines null
                }
                val targetIndex = currentTodo.lineIndex

                val isCheckedKey = ActionParameters.Key<Boolean>("androidx.glance.action.ActionParameters.ToggleableStateKey")
                val intendedState = parameters[isCheckedKey]
                if (intendedState != null && currentTodo.isDone == intendedState) {
                    Log.d(TAG, "Line is already in intended state ($intendedState). Ignoring toggle.")
                    return@updateLines null
                }

                val updatedLines = MarkdownParser.tryToggleTodoWithSubtasks(
                    lines = lines,
                    lineIndex = targetIndex,
                    enableTasksPlugin = settings.enableTasksPluginSupport,
                    markers = markers,
                    moveToBottomOnDoneChange = settings.moveToggledTodosToBottom,
                )
                if (updatedLines == null) {
                    Log.w(TAG, "Unable to toggle line $targetIndex")
                }
                updatedLines
            }

            if (updateResult.isFailure) {
                Log.w(TAG, "Failed to write toggled line", updateResult.exceptionOrNull())
                return@withContext
            }

            // No explicit refresh needed here: the write already scheduled a debounced widget
            // refresh through the repository, which pushes the fresh snapshot to the widget.
            Log.d(TAG, "Toggled line successfully; widget refresh scheduled by repository")
        }
    }

    companion object {
        private const val TAG = "ToggleTaskAction"
        val PARAM_CATEGORY_URI = ActionParameters.Key<String>("category_uri")
        val PARAM_LINE_INDEX = ActionParameters.Key<Int>("line_index")
        val PARAM_TODO_IDENTITY = ActionParameters.Key<String>("todo_identity")
        val PARAM_TODO_TEXT = ActionParameters.Key<String>("todo_text")
    }
}

internal fun resolveTodoForToggle(
    todos: List<Todo>,
    identityKey: String,
    expectedText: String,
): Todo? {
    if (identityKey.isNotEmpty()) {
        val matches = todos.filter { it.identityKey == identityKey && it.text == expectedText }
        return matches.singleOrNull()
    }
    // Widget snapshots written before identity keys existed can still match a unique task by text.
    return todos.filter { it.text == expectedText }.singleOrNull()
}
