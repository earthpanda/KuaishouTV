package com.dongpiandi.kuaishoutv

import android.widget.ImageView
import androidx.leanback.widget.VerticalGridView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy

internal object CardImageLoader {
    fun loadCover(view: ImageView, url: String?) {
        if (url.isNullOrBlank()) { clear(view); return }
        Glide.with(view)
            .load(url)
            .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
            .dontTransform()
            .dontAnimate()
            .into(view)
    }

    fun loadAvatar(view: ImageView, url: String?) {
        if (url.isNullOrBlank()) { clear(view); return }
        Glide.with(view).load(url).circleCrop().dontAnimate().into(view)
    }

    fun clear(view: ImageView) {
        Glide.with(view.context.applicationContext).clear(view)
        view.setImageDrawable(null)
    }
}

/** Holds a recycled card's requested URL until the list has stopped moving. */
internal class CardCoverState(private val image: ImageView) {
    private var url: String? = null
    private var requested = false

    fun prepare(next: String?) {
        if (url != next) {
            if (requested) CardImageLoader.clear(image)
            url = next
            requested = false
        }
    }

    fun load(): Boolean {
        if (!requested) {
            requested = true
            CardImageLoader.loadCover(image, url)
            return true
        }
        return false
    }

    fun clear() {
        if (requested) CardImageLoader.clear(image)
        url = null
        requested = false
    }
}

internal interface CardCoverHolder {
    fun loadPendingCover(): Boolean
}

internal fun scheduleAttachedCover(holder: RecyclerView.ViewHolder) {
    holder.itemView.post {
        val view = holder.itemView
        val list = view.parent as? VerticalGridView ?: return@post
        if (view.isAttachedToWindow && holder.bindingAdapterPosition != RecyclerView.NO_POSITION &&
            list.scrollState == RecyclerView.SCROLL_STATE_IDLE && view.bottom > 0 && view.top < list.height) {
            list.requestContentCovers()
        }
    }
}
