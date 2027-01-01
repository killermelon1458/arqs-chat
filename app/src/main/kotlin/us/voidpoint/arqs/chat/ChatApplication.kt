package us.voidpoint.arqs.chat

import android.app.Application
import us.voidpoint.arqs.chat.runtime.engine.AndroidChatEngine
import us.voidpoint.arqs.chat.runtime.engine.RoomChatEngine
import us.voidpoint.arqs.chat.runtime.platform.ChatRuntime
import us.voidpoint.arqs.chat.runtime.platform.ChatRuntimeOwner
import us.voidpoint.arqs.chat.svg.Svg
import us.voidpoint.arqs.chat.svg.SvgDrawer
import us.voidpoint.arqs.chat.ui.LargePictures
import us.voidpoint.arqs.chat.ui.storedPhoto

/** Holds the one engine and runtime of the process, shared by the UI and scheduled jobs. */
class ChatApplication : Application(), ChatRuntimeOwner {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.SVG) Svg.drawer = SvgDrawer(this)::draw
    }

    val engine: RoomChatEngine by lazy {
        AndroidChatEngine.create(this, BuildConfig.GROUPS, BuildConfig.REACTIONS, BuildConfig.GROUP_FILES).also {
            it.noteTransfers { line -> TransferLog.step(this, line) }
            TransferService.follow(this, it)
            PairingService.follow(this, it)
        }
    }

    /** Null in builds where a very large picture is a file like any other. */
    val largePictures: LargePictures? by lazy {
        if (!BuildConfig.LARGE_PICTURES) return@lazy null
        LargePictures(
            engine.keptFiles, engine::storedPhoto,
            onWork = { PictureService.start(this) },
            onDone = { if (!engine.onScreen) PictureService.ready(this, it) },
        )
    }

    override fun chatRuntime(): ChatRuntime = engine.runtime

    override fun downloadDelayed() = TransferService.delayed(this)
}
