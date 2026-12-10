package com.dongpiandi.kuaishoutv

import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy

object CardImageLoader {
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

