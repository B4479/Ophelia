package io.dsh.localkb

import android.content.Context

/**
 * 进程级音频单例：TtsPlayer / AmbienceEngine 不随界面重建而销毁，
 * 否则页面重建（配置变化、返回重进）会丢掉正在播放的情境声与 ducking 状态。
 */
object AudioHub {

    @Volatile
    private var ttsInstance: TtsPlayer? = null

    val ambience by lazy { AmbienceEngine() }

    fun tts(context: Context): TtsPlayer = ttsInstance ?: synchronized(this) {
        ttsInstance ?: TtsPlayer(context.applicationContext).also { ttsInstance = it }
    }

    /** 由界面在启动时接线一次即可（重复调用无副作用）。 */
    fun link(context: Context) {
        tts(context).onSpeakingChanged = { speaking -> ambience.duck(speaking) }
    }
}
