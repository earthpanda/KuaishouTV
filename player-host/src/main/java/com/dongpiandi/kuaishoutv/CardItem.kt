package com.dongpiandi.kuaishoutv

import com.dongpiandi.kuaishoutv.model.LiveRoom
import com.dongpiandi.kuaishoutv.model.ShortVideo

data class CardItem(val id: String, val title: String, val author: String, val cover: String?, val url: String,
    val video: ShortVideo? = null, val liveRoom: LiveRoom? = null, val live: Boolean = false)
