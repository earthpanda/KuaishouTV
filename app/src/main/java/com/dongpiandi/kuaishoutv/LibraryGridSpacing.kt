package com.dongpiandi.kuaishoutv

import android.graphics.Rect
import android.view.View
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** Distributes the PlayTV library gap without adding another gap to the outer edges. */
internal class LibraryGridSpacing : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val position = parent.getChildAdapterPosition(view)
        val spans = (parent.layoutManager as? GridLayoutManager)?.spanCount ?: return
        if (position == RecyclerView.NO_POSITION || spans < 1) return
        val column = position % spans
        val gap = parent.resources.designPoints(28f)
        val start = gap * column / spans
        val end = gap - gap * (column + 1) / spans
        if (ViewCompat.getLayoutDirection(parent) == ViewCompat.LAYOUT_DIRECTION_RTL) {
            outRect.right = start
            outRect.left = end
        } else {
            outRect.left = start
            outRect.right = end
        }
        // The focused 16:9 tile grows upward from its bottom edge; reserve room for
        // that growth on the first row instead of clipping it at the list boundary.
        if (position < spans) outRect.top = parent.resources.designPoints(12f)
        outRect.bottom = gap
    }
}
