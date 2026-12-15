package com.eonmux.excalibur.api.bootstrap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.core.status.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.RuntimeMBeanException;
import java.lang.management.ManagementFactory;
import java.net.URL;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Changing log levels on a running node over JMX, as USAGE.md's debug-logging section does.
 *
 * <p>The shipped configuration once asked logback for this with {@code <jmxConfigurator/>},
 * which logback no longer has: the element was ignored with a warning printed at every start,
 * and the documented operation did not exist.</p>
 */
@DisplayName("Log levels over JMX")
class LoggingMBeanTest {

    private static final String SET = "setLoggerLevel";
    private static final String[] SET_SIGNATURE = {String.class.getName(), String.class.getName()};
    private static final String[] GET_SIGNATURE = {String.class.getName()};

    private final MBeanServer server = ManagementFactory.getPlatformMBeanServer();
    private final LoggerContext context = new LoggerContext();

    @AfterEach
    void tearDown() {
        context.stop();
    }

    private ObjectName registered() throws JMException {
        LoggingMBeanRegistrar registrar = new LoggingMBeanRegistrar();
        registrar.setContext(context);
        context.addListener(registrar);
        registrar.start();
        return new ObjectName(Logging.OBJECT_NAME);
    }

    private Object invoke(ObjectName name, String operation, Object[] args, String[] signature)
            throws JMException {
        return server.invoke(name, operation, args, signature);
    }

    @Test
    @DisplayName("sets, reads and clears a logger's level")
    void setsReadsAndClears() throws JMException {
        ObjectName name = registered();

        invoke(name, SET, new Object[] {"com.eonmux.example", "debug"}, SET_SIGNATURE);

        assertThat(context.getLogger("com.eonmux.example").getLevel()).isEqualTo(Level.DEBUG);
        assertThat(invoke(name, "getLoggerLevel", new Object[] {"com.eonmux.example"},
            GET_SIGNATURE)).isEqualTo("DEBUG");

        invoke(name, SET, new Object[] {"com.eonmux.example", ""}, SET_SIGNATURE);

        assertThat(context.getLogger("com.eonmux.example").getLevel()).isNull();
        assertThat(invoke(name, "getLoggerEffectiveLevel", new Object[] {"com.eonmux.example"},
            GET_SIGNATURE)).isEqualTo(context.getLogger("ROOT").getEffectiveLevel().toString());
    }

    @Test
    @DisplayName("names the root logger ROOT, in any case, and will not leave it without a level")
    void rootKeepsALevel() throws JMException {
        ObjectName name = registered();

        invoke(name, SET, new Object[] {"root", "WARN"}, SET_SIGNATURE);

        assertThat(context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getLevel())
            .isEqualTo(Level.WARN);
        assertThatThrownBy(() -> invoke(name, SET, new Object[] {"ROOT", null}, SET_SIGNATURE))
            .isInstanceOf(RuntimeMBeanException.class)
            .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("refuses a level it does not know rather than reading it as DEBUG")
    void unknownLevelIsRefused() throws JMException {
        ObjectName name = registered();

        assertThatThrownBy(() ->
            invoke(name, SET, new Object[] {"com.eonmux.example", "verbose"}, SET_SIGNATURE))
            .isInstanceOf(RuntimeMBeanException.class)
            .hasRootCauseMessage("\"verbose\" is not a log level (one of TRACE, DEBUG, INFO, "
                + "WARN, ERROR, OFF, ALL)");
        assertThat(context.getLogger("com.eonmux.example").getLevel()).isNull();
    }

    @Test
    @DisplayName("is unregistered when its context stops")
    void unregisteredOnStop() throws JMException {
        ObjectName name = registered();
        assertThat(server.isRegistered(name)).isTrue();

        context.stop();

        assertThat(server.isRegistered(name)).isFalse();
    }

    @Test
    @DisplayName("is registered by the shipped logback.xml, which configures without a warning")
    void shippedConfigurationRegistersIt() throws Exception {
        URL shipped = LoggingMBeanTest.class.getResource("/logback.xml");
        assertThat(shipped).isNotNull();
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(context);

        configurator.doConfigure(shipped);

        assertThat(server.isRegistered(new ObjectName(Logging.OBJECT_NAME))).isTrue();
        assertThat(context.getStatusManager().getCopyOfStatusList())
            .as("logback prints its status at startup whenever any of it is a warning")
            .noneSatisfy(status -> assertThat(status.getLevel()).isGreaterThanOrEqualTo(Status.WARN));
    }
}
