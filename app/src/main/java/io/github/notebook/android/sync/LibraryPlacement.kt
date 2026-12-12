package io.github.notebook.android.sync

import io.github.notebook.android.data.ApiNotebookEntity
import io.github.notebook.android.data.FolderEntity

// Desktop workspaceNavigation.ts reserves this notebook for quick capture.
// A separate section ID leaves existing user-created folders named 待处理 alone.
internal const val PENDING_NOTEBOOK_ID = "0b7d5e1a-4c2f-4e8a-9d3b-70656e64696e"
internal const val CAPTURE_SECTION_ID = "f3027647-df35-43ed-a1ac-fbfd3278290e"

/**
 * The synced notebook a library created on the phone belongs to: the one most
 * existing libraries are in, else the first known notebook. Only with nothing
 * synced yet does it fall back to the local default "personal" (which the
 * desktop app adopts into its main notebook).
 */
fun notebookForNewLibrary(folders: List<FolderEntity>, notebooks: List<ApiNotebookEntity>): String {
    val live = notebooks.filter { it.id != PENDING_NOTEBOOK_ID && it.deletedAt == null && !it.id.startsWith("private-") }
    val liveIds = live.map { it.id }.toSet()
    folders.filter { it.type == "noteFolder" && it.notebookId in liveIds }
        .groupingBy { it.notebookId }.eachCount()
        .maxByOrNull { it.value }?.key?.let { return it }
    return live.minByOrNull { it.sortOrder }?.id ?: "personal"
}
