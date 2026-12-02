package com.matthy.oie.claude.server;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.FileAppender;
import org.apache.logging.log4j.core.appender.RandomAccessFileAppender;
import org.apache.logging.log4j.core.appender.RollingFileAppender;
import org.apache.logging.log4j.core.appender.RollingRandomAccessFileAppender;
import org.apache.logging.log4j.core.config.Configuration;

/**
 * Reads the OIE server log straight from its file, for servers without OIE's Server Log extension
 * (for example with another log viewer installed instead). The file is the one log4j writes to:
 * the first file appender of the root logger, else of the whole configuration, else OIE's default
 * {@code logs/mirth.log}. Only the tail of the file is read.
 */
final class ServerLogFile {

    /** OIE's default log file, relative to the server's working directory. */
    static final String DEFAULT_FILE = "logs/mirth.log";

    /** At most this much of the end of the file is read. */
    static final int MAX_BYTES = 1024 * 1024;

    private ServerLogFile() {
    }

    /** The log file log4j writes to on this server, or OIE's default when no file appender is configured. */
    static Path locate() {
        Path configured = null;
        try {
            if (LogManager.getContext(false) instanceof LoggerContext) {
                configured = fromConfiguration(((LoggerContext) LogManager.getContext(false)).getConfiguration());
            }
        } catch (RuntimeException | LinkageError e) {
            // Another logging backend, or none: fall back to the default.
        }
        return configured != null ? configured : Paths.get(System.getProperty("user.dir"), DEFAULT_FILE);
    }

    /** The file of the first file appender of the root logger, else of the configuration (by name), else null. */
    static Path fromConfiguration(Configuration configuration) {
        if (configuration == null) {
            return null;
        }
        Path root = firstFile(configuration.getRootLogger() == null ? null : configuration.getRootLogger().getAppenders().values());
        if (root != null) {
            return root;
        }
        Map<String, Appender> all = configuration.getAppenders();
        return all == null ? null : firstFile(new TreeMap<>(all).values());
    }

    /** The file of the first file appender among these, or null. */
    static Path firstFile(Collection<Appender> appenders) {
        if (appenders == null) {
            return null;
        }
        for (Appender appender : appenders) {
            String name = fileName(appender);
            if (name != null && !name.isBlank()) {
                Path path = Paths.get(name);
                return path.isAbsolute() ? path : Paths.get(System.getProperty("user.dir")).resolve(path);
            }
        }
        return null;
    }

    private static String fileName(Appender appender) {
        if (appender instanceof RollingFileAppender) {
            return ((RollingFileAppender) appender).getFileName();
        }
        if (appender instanceof FileAppender) {
            return ((FileAppender) appender).getFileName();
        }
        if (appender instanceof RollingRandomAccessFileAppender) {
            return ((RollingRandomAccessFileAppender) appender).getFileName();
        }
        if (appender instanceof RandomAccessFileAppender) {
            return ((RandomAccessFileAppender) appender).getFileName();
        }
        return null;
    }

    /**
     * The tool's answer for this file: its last {@code lines} lines, newest entry first, read from at
     * most the last {@code maxBytes} bytes, with a first line saying the file was read directly; or a clear
     * message when the file is missing, unreadable or empty.
     */
    static String read(Path file, int lines, int maxBytes) {
        String intro = "The Server Log extension is not installed or not started";
        if (!Files.isRegularFile(file)) {
            return intro + ", and no log file was found at " + file + ".";
        }
        List<String> tail;
        try {
            tail = tail(file, lines, maxBytes);
        } catch (IOException e) {
            return intro + ", and the log file " + file + " could not be read: " + e.getMessage();
        }
        if (tail.isEmpty()) {
            return intro + ", and the log file " + file + " is empty.";
        }
        return intro + ", so these are the last " + tail.size() + " lines read directly from " + file
                + ", newest entry first (the lines of one entry, such as a stack trace, stay in order):\n"
                + String.join("\n", newestFirst(tail)) + '\n';
    }

    /** A line that starts a log entry: it begins with a log level or a date, as OIE's log4j patterns write them. */
    private static final Pattern ENTRY_START = Pattern.compile("^\\s*(\\[?(TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL)\\b|\\d{4}-\\d{2}-\\d{2})");

    /**
     * The lines with their log entries in reverse order, the way the Server Log extension returns
     * them. A line that does not start an entry (a stack trace or a wrapped message) stays with the
     * entry above it; lines before the first entry start count as one entry.
     */
    static List<String> newestFirst(List<String> lines) {
        Deque<List<String>> entries = new ArrayDeque<>();
        List<String> current = null;
        for (String line : lines) {
            if (current == null || ENTRY_START.matcher(line).find()) {
                current = new ArrayList<>();
                entries.addFirst(current);
            }
            current.add(line);
        }
        List<String> out = new ArrayList<>(lines.size());
        for (List<String> entry : entries) {
            out.addAll(entry);
        }
        return out;
    }

    /** The last {@code lines} lines of the file (trailing blank lines ignored), read from at most its last {@code maxBytes} bytes. */
    static List<String> tail(Path file, int lines, int maxBytes) throws IOException {
        byte[] bytes;
        boolean cutOff;
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long length = raf.length();
            int size = (int) Math.min(length, maxBytes);
            long start = length - size;
            // The first line read is incomplete unless the read starts right after a line break.
            if (start > 0) {
                raf.seek(start - 1);
                int before = raf.read();
                cutOff = before != '\n' && before != '\r';
            } else {
                cutOff = false;
            }
            bytes = new byte[size];
            raf.seek(start);
            raf.readFully(bytes);
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        // The final element is what follows the last line break (empty when the file ends with one).
        String[] all = text.split("\r?\n|\r", -1);
        int from = cutOff ? 1 : 0;
        int to = all.length;
        while (to > from && all[to - 1].isEmpty()) {
            to--;
        }
        Deque<String> last = new ArrayDeque<>();
        for (int i = to - 1; i >= from && last.size() < lines; i--) {
            last.addFirst(all[i]);
        }
        return new ArrayList<>(last);
    }
}
