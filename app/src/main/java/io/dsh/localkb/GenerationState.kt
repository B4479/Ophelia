package io.dsh.localkb

class OutputLimitException(message:String):IllegalStateException(message)

object GenerationState {
    fun interrupted(t:Throwable,stopped:Boolean) = when {
        stopped || t is java.util.concurrent.CancellationException -> "stopped"
        t is OutputLimitException -> "truncated"
        else -> "failed"
    }
    fun label(state:String)=when(state) {
        "stopped" -> "已停止 · 不计入历史上下文"
        "truncated" -> "已截断 · 请提高输出上限或缩短问题"
        else -> "生成失败 · 可重试"
    }
}
