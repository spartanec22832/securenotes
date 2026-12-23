package com.sfedu.securenotes.feature.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.sfedu.securenotes.domain.model.AppFailure
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

internal sealed interface NoteEditorUiState {
    data object Loading : NoteEditorUiState
    data class Editing(
        val title: String,
        val body: String,
        val revision: Long,
        val isPreview: Boolean = false
    ) : NoteEditorUiState
    data class Protected(val title: String) : NoteEditorUiState
    data class Error(val failure: AppFailure? = null) : NoteEditorUiState
    data object Saved : NoteEditorUiState
}

internal class NoteEditorViewModel(
    private val noteId: UUID,
    private val ordinaryNoteUseCases: OrdinaryNoteUseCases
) : ViewModel() {

    private val _uiState = MutableStateFlow<NoteEditorUiState>(NoteEditorUiState.Loading)
    val uiState: StateFlow<NoteEditorUiState> = _uiState.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _uiState.value = NoteEditorUiState.Loading
            val summary = findSummary()
            if (summary == null) {
                _uiState.value = NoteEditorUiState.Error(AppFailure.NOT_FOUND)
                return@launch
            }
            if (summary.isProtected) {
                _uiState.value = NoteEditorUiState.Protected(summary.title)
                return@launch
            }
            when (val bodyResult = ordinaryNoteUseCases.loadBody(noteId)) {
                is AppResult.Success -> {
                    val snapshot = bodyResult.value
                    _uiState.value = NoteEditorUiState.Editing(
                        title = summary.title,
                        body = snapshot.markdown,
                        revision = snapshot.revision
                    )
                }
                is AppResult.Failure -> {
                    if (bodyResult.reason == AppFailure.ACCESS_DENIED) {
                        _uiState.value = NoteEditorUiState.Protected(summary.title)
                    } else {
                        _uiState.value = NoteEditorUiState.Error(bodyResult.reason)
                    }
                }
            }
        }
    }

    private suspend fun findSummary(): NoteSummary? =
        ordinaryNoteUseCases.observeSummaries().first().firstOrNull { it.id == noteId }

    fun onTitleChange(newTitle: String) {
        val current = _uiState.value
        if (current is NoteEditorUiState.Editing) {
            _uiState.value = current.copy(title = newTitle)
        }
    }

    fun onBodyChange(newBody: String) {
        val current = _uiState.value
        if (current is NoteEditorUiState.Editing) {
            _uiState.value = current.copy(body = newBody)
        }
    }

    fun togglePreview() {
        val current = _uiState.value
        if (current is NoteEditorUiState.Editing) {
            _uiState.value = current.copy(isPreview = !current.isPreview)
        }
    }

    fun save() {
        viewModelScope.launch {
            val current = _uiState.value
            if (current !is NoteEditorUiState.Editing) return@launch

            // 1. Сохраняем тело
            val bodyResult = ordinaryNoteUseCases.saveBody(
                noteId = noteId,
                markdown = current.body,
                expectedRevision = current.revision
            )
            when (bodyResult) {
                is AppResult.Failure -> {
                    _uiState.value = NoteEditorUiState.Error(bodyResult.reason)
                    return@launch
                }
                is AppResult.Success -> {
                    val newRevision: Long = bodyResult.value

                    // 2. Если заголовок изменился — сохраняем его
                    val summary = findSummary()
                    if (summary != null && summary.title != current.title) {
                        val renameResult = ordinaryNoteUseCases.renameNote(
                            noteId = noteId,
                            title = current.title,
                            expectedRevision = newRevision
                        )
                        when (renameResult) {
                            is AppResult.Failure -> {
                                _uiState.value = NoteEditorUiState.Error(renameResult.reason)
                                return@launch
                            }
                            is AppResult.Success -> Unit
                        }
                    }

                    _uiState.value = NoteEditorUiState.Saved
                }
            }
        }
    }

    class Factory(
        private val noteId: UUID,
        private val ordinaryNoteUseCases: OrdinaryNoteUseCases
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(NoteEditorViewModel::class.java))
            return NoteEditorViewModel(noteId, ordinaryNoteUseCases) as T
        }
    }
}