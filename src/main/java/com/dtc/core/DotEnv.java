package com.dtc.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a .env file with the same rules as the Node `dotenv` package (v16),
 * so Spring Boot sees exactly the values Node sees -- including quotes,
 * "#" comments and \n in double-quoted values. The file is only read, never
 * written, and its values are never logged.
 */
public final class DotEnv {
    private DotEnv() {}

    private static final Pattern LINE = Pattern.compile(
            "(?:^|^)\\s*(?:export\\s+)?([\\w.-]+)(?:\\s*=\\s*?|:\\s+?)(\\s*'(?:\\\\'|[^'])*'|\\s*\"(?:\\\\\"|[^\"])*\"|\\s*`(?:\\\\`|[^`])*`|[^#\\r\\n]+)?\\s*(?:#.*)?(?:$|$)",
            Pattern.MULTILINE | Pattern.UNIX_LINES);
    private static final Pattern QUOTED = Pattern.compile("^(['\"`])([\\s\\S]*)\\1$", Pattern.MULTILINE | Pattern.UNIX_LINES);

    public static Map<String, String> parse(String src) {
        Map<String, String> out = new LinkedHashMap<>();
        String lines = src.replaceAll("\\r\\n?", "\n");
        if (lines.startsWith("﻿")) lines = lines.substring(1);
        Matcher m = LINE.matcher(lines);
        while (m.find()) {
            String key = m.group(1);
            String value = m.group(2) == null ? "" : m.group(2);
            value = Js.trim(value);
            char first = value.isEmpty() ? 0 : value.charAt(0);
            value = QUOTED.matcher(value).replaceAll("$2");
            if (first == '"') value = value.replace("\\n", "\n").replace("\\r", "\r");
            out.put(key, value);
        }
        return out;
    }

    public static Map<String, String> load(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }
}
