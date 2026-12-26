package com.scenecue

import com.scenecue.domain.dialogue.DialogueIntent
import com.scenecue.domain.dialogue.DialogueIntentRouter
import org.junit.Assert.assertEquals
import org.junit.Test

class DialogueIntentRouterTest {

    @Test
    fun confirmsReadyStepFromShortVoiceCommands() {
        assertEquals(DialogueIntent.CONFIRM_READY, DialogueIntentRouter.route("好了"))
        assertEquals(DialogueIntent.CONFIRM_READY, DialogueIntentRouter.route("已就位，可以拍了"))
        assertEquals(DialogueIntent.CONFIRM_READY, DialogueIntentRouter.route("构图好了"))
        assertEquals(DialogueIntent.CONFIRM_READY, DialogueIntentRouter.route("已完成，下一步"))
        assertEquals(DialogueIntent.CONFIRM_READY, DialogueIntentRouter.route("做好了，然后呢？"))
        assertEquals(DialogueIntent.SHOT_DONE, DialogueIntentRouter.route("这个拍好了"))
    }

    @Test
    fun routesDirectorModeCommands() {
        assertEquals(
            DialogueIntent.ENABLE_DIRECTOR_MODE,
            DialogueIntentRouter.route("开启导演模式")
        )
        assertEquals(
            DialogueIntent.ENABLE_DIRECTOR_MODE,
            DialogueIntentRouter.route("帮我打开导演模式")
        )
        assertEquals(
            DialogueIntent.DISABLE_DIRECTOR_MODE,
            DialogueIntentRouter.route("关闭导演模式")
        )
        assertEquals(
            DialogueIntent.DISABLE_DIRECTOR_MODE,
            DialogueIntentRouter.route("退出导演模式吧")
        )
        assertEquals(
            DialogueIntent.DISABLE_DIRECTOR_MODE,
            DialogueIntentRouter.route("不要开启导演模式")
        )
    }

    @Test
    fun routesShotNavigationCommands() {
        assertEquals(DialogueIntent.NEXT_SHOT, DialogueIntentRouter.route("下一个镜头"))
        assertEquals(DialogueIntent.NEXT_SHOT, DialogueIntentRouter.route("下一镜"))
        assertEquals(DialogueIntent.PREVIOUS_SHOT, DialogueIntentRouter.route("上一个镜头"))
        assertEquals(DialogueIntent.PREVIOUS_SHOT, DialogueIntentRouter.route("上一镜"))
        assertEquals(DialogueIntent.SHOT_DONE, DialogueIntentRouter.route("这个拍好了"))
        assertEquals(DialogueIntent.SHOT_DONE, DialogueIntentRouter.route("这条过了"))
    }

    @Test
    fun normalQuestionsAreUnknownIntent() {
        assertEquals(DialogueIntent.UNKNOWN, DialogueIntentRouter.route("现在画面怎么样"))
        assertEquals(DialogueIntent.UNKNOWN, DialogueIntentRouter.route("再往左一点"))
        assertEquals(DialogueIntent.UNKNOWN, DialogueIntentRouter.route("   "))
    }
}
