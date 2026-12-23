package com.mapsyncer.util;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Tiny slf4j-compatible logging facade used by the MCA/Xaero conversion code.
 *
 * <p>The conversion sources were taken from MapSyncer for Xaero's World Map
 * (https://github.com/RuoChennn/MapSyncer-for-XaeroWorldmap) and originally used
 * org.slf4j.  Replacing it with this facade keeps the plugin free of an extra
 * logging dependency while retaining the "{}" placeholder style.</p>
 */
public final class Log
{
    private final Logger logger;

    private Log(Logger logger)
    {
        this.logger = logger;
    }

    public static Log getLogger(Class<?> type)
    {
        return new Log(Logger.getLogger(type.getName()));
    }

    public boolean isTraceEnabled() { return this.logger.isLoggable(Level.FINEST); }
    public boolean isDebugEnabled() { return this.logger.isLoggable(Level.FINE); }
    public boolean isInfoEnabled()  { return this.logger.isLoggable(Level.INFO); }
    public boolean isWarnEnabled()  { return this.logger.isLoggable(Level.WARNING); }
    public boolean isErrorEnabled() { return this.logger.isLoggable(Level.SEVERE); }

    public void trace(String message, Object... args) { this.log(Level.FINEST, message, args); }
    public void debug(String message, Object... args) { this.log(Level.FINE, message, args); }
    public void info(String message, Object... args)  { this.log(Level.INFO, message, args); }
    public void warn(String message, Object... args)  { this.log(Level.WARNING, message, args); }
    public void error(String message, Object... args) { this.log(Level.SEVERE, message, args); }

    private void log(Level level, String message, Object... args)
    {
        Throwable throwable = null;
        int argCount = args == null ? 0 : args.length;
        if (argCount > 0 && args[argCount - 1] instanceof Throwable)
        {
            throwable = (Throwable) args[argCount - 1];
            argCount--;
        }

        String formatted;
        if (message != null && message.indexOf("{}") >= 0 && argCount > 0)
        {
            StringBuilder sb = new StringBuilder(message.length() + 32);
            int argIndex = 0;
            int cursor = 0;
            int next;
            while ((next = message.indexOf("{}", cursor)) >= 0)
            {
                sb.append(message, cursor, next);
                if (argIndex < argCount)
                {
                    sb.append(args[argIndex++]);
                    cursor = next + 2;
                }
                else
                {
                    sb.append("{}");
                    cursor = next + 2;
                }
            }
            sb.append(message, cursor, message.length());
            formatted = sb.toString();
        }
        else
        {
            formatted = message;
        }

        if (this.logger.isLoggable(level))
        {
            this.logger.log(level, formatted, throwable);
        }
    }
}
