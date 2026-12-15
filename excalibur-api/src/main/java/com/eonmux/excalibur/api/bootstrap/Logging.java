package com.eonmux.excalibur.api.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;

import java.util.Locale;
import java.util.Objects;

/**
 * The {@link LoggingMBean} over one logback context.
 *
 * <p>Thread-safe: logback's loggers take level changes from any thread.</p>
 */
public final class Logging implements LoggingMBean {

    /** The name the MBean is registered under, beside the node's other MBeans. */
    public static final String OBJECT_NAME = "com.eonmux.excalibur:type=Logging";

    private final LoggerContext context;

    /**
     * Levels of the loggers in a context.
     *
     * @param context The logback context whose loggers are read and set
     */
    Logging(LoggerContext context) {
        this.context = Objects.requireNonNull(context, "context");
    }

    @Override
    public String getLoggerLevel(String loggerName) {
        Level level = logger(loggerName).getLevel();
        return level == null ? null : level.toString();
    }

    @Override
    public String getLoggerEffectiveLevel(String loggerName) {
        return logger(loggerName).getEffectiveLevel().toString();
    }

    @Override
    public void setLoggerLevel(String loggerName, String level) {
        Logger logger = logger(loggerName);
        if (level == null || level.isBlank()) {
            if (Logger.ROOT_LOGGER_NAME.equals(logger.getName())) {
                throw new IllegalArgumentException(
                    "The root logger has no ancestor to inherit a level from; name a level");
            }
            logger.setLevel(null);
            return;
        }
        String name = level.strip().toUpperCase(Locale.ROOT);
        if (!LogLevelProperty.LEVELS.contains(name)) {
            // Level.toLevel would read anything it cannot parse as DEBUG, quietly.
            throw new IllegalArgumentException("\"" + level + "\" is not a log level (one of "
                + "TRACE, DEBUG, INFO, WARN, ERROR, OFF, ALL)");
        }
        logger.setLevel(Level.toLevel(name));
    }

    private Logger logger(String loggerName) {
        if (loggerName == null || loggerName.isBlank()) {
            throw new IllegalArgumentException("Name a logger, or ROOT for the root logger");
        }
        String name = loggerName.strip();
        return context.getLogger(name.equalsIgnoreCase(Logger.ROOT_LOGGER_NAME)
            ? Logger.ROOT_LOGGER_NAME : name);
    }
}
