package kr.boxrelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 폰을 다시 켜거나 앱을 새로 깔았을 때, 켜 둔 상태였으면 중계를 다시 켠다. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (!Store.enabled(c) || !Store.hasToken(c) || Store.wsUrl(Store.url(c)) == null) return
        try { RelayService.start(c) } catch (_: Exception) {}
    }
}
