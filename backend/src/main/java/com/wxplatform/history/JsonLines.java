package com.wxplatform.history;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 逐行读取，不把整个文件放进内存。编码错误或单行过长时停止，不猜测内容。 */
final class JsonLines implements Closeable {

    private static final int MAX_LINE = 2_000_000;

    private final BufferedReader reader;
    private long number;

    JsonLines(Path file) throws IOException {
        reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file),
                StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)), 1 << 16);
    }

    /** 下一行，文件结束返回 null。 */
    String next() throws IOException {
        StringBuilder line = new StringBuilder();
        try {
            int c;
            while ((c = reader.read()) != -1 && c != '\n') {
                if (line.length() >= MAX_LINE) {
                    throw new IOException("第 " + (number + 1) + " 行过长，不是逐行 JSON 文件");
                }
                line.append((char) c);
            }
            if (c == -1 && line.isEmpty()) {
                return null;
            }
        } catch (CharacterCodingException e) {
            throw new IOException("第 " + (number + 1) + " 行附近不是 UTF-8 编码");
        }
        number++;
        if (number == 1 && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
            line.deleteCharAt(0);
        }
        return line.toString();
    }

    /** 刚读取的行号，从 1 开始。 */
    long number() {
        return number;
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }
}
