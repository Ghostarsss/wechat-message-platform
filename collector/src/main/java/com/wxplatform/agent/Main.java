package com.wxplatform.agent;

import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 用法：wechat-collector [--console] [配置文件]。
 * 默认打开配置和状态窗口；--console 不打开窗口，适合服务器或任务计划程序。
 */
public final class Main {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss");
    private static final long MAX_LOG = 5 * 1024 * 1024;
    private static Path logFile;

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        boolean console = GraphicsEnvironment.isHeadless();
        Path file = null;
        for (String arg : args) {
            if (arg.equals("--console")) {
                console = true;
            } else {
                file = Path.of(arg);
            }
        }
        if (file == null) {
            String data = System.getenv("LOCALAPPDATA");
            file = Path.of(data == null ? System.getProperty("user.home") : data, "WechatCollector",
                    "collector.properties");
        }
        file = file.toAbsolutePath();
        Files.createDirectories(file.getParent());
        logFile = file.resolveSibling("collector.log");

        // 两个进程同时采集会重复发送和争抢进度，只允许运行一个。
        FileChannel channel = FileChannel.open(file.resolveSibling("collector.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = channel.tryLock();
        Settings settings = Settings.load(file);
        if (!console) {
            Window.open(settings, lock != null);
            return;
        }
        String problem = lock == null ? "采集端已经在运行" : settings.problem();
        if (problem != null) {
            System.err.println(problem);
            System.exit(2);
        }
        Collector collector = new Collector(settings);
        collector.start();
        Runtime.getRuntime().addShutdownHook(new Thread(collector::stop));
        Thread.currentThread().join();
    }

    static String version() {
        String version = Main.class.getPackage().getImplementationVersion();
        return version == null ? "开发版" : version;
    }

    /** 日志只记录位置、状态和错误，不记录聊天内容和凭据。 */
    static synchronized void log(String text) {
        String line = LocalDateTime.now().format(TIME) + " " + text.replaceAll("[\r\n]+", " ");
        System.out.println(line);
        if (logFile == null) {
            return;
        }
        try {
            if (Files.exists(logFile) && Files.size(logFile) > MAX_LOG) {
                Files.move(logFile, logFile.resolveSibling("collector.old.log"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(logFile, line + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("写日志失败：" + e.getMessage());
        }
    }
}
