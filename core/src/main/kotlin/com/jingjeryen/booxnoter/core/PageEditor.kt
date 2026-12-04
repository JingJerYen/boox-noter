package com.jingjeryen.booxnoter.core

/** A reversible change to one page. */
sealed interface PageEdit {
    /** Area of the page that must be redrawn after applying or reverting this edit. */
    val bounds: Box

    data class Add(val strokes: List<Stroke>) : PageEdit {
        override val bounds get() = strokes.fold(Box.EMPTY) { b, s -> b.union(s.bounds) }
    }

    data class Remove(val strokes: List<Stroke>) : PageEdit {
        override val bounds get() = strokes.fold(Box.EMPTY) { b, s -> b.union(s.bounds) }
    }

    /** Same ids, new geometry (lasso move/scale/rotate). */
    data class Replace(val before: List<Stroke>, val after: List<Stroke>) : PageEdit {
        override val bounds get() = (before + after).fold(Box.EMPTY) { b, s -> b.union(s.bounds) }
    }

    /** [removed] go and [added] (new ids) take their place, as one undo step (partial erase). */
    data class Swap(val removed: List<Stroke>, val added: List<Stroke>) : PageEdit {
        override val bounds get() = (removed + added).fold(Box.EMPTY) { b, s -> b.union(s.bounds) }
    }

    fun inverse(): PageEdit = when (this) {
        is Add -> Remove(strokes)
        is Remove -> Add(strokes)
        is Replace -> Replace(after, before)
        is Swap -> Swap(added, removed)
    }
}

/** Receives every change actually applied to a page (persistence, recording log). */
interface PageListener {
    fun onEdit(edit: PageEdit, isUndoOrRedo: Boolean)
}

/**
 * Applies edits to a [PageContent] and keeps that page's own undo/redo history.
 * History lives in memory only (SPEC §3.7): it is dropped with the page editor.
 */
class PageEditor(
    val page: PageContent,
    private val listener: PageListener? = null,
    private val maxUndo: Int = 50,
) {
    private val undoStack = ArrayDeque<PageEdit>()
    private val redoStack = ArrayDeque<PageEdit>()

    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()

    fun apply(edit: PageEdit) {
        perform(edit)
        undoStack.addLast(edit)
        if (undoStack.size > maxUndo) undoStack.removeFirst()
        redoStack.clear()
        listener?.onEdit(edit, isUndoOrRedo = false)
    }

    /** Reverts the last edit and returns the change that was performed, or null. */
    fun undo(): PageEdit? {
        val e = undoStack.removeLastOrNull() ?: return null
        val inv = e.inverse()
        perform(inv)
        redoStack.addLast(e)
        listener?.onEdit(inv, isUndoOrRedo = true)
        return inv
    }

    fun redo(): PageEdit? {
        val e = redoStack.removeLastOrNull() ?: return null
        perform(e)
        undoStack.addLast(e)
        listener?.onEdit(e, isUndoOrRedo = true)
        return e
    }

    private fun perform(e: PageEdit) {
        when (e) {
            is PageEdit.Add -> page.addAll(e.strokes)
            is PageEdit.Remove -> e.strokes.forEach { page.remove(it.id) }
            is PageEdit.Replace -> page.replace(e.after)
            is PageEdit.Swap -> { e.removed.forEach { page.remove(it.id) }; page.addAll(e.added) }
        }
    }
}
