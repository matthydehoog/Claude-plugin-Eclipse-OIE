package com.matthy.oie.claude.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.appender.ConsoleAppender;
import org.apache.logging.log4j.core.appender.FileAppender;
import org.apache.logging.log4j.core.appender.RollingFileAppender;
import org.apache.logging.log4j.core.appender.rolling.SizeBasedTriggeringPolicy;
import org.apache.logging.log4j.core.config.DefaultConfiguration;
import org.apache.logging.log4j.core.config.NullConfiguration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Reading the server log straight from its file when the Server Log extension is missing (#24). */
public class ServerLogFileTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path log(String content) throws Exception {
        Path file = tmp.newFolder("logs").toPath().resolve("mirth.log");
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test
    public void returnsTheLastLinesNewestFirstAndSaysTheFileWasReadDirectly() throws Exception {
        Path file = log("INFO  one\nINFO  two\nINFO  three\nWARN  four\n");
        String out = ServerLogFile.read(file, 2, ServerLogFile.MAX_BYTES);
        assertTrue(out, out.startsWith("The Server Log extension is not installed or not started, so these are the last 2 lines read directly from " + file
                + ", newest entry first (the lines of one entry, such as a stack trace, stay in order):\n"));
        assertTrue(out, out.endsWith(":\nWARN  four\nINFO  three\n"));
        assertTrue(out, !out.contains("two"));
    }

    /** Same order as the Server Log extension: newest entry first, a stack trace kept under its entry in its own order. */
    @Test
    public void newestEntryFirstKeepsStackTracesTogether() {
        List<String> lines = Arrays.asList(
                "INFO  2026-12-02 14:15:01,001 [main] Mirth: started",
                "ERROR 2026-12-02 14:15:02,002 [pool-1] Channel: failed",
                "java.lang.IllegalStateException: boom",
                "\tat com.example.A.run(A.java:1)",
                "Caused by: java.io.IOException: closed",
                "\t... 3 more",
                "WARN  2026-12-02 14:15:03,003 [pool-2] Queue: slow");
        assertEquals(Arrays.asList(
                "WARN  2026-12-02 14:15:03,003 [pool-2] Queue: slow",
                "ERROR 2026-12-02 14:15:02,002 [pool-1] Channel: failed",
                "java.lang.IllegalStateException: boom",
                "\tat com.example.A.run(A.java:1)",
                "Caused by: java.io.IOException: closed",
                "\t... 3 more",
                "INFO  2026-12-02 14:15:01,001 [main] Mirth: started"), ServerLogFile.newestFirst(lines));
    }

    @Test
    public void newestEntryFirstHandlesDateFirstPatternsAndAnOrphanedStart() {
        // The tail can begin inside a stack trace: those lines form the oldest entry, at the end.
        List<String> lines = Arrays.asList(
                "\tat com.example.B.run(B.java:2)",
                "2026-12-02 14:15:04 INFO  first",
                "2026-12-02 14:15:05 ERROR second",
                "  wrapped message line");
        assertEquals(Arrays.asList(
                "2026-12-02 14:15:05 ERROR second",
                "  wrapped message line",
                "2026-12-02 14:15:04 INFO  first",
                "\tat com.example.B.run(B.java:2)"), ServerLogFile.newestFirst(lines));
        assertEquals(Collections.emptyList(), ServerLogFile.newestFirst(Collections.emptyList()));
    }

    @Test
    public void returnsTheWholeFileWhenItHasFewerLines() throws Exception {
        assertEquals(Arrays.asList("a", "b"), ServerLogFile.tail(log("a\r\nb\r\n\r\n"), 100, ServerLogFile.MAX_BYTES));
        assertEquals(Arrays.asList("x", "", "y"), ServerLogFile.tail(log2("x\n\ny"), 100, ServerLogFile.MAX_BYTES));
    }

    private Path log2(String content) throws Exception {
        Path file = tmp.newFile().toPath();
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test
    public void readsOnlyTheEndOfALargeFileAndDropsTheCutOffLine() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            sb.append("line ").append(i).append('\n');
        }
        Path file = log(sb.toString());
        // The last 20 bytes are "7\nline 198\nline 199\n": the cut-off end of line 197 is dropped.
        assertEquals(Arrays.asList("line 198", "line 199"), ServerLogFile.tail(file, 500, 20));
        // A read that starts exactly at a line keeps that line.
        assertEquals(Arrays.asList("line 199"), ServerLogFile.tail(file, 500, 9));
        assertEquals(Arrays.asList("line 198", "line 199"), ServerLogFile.tail(file, 500, 18));
        assertEquals(Arrays.asList("line 199"), ServerLogFile.tail(file, 1, 20));
    }

    @Test
    public void largeFileIsCappedAtOneMegabyte() throws Exception {
        StringBuilder sb = new StringBuilder();
        String line = "x".repeat(1023) + '\n';
        for (int i = 0; i < 1500; i++) {
            sb.append(line);
        }
        sb.append("last\n");
        List<String> tail = ServerLogFile.tail(log(sb.toString()), 5000, ServerLogFile.MAX_BYTES);
        assertEquals("last", tail.get(tail.size() - 1));
        assertTrue(String.valueOf(tail.size()), tail.size() <= 1024);
    }

    @Test
    public void missingFileGivesAClearMessage() {
        Path file = tmp.getRoot().toPath().resolve("logs/none.log");
        assertEquals("The Server Log extension is not installed or not started, and no log file was found at " + file + ".",
                ServerLogFile.read(file, 100, ServerLogFile.MAX_BYTES));
    }

    @Test
    public void emptyFileGivesAClearMessage() throws Exception {
        Path file = log("");
        assertEquals("The Server Log extension is not installed or not started, and the log file " + file + " is empty.",
                ServerLogFile.read(file, 100, ServerLogFile.MAX_BYTES));
        Path blank = log2("\n\n");
        assertTrue(ServerLogFile.read(blank, 100, ServerLogFile.MAX_BYTES).endsWith(" is empty."));
    }

    @Test
    public void findsACustomFileAppenderLocation() throws Exception {
        Path custom = tmp.getRoot().toPath().resolve("custom/oie-server.log");
        FileAppender file = FileAppender.newBuilder().setName("custom").withFileName(custom.toString()).withCreateOnDemand(true).build();
        Appender console = ConsoleAppender.createDefaultAppenderForLayout(null);
        assertEquals(custom, ServerLogFile.firstFile(Arrays.asList(console, file)));
        assertNull(ServerLogFile.firstFile(Collections.singletonList(console)));
        assertNull(ServerLogFile.firstFile(null));
    }

    @Test
    public void findsARollingFileAppenderOnTheRootLogger() throws Exception {
        Path rolling = tmp.getRoot().toPath().resolve("rolling/mirth.log");
        RollingFileAppender appender = RollingFileAppender.newBuilder().setName("rolling")
                .withFileName(rolling.toString()).withFilePattern(rolling + ".%i")
                .withPolicy(SizeBasedTriggeringPolicy.createPolicy("500KB")).withCreateOnDemand(true).build();
        DefaultConfiguration configuration = new DefaultConfiguration();
        configuration.addAppender(appender);
        configuration.getRootLogger().addAppender(appender, null, null);
        assertEquals(rolling, ServerLogFile.fromConfiguration(configuration));
    }

    @Test
    public void findsAFileAppenderThatIsNotOnTheRootLogger() throws Exception {
        Path custom = tmp.getRoot().toPath().resolve("other/server.log");
        NullConfiguration configuration = new NullConfiguration();
        configuration.addAppender(FileAppender.newBuilder().setName("other").withFileName(custom.toString()).withCreateOnDemand(true).build());
        assertEquals(custom, ServerLogFile.fromConfiguration(configuration));
        assertNull(ServerLogFile.fromConfiguration(new NullConfiguration()));
        assertNull(ServerLogFile.fromConfiguration(null));
    }

    @Test
    public void relativeFileNamesResolveAgainstTheServerDirectory() {
        FileAppender file = FileAppender.newBuilder().setName("rel").withFileName("logs/mirth.log").withCreateOnDemand(true).build();
        assertEquals(Paths.get(System.getProperty("user.dir"), "logs", "mirth.log"), ServerLogFile.firstFile(Collections.singletonList(file)));
    }

    @Test
    public void locateFallsBackToTheDefaultOrFindsAFile() {
        Path located = ServerLogFile.locate();
        assertTrue(String.valueOf(located), located.isAbsolute());
    }
}
