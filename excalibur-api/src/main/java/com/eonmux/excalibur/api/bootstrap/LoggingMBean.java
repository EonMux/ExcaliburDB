package com.eonmux.excalibur.api.bootstrap;

/**
 * Log levels on a running node, over JMX as {@value Logging#OBJECT_NAME}.
 *
 * <p>A logger is named as it logs, by its class or package; {@code ROOT}, in any case, names the
 * root logger. A level is one of {@code TRACE}, {@code DEBUG}, {@code INFO}, {@code WARN},
 * {@code ERROR}, {@code OFF} or {@code ALL}, in any case.</p>
 */
public interface LoggingMBean {

    /**
     * The level set on a logger itself.
     *
     * @param loggerName The logger, or {@code ROOT}
     * @return The level, or null when the logger has none of its own and inherits one
     */
    String getLoggerLevel(String loggerName);

    /**
     * The level a logger logs at: its own, or else its nearest ancestor's.
     *
     * @param loggerName The logger, or {@code ROOT}
     * @return The level
     */
    String getLoggerEffectiveLevel(String loggerName);

    /**
     * Sets a logger's level, taking effect on its next log call. Loggers of the storage engine,
     * which logs through {@code java.util.logging}, follow it too.
     *
     * @param loggerName The logger, or {@code ROOT}
     * @param level      The level; null or blank clears the logger's own level so it inherits
     *                   its ancestor's, which the root logger, having no ancestor, cannot do
     * @throws IllegalArgumentException if the level is not one, or the root's would be cleared
     */
    void setLoggerLevel(String loggerName, String level);
}
