package com.mymarz.autoconfigure;

import com.mymarz.core.ConfigSource;
import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.core.SourceStatus;
import com.mymarz.source.FileConfigSource;
import org.springframework.context.ApplicationContext;

import java.lang.reflect.Method;

/** Lets a test decide when the files of an application are checked. */
final class SourceChecks {

    private SourceChecks() {}

    /** Check every file once, on this thread. */
    static void check(ApplicationContext context) throws Exception {
        Method poll = FileConfigSource.class.getDeclaredMethod("safetyNetPoll");
        poll.setAccessible(true);
        for (ConfigSource source : context.getBean(ConfigSourceResolver.class).getAllSources()) poll.invoke(source);
    }

    /** From now on, the files are only checked by the test. */
    static void stopWatching(ApplicationContext context) throws Exception {
        for (ConfigSource source : context.getBean(ConfigSourceResolver.class).getAllSources()) source.stop();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().startsWith("marz-watcher-")) thread.join(10_000);
        }
    }

    static SourceStatus status(ApplicationContext context) {
        return context.getBean(ConfigSourceResolver.class).getSourceStatuses().get("file-1");
    }
}
