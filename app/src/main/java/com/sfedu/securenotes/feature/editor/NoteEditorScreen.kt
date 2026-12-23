package com.sfedu.securenotes.feature.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sfedu.securenotes.R
import com.sfedu.securenotes.domain.model.AppFailure
import dev.jeziellago.compose.markdowntext.MarkdownText

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteEditorScreen(
    viewModel: NoteEditorViewModel,
    onBack: () -> Unit,
    onSaved: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(uiState) {
        if (uiState is NoteEditorUiState.Saved) {
            onSaved()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.note_editor_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.note_editor_back)
                        )
                    }
                },
                actions = {
                    val state = uiState
                    if (state is NoteEditorUiState.Editing) {
                        IconButton(onClick = { viewModel.togglePreview() }) {
                            Icon(
                                imageVector = if (state.isPreview) Icons.Default.Edit else Icons.Default.Visibility,
                                contentDescription = if (state.isPreview) {
                                    stringResource(R.string.note_editor_edit)
                                } else {
                                    stringResource(R.string.note_editor_preview)
                                }
                            )
                        }
                        IconButton(onClick = { viewModel.save() }) {
                            Icon(
                                imageVector = Icons.Default.Save,
                                contentDescription = stringResource(R.string.note_editor_save)
                            )
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        when (val state = uiState) {
            NoteEditorUiState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
            is NoteEditorUiState.Editing -> {
                if (state.isPreview) {
                    MarkdownPreview(
                        title = state.title,
                        body = state.body,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    )
                } else {
                    EditorFields(
                        title = state.title,
                        body = state.body,
                        onTitleChange = viewModel::onTitleChange,
                        onBodyChange = viewModel::onBodyChange,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    )
                }
            }
            is NoteEditorUiState.Protected -> {
                ProtectedContent(
                    title = state.title,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                )
            }
            is NoteEditorUiState.Error -> {
                ErrorContent(
                    failure = state.failure,
                    onRetry = { viewModel.load() },
                    onBack = onBack,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                )
            }
            NoteEditorUiState.Saved -> {
                // LaunchedEffect уже вызвал onSaved
            }
        }
    }
}

@Composable
private fun EditorFields(
    title: String,
    body: String,
    onTitleChange: (String) -> Unit,
    onBodyChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedTextField(
            value = title,
            onValueChange = onTitleChange,
            label = { Text(stringResource(R.string.note_editor_title_hint)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        OutlinedTextField(
            value = body,
            onValueChange = onBodyChange,
            label = { Text(stringResource(R.string.note_editor_body_hint)) },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            minLines = 10
        )
    }
}

@Composable
private fun MarkdownPreview(
    title: String,
    body: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = title.ifBlank { stringResource(R.string.notes_untitled) },
            style = MaterialTheme.typography.headlineSmall
        )
        MarkdownText(
            markdown = body.ifBlank { stringResource(R.string.note_detail_empty_body) }
        )
    }
}

@Composable
private fun ProtectedContent(
    title: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = title.ifBlank { stringResource(R.string.notes_untitled) },
            style = MaterialTheme.typography.headlineSmall
        )
        Text(
            text = stringResource(R.string.note_editor_protected_message),
            style = MaterialTheme.typography.bodyLarge
        )
    }
}

@Composable
private fun ErrorContent(
    failure: AppFailure?,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = when (failure) {
                AppFailure.NOT_FOUND -> stringResource(R.string.note_editor_error_not_found)
                AppFailure.CONFLICT -> stringResource(R.string.note_editor_error_conflict)
                else -> stringResource(R.string.note_editor_error_generic)
            },
            style = MaterialTheme.typography.bodyLarge
        )
        Button(onClick = onRetry) {
            Text(stringResource(R.string.retry))
        }
        Button(onClick = onBack) {
            Text(stringResource(R.string.back))
        }
    }
}