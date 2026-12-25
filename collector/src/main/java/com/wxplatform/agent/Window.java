package com.wxplatform.agent;

import tools.jackson.databind.JsonNode;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.UIManager;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.Map;

/** 配置向导和状态窗口。关闭窗口后留在系统托盘继续运行。 */
final class Window {

    private static final Map<String, String> STATES = Map.of("CONNECTED", "已连接", "CONNECTING", "连接中",
            "RECONNECT_WAIT", "等待重连", "WAITING_CONFIG", "等待后台配置", "BLOCKED", "后台拒绝，已暂停");
    private static final String RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    private static final String RUN_NAME = "WechatCollector";

    private final Settings settings;
    private final JFrame frame = new JFrame("微信采集端");
    private final JTextField wercBase = new JTextField(32);
    private final JTextField account = new JTextField(32);
    private final JPasswordField token = new JPasswordField(32);
    private final JTextField serverBase = new JTextField(32);
    private final JTextField code = new JTextField(32);
    private final JCheckBox send = new JCheckBox("发送后台审核通过的消息");
    private final JCheckBox media = new JCheckBox("上传图片、文件、视频和语音");
    private final JCheckBox autostart = new JCheckBox("登录 Windows 后自动启动");
    private final JButton save = new JButton("保存并启动");
    private final JTextArea state = new JTextArea(10, 48);
    private Collector collector;
    private boolean hasTray;

    private Window(Settings settings) {
        this.settings = settings;
    }

