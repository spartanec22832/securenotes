package com.sfedu.securenotes.feature.notes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sfedu.securenotes.R
import com.sfedu.securenotes.domain.model.NoteSummary
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotesListScreen(
    viewModel: NotesListViewModel,
    onOpenNote: (UUID) -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isCreating by viewModel.isCreating.collectAsStateWithLifecycle()
    val createdNoteId by viewModel.createdNoteId.collectAsStateWithLifecycle()

    LaunchedEffect(createdNoteId) {
        val id = createdNoteId ?: return@LaunchedEffect
        viewModel.consumeCreatedNoteId()
        onOpenNote(id)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.notes_title),
                        modifier = Modifier.semantics { heading() }
                    )
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { if (!isCreating) viewModel.createNote() },
                content = {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.notes_create_content_description)
                    )
                }
            )
        }
    ) { innerPadding ->
        when (val state = uiState) {
            NotesListUiState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }

            NotesListUiState.Empty -> {
                EmptyNotesContent(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    onCreate = { viewModel.createNote() },
                    isCreating = isCreating
                )
            }

            is NotesListUiState.Success -> {
                NotesListContent(
                    notes = state.notes,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    onOpenNote = onOpenNote
                )
            }

            is NotesListUiState.Error -> {
                ErrorNotesContent(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    onRetry = { viewModel.observeNotes() }
                )
            }
        }
    }
}

@Composable
private fun EmptyNotesContent(
    modifier: Modifier = Modifier,
    onCreate: () -> Unit,
    isCreating: Boolean
) {
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(R.string.notes_empty_title),
            style = MaterialTheme.typography.headlineSmall
        )
        Text(
            text = stringResource(R.string.notes_empty_subtitle),
            style = MaterialTheme.typography.bodyMedium
        )
        Button(onClick = onCreate, enabled = !isCreating) {
            Text(stringResource(R.string.notes_create))
        }
    }
}

@Composable
private fun ErrorNotesContent(
    modifier: Modifier = Modifier,
    onRetry: () -> Unit
) {
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(R.string.notes_error_title),
            style = MaterialTheme.typography.headlineSmall
        )
        Button(onClick = onRetry) {
            Text(stringResource(R.string.notes_retry))
        }
    }
}

@Composable
private fun NotesListContent(
    notes: List<NoteSummary>,
    modifier: Modifier = Modifier,
    onOpenNote: (UUID) -> Unit
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(notes, key = { it.id }) { note ->
            NoteListItem(note = note, onClick = { onOpenNote(note.id) })
        }
    }
}

@Composable
private fun NoteListItem(
    note: NoteSummary,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = note.title.ifBlank { stringResource(R.string.notes_untitled) },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (note.isProtected || note.isFavorite) {
                Row(
                    modifier = Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (note.isProtected) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = stringResource(R.string.notes_protected_badge),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (note.isFavorite) {
                        Icon(
                            imageVector = Icons.Default.Star,
                            contentDescription = stringResource(R.string.notes_favorite_badge),
                            tint = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
            }
        }
    }
}