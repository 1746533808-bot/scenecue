package com.scenecue.domain.dialogue

import java.util.Locale

enum class DialogueIntent {
    ENABLE_DIRECTOR_MODE,
    DISABLE_DIRECTOR_MODE,
    NEXT_SHOT,
    PREVIOUS_SHOT,
    SHOT_DONE,
    UNKNOWN
}

/**
 * Deterministic local intent router for voice/text commands. Runs before any LLM call so
 * app state changes (director mode, shot switching) never depend on a remote model.
 */
object DialogueIntentRouter {

    fun route(text: String): DialogueIntent {
        val normalized = text.trim().lowercase(Locale.ROOT)
            .replace(" ", "")
            .replace("，", "")
            .replace(",", "")
            .replace("。", "")
            .replace("！", "")
            .replace("!", "")
        if (normalized.isEmpty()) return DialogueIntent.UNKNOWN

        if (normalized.contains("导演模式")) {
            if (listOf("关闭", "关掉", "退出", "停止", "取消", "不要", "别开").any { normalized.contains(it) }) {
                return DialogueIntent.DISABLE_DIRECTOR_MODE
            }
            if (listOf("开启", "打开", "启动", "进入", "开始").any { normalized.contains(it) }) {
                return DialogueIntent.ENABLE_DIRECTOR_MODE
            }
        }
        if (listOf("下一个镜头", "下一镜头", "下一镜", "换下一个", "下一个").any { normalized.contains(it) }) {
            return DialogueIntent.NEXT_SHOT
        }
        if (listOf("上一个镜头", "上一镜头", "上一镜", "换上一个", "上一个").any { normalized.contains(it) }) {
            return DialogueIntent.PREVIOUS_SHOT
        }
        if (listOf("这个拍好了", "拍好了", "这个镜头完成了", "完成这个镜头", "这条过了").any {
                normalized.contains(it)
            }
        ) {
            return DialogueIntent.SHOT_DONE
        }
        return DialogueIntent.UNKNOWN
    }
}
