package com.wxplatform.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** 保存在文件里的处理进度。文件损坏时停止，而不是从头重放。 */
final class Positions {

    private final Path file;
    private volatile long value;

    Positions(Path file, long initial) throws IOException {
        this.file = file;
        this.value = initial;
        if (Files.exists(file)) {
            String text = Files.readString(file).trim();
            try {
                value = Long.parseLong(text);
            } catch (NumberFormatException e) {
                throw new IOException("进度文件损坏：" + file + "。请填回正确的数字，或删除后从头补收。");
            }
        }
    }

    long get() {
        return value;
    }

    synchronized void advance(long position) throws IOException {
        if (position <= value) {
            return;
        }
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, Long.toString(position));
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        value = position;
    }
}
