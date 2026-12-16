package com.dongpiandi.kuaishoutv

import android.app.Application
import com.dongpiandi.kuaishoutv.data.KuaishouContentRepository
import com.dongpiandi.kuaishoutv.data.LocalFollowStore
import com.dongpiandi.kuaishoutv.data.PlaybackProgressStore
import com.dongpiandi.kuaishoutv.network.KuaishouFeed
import com.dongpiandi.kuaishoutv.network.KuaishouLogin

class KuaishouTvApplication : Application() {
    internal val login by lazy { KuaishouLogin(this) }
    internal val follows by lazy { LocalFollowStore(this) }
    internal val content by lazy { KuaishouContentRepository(this, KuaishouFeed(), PlaybackProgressStore(this), login = login, follows = follows) }
    internal val homePanel by lazy { HomePanelContent(this) }
}
