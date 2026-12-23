package com.sfedu.securenotes.app

import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.sfedu.securenotes.feature.editor.NoteEditorScreen
import com.sfedu.securenotes.feature.editor.NoteEditorViewModel
import com.sfedu.securenotes.feature.notes.NoteDetailScreen
import com.sfedu.securenotes.feature.notes.NoteDetailViewModel
import com.sfedu.securenotes.feature.notes.NotesListScreen
import com.sfedu.securenotes.feature.notes.NotesListViewModel
import com.sfedu.securenotes.feature.notes.NotesRoutes
import com.sfedu.securenotes.ui.theme.SecureNotesTheme
import java.util.UUID

@Composable
internal fun SecureNotesApp() {
    val context = LocalContext.current
    val container = remember {
        (context.applicationContext as SecureNotesApplication).container
    }
    val navController = rememberNavController()

    SecureNotesTheme {
        Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
            NavHost(
                navController = navController,
                startDestination = NotesRoutes.LIST,
                modifier = Modifier
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
            ) {
                composable(NotesRoutes.LIST) {
                    val listViewModel: NotesListViewModel = viewModel(
                        factory = NotesListViewModel.Factory(container.ordinaryNoteUseCases)
                    )
                    NotesListScreen(
                        viewModel = listViewModel,
                        onOpenNote = { noteId ->
                            navController.navigate(NotesRoutes.detail(noteId.toString())) {
                                launchSingleTop = true
                            }
                        }
                    )
                }

                composable(
                    route = NotesRoutes.DETAIL,
                    arguments = listOf(
                        navArgument(NotesRoutes.NOTE_ID_ARG) { type = NavType.StringType }
                    )
                ) { entry ->
                    val noteId = UUID.fromString(
                        entry.arguments?.getString(NotesRoutes.NOTE_ID_ARG)
                    )
                    val detailViewModel: NoteDetailViewModel = viewModel(
                        factory = NoteDetailViewModel.Factory(
                            noteId = noteId,
                            ordinaryNoteUseCases = container.ordinaryNoteUseCases
                        )
                    )
                    NoteDetailScreen(
                        viewModel = detailViewModel,
                        onBack = { navController.popBackStack() },
                        onEditNote = {
                            navController.navigate(NotesRoutes.editor(noteId.toString())) {
                                launchSingleTop = true
                            }
                        }
                    )
                }

                composable(
                    route = NotesRoutes.EDITOR,
                    arguments = listOf(
                        navArgument(NotesRoutes.NOTE_ID_ARG) { type = NavType.StringType }
                    )
                ) { entry ->
                    val noteId = UUID.fromString(
                        entry.arguments?.getString(NotesRoutes.NOTE_ID_ARG)
                    )
                    val editorViewModel: NoteEditorViewModel = viewModel(
                        factory = NoteEditorViewModel.Factory(
                            noteId = noteId,
                            ordinaryNoteUseCases = container.ordinaryNoteUseCases
                        )
                    )
                    NoteEditorScreen(
                        viewModel = editorViewModel,
                        onBack = { navController.popBackStack() },
                        onSaved = { navController.popBackStack() }
                    )
                }
            }
        }
    }
}