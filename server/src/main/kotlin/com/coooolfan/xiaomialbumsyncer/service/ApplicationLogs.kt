package com.coooolfan.xiaomialbumsyncer.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.AppenderBase
import org.slf4j.Logger
import org.slf4j.LoggerFactory

object ApplicationLogs : AppenderBase<ILoggingEvent>() {
    private const val CAPACITY = 2_000
    private val entries = ArrayDeque<ApplicationLogEntry>(CAPACITY)
    private var sequence = 0L
    private val privateValues = Regex(
        """(?i)\b(?:https?://|jdbc:)[^\s"'<>]+|\b(authorization|set-cookie|cookie)\s*:\s*[^\r\n]+|(?:["']?\b(?:passToken|serviceToken|accessToken|refreshToken|password|apiKey|api[_-]key|token|secret)["']?\s*(?:=|:)\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;}]+)"""
    )

    fun attach() {
        val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
        context = loggerContext
        name = "dashboard-logs"
        start()
        loggerContext.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(this)
    }

    override fun append(event: ILoggingEvent) {
        if (!event.level.isGreaterOrEqual(Level.INFO)) return
        val logger = event.loggerName
        val source = logger.substringAfterLast('.')
        val applicationLog = logger.startsWith("com.coooolfan.xiaomialbumsyncer.")
        val mcpKeepAliveLog = source == "KeepAliveScheduler" && logger.startsWith("io.modelcontextprotocol.")
        if (!applicationLog && !mcpKeepAliveLog) return

        if (entries.size == CAPACITY) entries.removeFirst()
        entries.addLast(ApplicationLogEntry(
            id = ++sequence,
            timestamp = event.timeStamp,
            level = event.level.levelStr,
            source = source,
            message = sanitize(event.formattedMessage, 2_000),
            stackTrace = event.throwableProxy?.let { sanitize(ThrowableProxyUtil.asString(it), 4_000) },
        ))
    }

    fun list(level: String?, source: String?, query: String?, limit: Int?): ApplicationLogPage {
        val snapshot = synchronized(this) { entries.toList() }
        val keyword = query?.trim()?.take(200).orEmpty()
        val pageSize = (limit ?: 100).coerceIn(1, 200)
        val matches = snapshot.asReversed().asSequence().filter {
            (level.isNullOrBlank() || it.level.equals(level, ignoreCase = true)) &&
                (source.isNullOrBlank() || it.source == source) &&
                (keyword.isEmpty() || it.message.contains(keyword, ignoreCase = true) ||
                    it.source.contains(keyword, ignoreCase = true) ||
                    it.stackTrace?.contains(keyword, ignoreCase = true) == true)
        }.take(pageSize + 1).toList()
        return ApplicationLogPage(
            entries = matches.take(pageSize),
            sources = snapshot.map { it.source }.distinct().sorted(),
            hasMore = matches.size > pageSize,
            capacity = CAPACITY,
        )
    }

    private fun sanitize(text: String, maxLength: Int): String {
        val bounded = text.take(maxLength)
        return privateValues.replace(bounded, "[redacted]") + if (bounded.length < text.length) "…" else ""
    }
}

data class ApplicationLogPage(
    val entries: List<ApplicationLogEntry>,
    val sources: List<String>,
    val hasMore: Boolean,
    val capacity: Int,
)

data class ApplicationLogEntry(
    val id: Long,
    val timestamp: Long,
    val level: String,
    val source: String,
    val message: String,
    val stackTrace: String?,
)
