package com.coooolfan.xiaomialbumsyncer

import com.coooolfan.xiaomialbumsyncer.service.ApplicationLogs
import org.babyfish.jimmer.client.EnableImplicitApi
import org.noear.solon.Solon
import org.noear.solon.annotation.SolonMain
import org.noear.solon.core.event.AppPluginLoadEndEvent
import org.noear.solon.scheduling.annotation.EnableScheduling

@EnableImplicitApi
@SolonMain
@EnableScheduling
class App {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            Solon.start(App::class.java, args) { app ->
                app.onEvent(AppPluginLoadEndEvent::class.java) { ApplicationLogs.attach() }
            }
        }
    }
}
