package com.sfedu.securenotes.feature.notes

internal object NotesRoutes {
    const val LIST = "notes_list"
    const val DETAIL = "note/{noteId}"
    const val EDITOR = "note_editor/{noteId}"
    const val NOTE_ID_ARG = "noteId"

    fun detail(noteId: String): String = "note/$noteId"
    fun editor(noteId: String): String = "note_editor/$noteId"
}