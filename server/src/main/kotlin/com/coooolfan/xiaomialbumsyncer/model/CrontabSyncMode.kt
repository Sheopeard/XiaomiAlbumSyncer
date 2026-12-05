package com.coooolfan.xiaomialbumsyncer.model

import org.babyfish.jimmer.sql.EnumType

/**
 * 定时任务的资产元数据刷新模式
 */
@EnumType(EnumType.Strategy.NAME)
enum class CrontabSyncMode {
    /** 每次同步枚举所选相册的全部资产 */
    FULL,

    /** 对比上一次同步的相册时间线，仅拉取有变动的日期 */
    TIMELINE,

    /** 按相册水位位点做记录级增量拉取，支持断点续拉 */
    CURSOR,

    /** 全量扫描小米云相册，预览本地文件清理 */
    MIRROR_PREVIEW,

    /** 全量镜像小米云相册 */
    MIRROR;

    val isMirror: Boolean
        get() = this == MIRROR_PREVIEW || this == MIRROR
}
