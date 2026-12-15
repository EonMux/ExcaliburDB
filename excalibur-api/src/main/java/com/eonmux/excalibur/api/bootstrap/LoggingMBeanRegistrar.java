package com.eonmux.excalibur.api.bootstrap;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggerContextListener;
import ch.qos.logback.core.spi.ContextAwareBase;
import ch.qos.logback.core.spi.LifeCycle;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;

/**
 * Registers the {@link LoggingMBean} for the logback context that configures it.
 *
 * <p>{@code logback.xml} declares it as a context listener, so every entry point that logs
 * through the shipped configuration - the server and the MCP adapter alike - can have its levels
 * changed while it runs. Logback once offered this as {@code <jmxConfigurator/>} and has since
 * dropped it. The registration lasts until the context is reset or stopped.</p>
 */
public final class LoggingMBeanRegistrar extends ContextAwareBase
        implements LoggerContextListener, LifeCycle {

    private ObjectName registered;
    private boolean started;

    @Override
    public synchronized void start() {
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            ObjectName name = new ObjectName(Logging.OBJECT_NAME);
            // A context configured again in the same process replaces the earlier registration:
            // the levels worth changing are the ones the live configuration uses.
            if (server.isRegistered(name)) {
                server.unregisterMBean(name);
            }
            server.registerMBean(new Logging((LoggerContext) getContext()), name);
            registered = name;
        } catch (JMException | RuntimeException e) {
            addWarn("Log levels cannot be changed over JMX: " + e.getMessage(), e);
        }
        started = true;
    }

    @Override
    public synchronized void stop() {
        if (registered != null) {
            try {
                MBeanServer server = ManagementFactory.getPlatformMBeanServer();
                if (server.isRegistered(registered)) {
                    server.unregisterMBean(registered);
                }
            } catch (JMException | RuntimeException e) {
                addWarn("Could not unregister " + registered + ": " + e.getMessage(), e);
            }
            registered = null;
        }
        started = false;
    }

    @Override
    public synchronized boolean isStarted() {
        return started;
    }

    @Override
    public boolean isResetResistant() {
        return false;
    }

    @Override
    public void onStart(LoggerContext context) {
        // Registered from start(), which logback calls once the listener is configured.
    }

    @Override
    public void onReset(LoggerContext context) {
        stop();
    }

    @Override
    public void onStop(LoggerContext context) {
        stop();
    }

    @Override
    public void onLevelChange(ch.qos.logback.classic.Logger logger,
                              ch.qos.logback.classic.Level level) {
        // Levels are read live from the context; nothing here caches one.
    }
}