    static void open(Settings settings, boolean onlyOne) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception e) {
                Main.log("使用默认界面样式");
            }
            if (!onlyOne) {
                JOptionPane.showMessageDialog(null, "采集端已经在运行，请在系统托盘中打开。");
                System.exit(0);
            }
            new Window(settings).show();
        });
    }

    private void show() {
        wercBase.setText(settings.wercBase());
        account.setText(settings.accountId());
        serverBase.setText(settings.serverBase());
        send.setSelected(settings.sendEnabled());
        media.setSelected(settings.mediaEnabled());
        autostart.setSelected(autostartEnabled());
        autostart.setEnabled(launcher() != null);

        JPanel form = new JPanel(new GridBagLayout());
        row(form, 0, "WeRC 本机地址", wercBase);
        row(form, 1, "WeRC 账号 ID", account);
        row(form, 2, settings.wercToken().isEmpty() ? "WeRC 令牌" : "WeRC 令牌（留空不改）", token);
        row(form, 3, "后台地址", serverBase);
        row(form, 4, settings.serverKey().isEmpty() ? "绑定码" : "新绑定码（留空不改）", code);
        row(form, 5, "", media);
        row(form, 6, "", send);
        row(form, 7, "", autostart);
        state.setEditable(false);
        state.setLineWrap(true);
        state.setOpaque(false);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        buttons.add(save);
        save.addActionListener(e -> save());
        JPanel content = new JPanel(new BorderLayout(8, 12));
        content.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));
        content.add(form, BorderLayout.NORTH);
        content.add(state, BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);
        frame.setContentPane(content);
        frame.pack();
        frame.setLocationRelativeTo(null);
        addTray();
        frame.setDefaultCloseOperation(hasTray ? JFrame.HIDE_ON_CLOSE : JFrame.EXIT_ON_CLOSE);

        if (settings.problem() == null) {
            start();
        }
        frame.setVisible(collector == null || !hasTray);
        update();
        new Timer(2000, e -> update()).start();
    }

    private static void row(JPanel form, int y, String label, JComponent control) {
        GridBagConstraints at = new GridBagConstraints();
        at.gridy = y;
        at.insets = new Insets(4, 4, 4, 8);
        at.anchor = GridBagConstraints.WEST;
        form.add(new JLabel(label), at);
        at.gridx = 1;
        at.weightx = 1;
        at.fill = GridBagConstraints.HORIZONTAL;
        form.add(control, at);
    }

    private void addTray() {
        if (!SystemTray.isSupported()) {
            return;
        }
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(0x1AAD19));
        g.fillOval(1, 1, 14, 14);
        g.dispose();
        PopupMenu menu = new PopupMenu();
        MenuItem open = new MenuItem("打开");
        open.addActionListener(e -> frame.setVisible(true));
        MenuItem exit = new MenuItem("退出（停止采集）");
        exit.addActionListener(e -> System.exit(0));
        menu.add(open);
        menu.add(exit);
        TrayIcon icon = new TrayIcon(image, "微信采集端", menu);
        icon.addActionListener(e -> frame.setVisible(true));
        try {
            SystemTray.getSystemTray().add(icon);
            hasTray = true;
        } catch (java.awt.AWTException e) {
            Main.log("无法显示托盘图标：" + e.getMessage());
        }
    }

    private void save() {
        String wercUrl = Settings.stripSlash(wercBase.getText());
        String serverUrl = Settings.stripSlash(serverBase.getText());
        String newToken = new String(token.getPassword()).trim();
        String bindCode = code.getText().trim();
        String accountId = account.getText().trim();
        String problem = Settings.checkWerc(wercUrl);
        if (problem == null) {
            problem = Settings.checkServer(serverUrl);
        }
        if (problem == null && (accountId.isEmpty() || newToken.isEmpty() && settings.wercToken().isEmpty())) {
            problem = "请填写 WeRC 账号 ID 和令牌";
        }
        boolean moved = !serverUrl.equals(settings.serverBase()) || !accountId.equals(settings.accountId());
        if (problem == null && bindCode.isEmpty() && (settings.serverKey().isEmpty() || moved)) {
            problem = "首次使用、更换后台或更换账号时，请填写管理后台生成的绑定码";
        }
        if (problem != null) {
            JOptionPane.showMessageDialog(frame, problem);
            return;
        }
        save.setEnabled(false);
        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws Exception {
                if (!bindCode.isEmpty()) {
                    bind(serverUrl, accountId, bindCode);
                }
                settings.set("werc.base-url", wercUrl);
                settings.set("werc.account-id", accountId);
                if (!newToken.isEmpty()) {
                    settings.set("werc.token", newToken);
                }
                settings.set("server.base-url", serverUrl);
                settings.set("collector.send-enabled", Boolean.toString(send.isSelected()));
                settings.set("collector.download-media", Boolean.toString(media.isSelected()));
                settings.save();
                if (launcher() != null && autostart.isSelected() != autostartEnabled()) {
                    setAutostart(autostart.isSelected());
                }
                return null;
            }

            @Override
            protected void done() {
                save.setEnabled(true);
                try {
                    get();
                    token.setText("");
                    code.setText("");
                    start();
                } catch (Exception e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    JOptionPane.showMessageDialog(frame, "没有保存成功：" + cause.getMessage());
                }
                update();
            }
        }.execute();
    }

    private void bind(String serverUrl, String accountId, String bindCode) throws Exception {
        Api.Reply reply = new Api(serverUrl, "X-Collector-Version", Main.version().replaceAll("[^\\x21-\\x7e]", "-"))
                .post("/api/ingest/bind", Json.object().put("code", bindCode).toString());
        if (!reply.ok()) {
            throw new Api.HttpException(reply);
        }
        JsonNode bound = reply.json();
        // 绑定码只能用一次，先保存凭据再检查账号。
        settings.set("server.base-url", serverUrl);
        settings.set("server.ingest-key", bound.path("key").asString());
        settings.save();
        if (!accountId.equals(bound.path("account_id").asString())) {
            throw new IOException("绑定码属于另一个微信账号，请核对 WeRC 账号 ID");
        }
    }

    private void start() {
        if (collector != null) {
            collector.stop();
        }
        try {
            collector = new Collector(settings);
            collector.start();
        } catch (IOException e) {
            collector = null;
            JOptionPane.showMessageDialog(frame, e.getMessage());
        }
    }

    private void update() {
        if (collector == null) {
            state.setText("还没有启动。绑定码在管理后台“采集状态”页生成。");
            return;
        }
        Status s = collector.status;
        state.setText("后台连接：" + s.server
                + "\n收消息：" + STATES.getOrDefault(s.messages, s.messages) + "，已处理到 " + s.messagePosition
                + (s.messageError == null ? "" : "\n    " + s.messageError)
                + "\n作者更新：" + STATES.getOrDefault(s.events, s.events)
                + (s.eventError == null ? "" : "\n    " + s.eventError)
                + "\n采集群数：" + s.groups + "，本次已上传 " + s.uploaded.get() + " 条，范围外 " + s.skipped.get() + " 条未上传"
                + "\n附件：" + (settings.mediaEnabled() ? "本次已上传 " + s.files.get() + " 个" : "未开启")
                + (s.mediaError == null ? "" : "\n    " + s.mediaError)
                + "\n发送：" + (!s.sendEnabled ? "未开启" : !s.sendAllowed ? "后台没有授予发送权限"
                        : "已开启，本次已处理 " + s.sent.get() + " 条")
                + (s.sendError == null ? "" : "\n    " + s.sendError)
                + "\n\n注销 Windows 或退出微信会停止收消息；只断开远程桌面不影响。");
    }

    // ---- 开机自启，只写当前用户的启动项 ----

    /** 打包后的 exe 路径；直接用 java 运行时为 null。 */
    private static String launcher() {
        return System.getProperty("jpackage.app-path");
    }

    private static boolean autostartEnabled() {
        try {
            return launcher() != null && reg("query", RUN_KEY, "/v", RUN_NAME) == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static void setAutostart(boolean on) throws IOException, InterruptedException {
        int exit = on ? reg("add", RUN_KEY, "/v", RUN_NAME, "/t", "REG_SZ", "/d", "\\\"" + launcher() + "\\\"", "/f")
                : reg("delete", RUN_KEY, "/v", RUN_NAME, "/f");
        if (exit != 0) {
            throw new IOException("无法修改开机启动项");
        }
    }

    private static int reg(String... args) throws IOException, InterruptedException {
        String[] command = new String[args.length + 1];
        command[0] = "reg";
        System.arraycopy(args, 0, command, 1, args.length);
        return new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }
}
