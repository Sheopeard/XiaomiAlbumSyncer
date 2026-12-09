package com.coooolfan.xiaomialbumsyncer.controller

import cn.dev33.satoken.annotation.SaCheckLogin
import com.coooolfan.xiaomialbumsyncer.service.ApplicationLogPage
import com.coooolfan.xiaomialbumsyncer.service.ApplicationLogs
import org.babyfish.jimmer.client.meta.Api
import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.annotation.Param
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.MethodType

@Api
@Controller
@Mapping("/api/logs")
class LogController {
    @Api
    @Mapping(method = [MethodType.GET])
    @SaCheckLogin
    fun list(
        @Param(required = false) level: String?,
        @Param(required = false) source: String?,
        @Param(required = false) q: String?,
        @Param(required = false) limit: Int?,
    ): ApplicationLogPage {
        Context.current().cacheControl("no-store")
        return ApplicationLogs.list(level, source, q, limit)
    }
}
