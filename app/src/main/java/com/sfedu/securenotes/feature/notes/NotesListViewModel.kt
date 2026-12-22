package com.sfedu.securenotes.feature.notes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.sfedu.securenotes.domain.model.AppResult
import com.sfedu.securenotes.domain.model.CreateNoteInput
import com.sfedu.securenotes.domain.model.NoteSummary
import com.sfedu.securenotes.domain.usecase.OrdinaryNoteUseCases
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

internal sealed interface NotesListUiState {
    data object Loading : NotesListUiState
    data object Empty : NotesListUiState
    data class Success(val notes: List<NoteSummary>) : NotesListUiState
    data class Error(val message: String? = null) : NotesListUiState
}

internal class NotesListViewModel(
    private val ordinaryNoteUseCases: OrdinaryNoteUseCases
) : ViewModel() {

    private val _uiState = MutableStateFlow<NotesListUiState>(NotesListUiState.Loading)
    val uiState: StateFlow<NotesListUiState> = _uiState.asStateFlow()

    private val _isCreating = MutableStateFlow(false)
    val isCreating: StateFlow<Boolean> = _isCreating.asStateFlow()

    private val _createdNoteId = MutableStateFlow<UUID?>(null)
    val createdNoteId: StateFlow<UUID?> = _createdNoteId.asStateFlow()

    init {
        observeNotes()
    }

    fun observeNotes() {
        viewModelScope.launch {
            ordinaryNoteUseCases.observeSummaries()
                .catch {
                    _uiState.value = NotesListUiState.Error(it.message)
                }
                .collect { notes ->
                    _uiState.value = if (notes.isEmpty()) {
                        NotesListUiState.Empty
                    } else {
                        NotesListUiState.Success(notes)
                    }
                }
        }
    }

    fun createNote() {
        if (_isCreating.value) return
        viewModelScope.launch {
            _isCreating.value = true
            when (
                val result = ordinaryNoteUseCases.create(
                    CreateNoteInput(
                        title = "",
                        markdown = ""
                    )
                )
            ) {
                is AppResult.Success -> {
                    _createdNoteId.value = result.value
                }
                is AppResult.Failure -> {
                    _uiState.update { current ->
                        if (current is NotesListUiState.Success || current is NotesListUiState.Empty) {
                            NotesListUiState.Error(result.reason.name)
                        } else {
                            current
                        }
                    }
                }
            }
            _isCreating.value = false
        }
    }

    fun consumeCreatedNoteId() {
        _createdNoteId.value = null
    }

    class Factory(
        private val ordinaryNoteUseCases: OrdinaryNoteUseCases
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(NotesListViewModel::class.java))
            return NotesListViewModel(ordinaryNoteUseCases) as T
        }
    }
}