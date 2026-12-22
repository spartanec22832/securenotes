package com.sfedu.securenotes.feature.notes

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

internal sealed interface NoteDetailUiState {
    data object Loading : NoteDetailUiState
    data class Ordinary(
        val title: String,
        val body: String,
        val isFavorite: Boolean
    ) : NoteDetailUiState
    data class ProtectedLocked(
        val title: String,
        val isFavorite: Boolean
    ) : NoteDetailUiState
    data class Error(val failure: AppFailure? = null) : NoteDetailUiState
}

internal class NoteDetailViewModel(
    private val noteId: UUID,
    private val ordinaryNoteUseCases: OrdinaryNoteUseCases
) : ViewModel() {

    private val _uiState = MutableStateFlow<NoteDetailUiState>(NoteDetailUiState.Loading)
    val uiState: StateFlow<NoteDetailUiState> = _uiState.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _uiState.value = NoteDetailUiState.Loading
            val summary = findSummary()
            if (summary == null) {
                _uiState.value = NoteDetailUiState.Error(AppFailure.NOT_FOUND)
                return@launch
            }
            if (summary.isProtected) {
                _uiState.value = NoteDetailUiState.ProtectedLocked(
                    title = summary.title,
                    isFavorite = summary.isFavorite
                )
                return@launch
            }
            when (val bodyResult = ordinaryNoteUseCases.loadBody(noteId)) {
                is AppResult.Success -> {
                    _uiState.value = NoteDetailUiState.Ordinary(
                        title = summary.title,
                        body = bodyResult.value.markdown,
                        isFavorite = summary.isFavorite
                    )
                }
                is AppResult.Failure -> {
                    if (bodyResult.reason == AppFailure.ACCESS_DENIED) {
                        _uiState.value = NoteDetailUiState.ProtectedLocked(
                            title = summary.title,
                            isFavorite = summary.isFavorite
                        )
                    } else {
                        _uiState.value = NoteDetailUiState.Error(bodyResult.reason)
                    }
                }
            }
        }
    }

    private suspend fun findSummary(): NoteSummary? =
        ordinaryNoteUseCases.observeSummaries().first().firstOrNull { it.id == noteId }

    class Factory(
        private val noteId: UUID,
        private val ordinaryNoteUseCases: OrdinaryNoteUseCases
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(NoteDetailViewModel::class.java))
            return NoteDetailViewModel(noteId, ordinaryNoteUseCases) as T
        }
    }
}