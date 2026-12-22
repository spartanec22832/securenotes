package com.sfedu.securenotes.feature.notes

internal object NotesRoutes {
    const val LIST = "notes_list"
    const val DETAIL = "note/{noteId}"

    fun detail(noteId: String): String = "note/$noteId"

    const val NOTE_ID_ARG = "noteId"
}