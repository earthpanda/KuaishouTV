package com.dongpiandi.kuaishoutv

import android.app.Application
import com.dongpiandi.kuaishoutv.data.KuaishouContentRepository
import com.dongpiandi.kuaishoutv.data.PlaybackProgressStore
import com.dongpiandi.kuaishoutv.network.KuaishouFeed

class KuaishouTvApplication : Application() {
    internal val content by lazy { KuaishouContentRepository(KuaishouFeed(), PlaybackProgressStore(this)) }
}
