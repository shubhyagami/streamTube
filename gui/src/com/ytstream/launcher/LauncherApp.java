package com.ytstream.launcher;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.TransferHandler;
import javax.swing.border.EmptyBorder;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;
import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LauncherApp extends JFrame {

    private static final int MAX_LOG_LINES = 4000;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final AppConfig config = new AppConfig();
    private final ServerProcess server = new ServerProcess();
    private final ExecutorService actions = Executors.newSingleThreadExecutor(
            r -> daemon(r, "launcher-action"));
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2,
            r -> daemon(r, "launcher-poll"));
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicBoolean pollBusy = new AtomicBoolean();

    private volatile LogTailer tailer;
    private volatile int activePort = 8080;

    private JTextField jarField;
    private JTextField portField;
    private JTextField jvmArgsField;
    private JTextArea logArea;
    private JButton startButton;
    private JButton stopButton;
    private JButton restartButton;
    private JButton openButton;
    private JButton browseButton;
    private JButton saveButton;
    private JButton clearButton;
    private JCheckBox autoScrollBox;
    private JCheckBox stampBox;
    private JLabel statusLabel;
    private JLabel uptimeLabel;
    private JLabel detailLabel;
    private JLabel logPathLabel;

    public LauncherApp() {
        super("streamTube // SERVER CONTROL");
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        initComponents();
        buildUi();
        loadSettings();
        wire();
        attachExistingLog();
        bootLog();
        updateButtons();
        renderStatus(false, isPortOpen(activePort));
        setSize(1040, 720);
        setMinimumSize(new Dimension(900, 620));
        setLocationRelativeTo(null);
        scheduler.scheduleWithFixedDelay(this::tailTick, 250, 250, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::probeTick, 500, 1200, TimeUnit.MILLISECONDS);
    }

    public static void main(String[] args) {
        for (String arg : args) {
            if ("--selftest".equalsIgnoreCase(arg)) {
                selfTest();
                return;
            }
        }
        SwingUtilities.invokeLater(() -> {
            Theme.apply();
            LauncherApp app = new LauncherApp();
            app.setVisible(true);
        });
    }

    private static void selfTest() {
        Path jar = AppConfig.discoverServerJar(null);
        AppConfig probe = new AppConfig();
        System.out.println("launcher.dir   = " + AppConfig.launcherDir());
        System.out.println("java.exe       = " + probe.javaExePath());
        System.out.println("server.jar     = " + (jar == null ? "<not found>" : jar));
        System.out.println("port           = " + probe.port());
        System.out.println("settings.file  = " + (probe.configFile() == null ? "<none>" : probe.configFile()));
        System.out.println("log.tailer     = " + LogTailer.class.getName());
        System.out.println("selftest       = OK");
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    private void initComponents() {
        jarField = field("Absolute path to yt-stream.jar (auto-detected when empty)");
        portField = field("HTTP port for the server");
        jvmArgsField = field("Optional JVM flags, e.g. -Xmx512m");
        portField.setColumns(6);
        portField.setPreferredSize(new Dimension(96, 28));

        logArea = new JTextArea();
        logArea.setEditable(false);
        logArea.setLineWrap(false);
        logArea.setMargin(new Insets(8, 8, 8, 8));
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
        logArea.setBackground(Theme.LOG_BG);
        logArea.setForeground(new java.awt.Color(0xc3d2df));
        logArea.setCaretColor(Theme.ACCENT);

        startButton = button("START", Theme.GREEN);
        stopButton = button("STOP", Theme.RED);
        restartButton = button("RESTART", Theme.CYAN);
        openButton = button("OPEN", Theme.ACCENT);
        browseButton = button("BROWSE", Theme.FG);
        saveButton = button("SAVE LOG", Theme.FG);
        clearButton = button("CLEAR", Theme.FG);

        autoScrollBox = new JCheckBox("AUTO-SCROLL", true);
        stampBox = new JCheckBox("TIMESTAMPS", true);
        styleCheck(autoScrollBox);
        styleCheck(stampBox);

        statusLabel = new JLabel("STOPPED");
        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.BOLD, 13f));
        statusLabel.setForeground(Theme.RED);

        uptimeLabel = new JLabel("uptime --");
        uptimeLabel.setForeground(Theme.DIM);

        detailLabel = new JLabel();
        detailLabel.setForeground(Theme.DIM);

        logPathLabel = new JLabel("no log attached");
        logPathLabel.setForeground(Theme.DIM);
        logPathLabel.setFont(logPathLabel.getFont().deriveFont(11f));
    }

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(Theme.BG);
        root.setBorder(new EmptyBorder(12, 12, 12, 12));
        root.add(configPanel(), BorderLayout.NORTH);
        root.add(logPanel(), BorderLayout.CENTER);
        root.add(statusPanel(), BorderLayout.SOUTH);
        setContentPane(root);
    }

    private JPanel configPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBackground(Theme.PANEL);
        panel.setBorder(BorderFactory.createCompoundBorder(Theme.line(), new EmptyBorder(10, 14, 12, 14)));

        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 5, 4, 5);

        c.gridx = 0;
        c.gridy = 0;
        c.gridwidth = 5;
        c.weightx = 1;
        c.anchor = GridBagConstraints.WEST;
        panel.add(titleLabel(), c);

        c.gridy = 1;
        c.gridwidth = 1;
        c.weightx = 0;
        c.anchor = GridBagConstraints.EAST;
        c.fill = GridBagConstraints.NONE;
        panel.add(caption("SERVER JAR"), c);

        c.gridx = 1;
        c.weightx = 1;
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;
        panel.add(jarField, c);

        c.gridx = 2;
        c.weightx = 0;
        c.fill = GridBagConstraints.NONE;
        panel.add(browseButton, c);

        c.gridy = 2;
        c.gridx = 0;
        c.anchor = GridBagConstraints.EAST;
        panel.add(caption("PORT"), c);

        c.gridx = 1;
        c.weightx = 0;
        c.fill = GridBagConstraints.NONE;
        panel.add(portField, c);

        c.gridx = 2;
        c.anchor = GridBagConstraints.EAST;
        panel.add(caption("JVM ARGS"), c);

        c.gridx = 3;
        c.weightx = 1;
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;
        panel.add(jvmArgsField, c);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        buttons.setOpaque(false);
        buttons.add(startButton);
        buttons.add(stopButton);
        buttons.add(restartButton);
        buttons.add(openButton);
        buttons.add(clearButton);
        buttons.add(saveButton);

        JPanel checks = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        checks.setOpaque(false);
        checks.add(stampBox);
        checks.add(autoScrollBox);

        JPanel bar = new JPanel(new BorderLayout(8, 0));
        bar.setOpaque(false);
        bar.add(buttons, BorderLayout.WEST);
        bar.add(checks, BorderLayout.EAST);

        c.gridy = 3;
        c.gridx = 0;
        c.gridwidth = 5;
        c.weightx = 1;
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;
        panel.add(bar, c);

        return panel;
    }

    private JPanel logPanel() {
        JPanel panel = new JPanel(new BorderLayout(0, 6));
        panel.setBackground(Theme.BG);

        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        JLabel label = caption("LIVE LOG // STDOUT + STDERR");
        label.setForeground(Theme.CYAN);
        head.add(label, BorderLayout.WEST);
        head.add(logPathLabel, BorderLayout.EAST);
        panel.add(head, BorderLayout.NORTH);

        JScrollPane scroll = new JScrollPane(logArea);
        scroll.setBorder(BorderFactory.createCompoundBorder(Theme.line(), new EmptyBorder(4, 4, 4, 4)));
        scroll.getViewport().setBackground(Theme.LOG_BG);
        panel.add(scroll, BorderLayout.CENTER);
        return panel;
    }

    private JPanel statusPanel() {
        JPanel panel = new JPanel(new BorderLayout(14, 0));
        panel.setBackground(Theme.PANEL);
        panel.setBorder(BorderFactory.createCompoundBorder(Theme.line(), new EmptyBorder(8, 12, 8, 12)));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 14, 0));
        left.setOpaque(false);
        left.add(statusLabel);
        left.add(uptimeLabel);
        panel.add(left, BorderLayout.WEST);

        detailLabel.setHorizontalAlignment(JLabel.RIGHT);
        panel.add(detailLabel, BorderLayout.CENTER);
        return panel;
    }

    private JLabel titleLabel() {
        JLabel label = new JLabel("STREAMTUBE // SERVER CONTROL");
        label.setForeground(Theme.ACCENT);
        label.setFont(label.getFont().deriveFont(Font.BOLD, 14f));
        label.setBorder(new EmptyBorder(0, 0, 6, 0));
        return label;
    }

    private JLabel caption(String text) {
        JLabel label = new JLabel(text);
        label.setForeground(Theme.DIM);
        label.setFont(label.getFont().deriveFont(Font.BOLD, 11f));
        return label;
    }

    private JTextField field(String tooltip) {
        JTextField field = new JTextField();
        field.setBackground(Theme.FIELD);
        field.setForeground(Theme.FG);
        field.setCaretColor(Theme.ACCENT);
        field.setOpaque(true);
        field.setBorder(Theme.input());
        field.setToolTipText(tooltip);
        return field;
    }

    private JButton button(String text, java.awt.Color foreground) {
        JButton button = new JButton(text);
        button.setBackground(Theme.BUTTON);
        button.setForeground(foreground);
        button.setOpaque(true);
        button.setFocusPainted(false);
        button.setBorder(BorderFactory.createCompoundBorder(Theme.line(), new EmptyBorder(7, 14, 7, 14)));
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                button.setBackground(Theme.BUTTON_HOVER);
            }

            @Override
            public void mouseExited(MouseEvent e) {
                button.setBackground(Theme.BUTTON);
            }
        });
        return button;
    }

    private void styleCheck(JCheckBox box) {
        box.setOpaque(false);
        box.setForeground(Theme.DIM);
        box.setFont(box.getFont().deriveFont(Font.BOLD, 11f));
    }

    private void wire() {
        startButton.addActionListener(e -> runAction("start", this::startServer));
        stopButton.addActionListener(e -> runAction("stop", this::stopServer));
        restartButton.addActionListener(e -> runAction("restart", this::restartServer));
        browseButton.addActionListener(e -> chooseJar());
        openButton.addActionListener(e -> openBrowser());
        saveButton.addActionListener(e -> saveLog());
        clearButton.addActionListener(e -> logArea.setText(""));
        autoScrollBox.addActionListener(e -> config.setAutoScroll(autoScrollBox.isSelected()));
        stampBox.addActionListener(e -> config.setTimestamps(stampBox.isSelected()));
        jarField.addActionListener(e -> persist());
        portField.addActionListener(e -> persist());
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                exitFlow();
            }
        });
        setTransferHandler(dropHandler());
    }

    private TransferHandler dropHandler() {
        return new TransferHandler() {
            @Override
            public boolean canImport(TransferSupport support) {
                return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }

            @SuppressWarnings("unchecked")
            @Override
            public boolean importData(TransferSupport support) {
                if (!canImport(support)) {
                    return false;
                }
                try {
                    List<File> files = (List<File>) support.getTransferable()
                            .getTransferData(DataFlavor.javaFileListFlavor);
                    for (File file : files) {
                        if (file.getName().toLowerCase().endsWith(".jar")) {
                            jarField.setText(file.getAbsolutePath());
                            appendLog("[launcher] server jar set to " + file.getAbsolutePath());
                            return true;
                        }
                    }
                } catch (Exception e) {
                    appendLog("[launcher] drop failed: " + e.getMessage());
                }
                return false;
            }
        };
    }

    private void loadSettings() {
        String saved = config.serverJar();
        Path jar = null;
        if (saved != null && !saved.isBlank()) {
            Path candidate = Paths.get(saved);
            if (Files.isRegularFile(candidate)) {
                jar = candidate;
            }
        }
        if (jar == null) {
            jar = AppConfig.discoverServerJar(null);
        }
        if (jar != null) {
            jarField.setText(jar.toString());
        } else if (saved != null && !saved.isBlank()) {
            jarField.setText(saved);
        }
        portField.setText(String.valueOf(config.port()));
        activePort = config.port();
        jvmArgsField.setText(config.jvmArgs());
        autoScrollBox.setSelected(config.autoScroll());
        stampBox.setSelected(config.timestamps());
        detailLabel.setText("java " + System.getProperty("java.version") + "  |  "
                + (config.configFile() == null ? "settings n/a" : config.configFile().getFileName()));
    }

    private void bootLog() {
        appendLog("[launcher] streamTube GUI launcher ready (standalone, dependency-free)");
        appendLog("[launcher] java: " + config.javaExePath());
        appendLog("[launcher] server jar: " + (jarField.getText().isBlank()
                ? "<not found - use BROWSE>" : jarField.getText()));
        appendLog("[launcher] settings: " + (config.configFile() == null
                ? "<none>" : config.configFile().toAbsolutePath()));
        appendLog("[launcher] press START to launch the server");
    }

    private void attachExistingLog() {
        Path jar = jarField.getText().isBlank() ? null : Paths.get(jarField.getText().trim());
        if (jar == null || jar.getParent() == null) {
            return;
        }
        Path logs = jar.getParent().resolve("logs");
        if (!Files.isDirectory(logs)) {
            return;
        }
        Path newest = null;
        try (var stream = Files.list(logs)) {
            newest = stream.filter(p -> p.getFileName().toString().endsWith(".log"))
                    .sorted((a, b) -> Long.compare(modified(b), modified(a)))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return;
        }
        if (newest == null) {
            return;
        }
        try {
            long size = Files.size(newest);
            tailer = new LogTailer(newest, Math.max(0, size - 32768));
            logPathLabel.setText(newest.getFileName().toString() + " (attached)");
        } catch (IOException e) {
            appendLog("[launcher] could not attach log: " + e.getMessage());
        }
    }

    private long modified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private void runAction(String name, Runnable body) {
        if (!busy.compareAndSet(false, true)) {
            appendLog("[launcher] previous action still running - " + name + " ignored");
            return;
        }
        SwingUtilities.invokeLater(this::updateButtons);
        actions.execute(() -> {
            try {
                body.run();
            } catch (Exception e) {
                appendLog("[launcher] " + name + " failed: " + e.getMessage());
            } finally {
                busy.set(false);
                SwingUtilities.invokeLater(this::updateButtons);
            }
        });
    }

    private void startServer() {
        if (server.isRunning()) {
            appendLog("[launcher] already running (pid " + server.pid() + ")");
            return;
        }
        Path jar = resolveJar();
        if (jar == null) {
            appendLog("[launcher] server jar not found - use BROWSE or drop yt-stream.jar here");
            return;
        }
        int port = readPort();
        if (port < 1 || port > 65535) {
            appendLog("[launcher] invalid port: '" + portField.getText() + "'");
            return;
        }
        if (isPortOpen(port)) {
            appendLog("[launcher] port " + port + " is already in use - stop that process or change PORT");
            return;
        }
        Path logFile;
        try {
            logFile = newLogFile(jar);
        } catch (IOException e) {
            appendLog("[launcher] cannot create log file: " + e.getMessage());
            return;
        }
        List<String> command = buildCommand(jar, port);
        appendLog("[launcher] exec: " + String.join(" ", command));
        appendLog("[launcher] log: " + logFile.toAbsolutePath());
        try {
            server.start(command, jar.getParent(), binEnv(jar), logFile, this::appendLog);
        } catch (IOException | RuntimeException e) {
            appendLog("[launcher] start failed: " + e.getMessage());
            return;
        }
        activePort = port;
        tailer = new LogTailer(logFile, 0);
        logPathLabel.setText(logFile.getFileName().toString());
        persist();
        appendLog("[launcher] started (pid " + server.pid() + ")");
    }

    private void stopServer() {
        if (!server.isRunning()) {
            appendLog("[launcher] no server process owned by this launcher");
            return;
        }
        long pid = server.pid();
        appendLog("[launcher] stopping pid " + pid + " ...");
        boolean stopped = server.stop(8000);
        appendLog(stopped
                ? "[launcher] stopped pid " + pid
                : "[launcher] pid " + pid + " did not stop in time");
    }

    private void restartServer() {
        if (server.isRunning()) {
            stopServer();
        }
        if (!server.isRunning()) {
            startServer();
        }
    }

    private Path resolveJar() {
        String text = jarField.getText().trim();
        if (!text.isEmpty()) {
            Path typed = Paths.get(text);
            return Files.isRegularFile(typed) ? typed.toAbsolutePath().normalize() : null;
        }
        Path found = AppConfig.discoverServerJar(null);
        if (found != null) {
            jarField.setText(found.toString());
        }
        return found;
    }

    private int readPort() {
        try {
            return Integer.parseInt(portField.getText().trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private List<String> buildCommand(Path jar, int port) {
        List<String> command = new ArrayList<>();
        command.add(config.javaExePath().toString());
        String jvmArgs = jvmArgsField.getText().trim();
        if (!jvmArgs.isEmpty()) {
            for (String arg : jvmArgs.split("\\s+")) {
                if (!arg.isEmpty()) {
                    command.add(arg);
                }
            }
        }
        command.add("-jar");
        command.add(jar.toString());
        command.add("--server.port=" + port);
        return command;
    }

    private Path newLogFile(Path jar) throws IOException {
        Path dir = jar.getParent().resolve("logs");
        Files.createDirectories(dir);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        return dir.resolve("server-" + stamp + ".log");
    }

    private Map<String, String> binEnv(Path jar) {
        Path bin = jar.getParent().resolve("bin");
        if (!Files.isDirectory(bin)) {
            return Map.of();
        }
        String key = envKey("PATH");
        String current = System.getenv(key);
        String value = bin.toAbsolutePath() + (current == null || current.isBlank()
                ? "" : File.pathSeparator + current);
        Map<String, String> env = new HashMap<>();
        env.put(key, value);
        return env;
    }

    private String envKey(String name) {
        for (String key : System.getenv().keySet()) {
            if (key.equalsIgnoreCase(name)) {
                return key;
            }
        }
        return name;
    }

    private void openBrowser() {
        int port = readPort();
        if (port < 1) {
            appendLog("[launcher] invalid port: '" + portField.getText() + "'");
            return;
        }
        URI uri = URI.create("http://localhost:" + port);
        try {
            if (!Desktop.isDesktopSupported()
                    || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                appendLog("[launcher] open manually: " + uri);
                return;
            }
            Desktop.getDesktop().browse(uri);
            appendLog("[launcher] opening " + uri);
        } catch (Exception e) {
            appendLog("[launcher] could not open browser: " + e.getMessage());
        }
    }

    private void saveLog() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileFilter(new FileNameExtensionFilter("Text files (*.txt, *.log)", "txt", "log"));
        chooser.setSelectedFile(new File("streamtube-log-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".txt"));
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path target = chooser.getSelectedFile().toPath();
        try {
            Files.writeString(target, logArea.getText(), StandardCharsets.UTF_8);
            appendLog("[launcher] log saved to " + target.toAbsolutePath());
        } catch (IOException e) {
            appendLog("[launcher] could not save log: " + e.getMessage());
        }
    }

    private void chooseJar() {
        JFileChooser chooser = new JFileChooser();
        String current = jarField.getText().trim();
        if (!current.isEmpty()) {
            Path path = Paths.get(current);
            Path dir = Files.isRegularFile(path) ? path.getParent()
                    : Files.isDirectory(path) ? path : path.getParent();
            if (dir != null && Files.isDirectory(dir)) {
                chooser.setCurrentDirectory(dir.toFile());
            }
        }
        chooser.setFileFilter(new FileNameExtensionFilter("Java archive (*.jar)", "jar"));
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            jarField.setText(chooser.getSelectedFile().getAbsolutePath());
            appendLog("[launcher] server jar set to " + jarField.getText());
        }
    }

    private void persist() {
        config.setServerJar(jarField.getText().trim());
        int port = readPort();
        if (port > 0) {
            config.setPort(port);
        }
        config.setJvmArgs(jvmArgsField.getText());
        config.setTimestamps(stampBox.isSelected());
        config.setAutoScroll(autoScrollBox.isSelected());
        config.save();
    }

    private void exitFlow() {
        if (!server.isRunning()) {
            shutdown();
            return;
        }
        Object[] options = {"STOP & EXIT", "KEEP RUNNING", "CANCEL"};
        int choice = JOptionPane.showOptionDialog(this,
                "The server is running (pid " + server.pid() + ").\n\n"
                        + "STOP & EXIT - shut down the server, then close this launcher.\n"
                        + "KEEP RUNNING - close the launcher and leave the server online.",
                "streamTube", JOptionPane.YES_NO_CANCEL_OPTION,
                JOptionPane.QUESTION_MESSAGE, null, options, options[2]);
        if (choice == 0) {
            runAction("exit", () -> {
                stopServer();
                SwingUtilities.invokeLater(this::shutdown);
            });
        } else if (choice == 1) {
            appendLog("[launcher] closing launcher, server stays online (pid " + server.pid() + ")");
            shutdown();
        }
    }

    private void shutdown() {
        scheduler.shutdownNow();
        actions.shutdown();
        dispose();
        System.exit(0);
    }

    private void tailTick() {
        LogTailer current = tailer;
        if (current == null || !pollBusy.compareAndSet(false, true)) {
            return;
        }
        try {
            List<String> lines = current.poll();
            for (String line : lines) {
                appendLog(line);
            }
        } catch (IOException e) {
            appendLog("[launcher] log read failed: " + e.getMessage());
        } finally {
            pollBusy.set(false);
        }
    }

    private void probeTick() {
        boolean running = server.isRunning();
        boolean online = isPortOpen(activePort);
        SwingUtilities.invokeLater(() -> renderStatus(running, online));
    }

    private void renderStatus(boolean running, boolean online) {
        if (running && online) {
            statusLabel.setText("ONLINE");
            statusLabel.setForeground(Theme.GREEN);
            uptimeLabel.setText("uptime " + uptime());
        } else if (running) {
            statusLabel.setText("STARTING");
            statusLabel.setForeground(Theme.ACCENT);
            uptimeLabel.setText("uptime " + uptime());
        } else if (online) {
            statusLabel.setText("EXTERNAL");
            statusLabel.setForeground(Theme.AMBER);
            uptimeLabel.setText("uptime --");
        } else {
            statusLabel.setText("STOPPED");
            statusLabel.setForeground(Theme.RED);
            uptimeLabel.setText("uptime --");
        }
    }

    private String uptime() {
        long startedAt = server.startedAtMillis();
        if (startedAt <= 0) {
            return "--";
        }
        long total = Math.max(0, System.currentTimeMillis() - startedAt) / 1000;
        return String.format("%02d:%02d:%02d", total / 3600, (total / 60) % 60, total % 60);
    }

    private boolean isPortOpen(int port) {
        if (port < 1) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 350);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void updateButtons() {
        boolean running = server.isRunning();
        boolean locked = busy.get();
        boolean free = !running && !locked;
        startButton.setEnabled(free);
        stopButton.setEnabled(running && !locked);
        restartButton.setEnabled(running && !locked);
        browseButton.setEnabled(free);
        jarField.setEditable(free);
        portField.setEditable(free);
        jvmArgsField.setEditable(free);
    }

    private void appendLog(String line) {
        if (line == null) {
            return;
        }
        SwingUtilities.invokeLater(() -> {
            String text = stampBox.isSelected()
                    ? LocalTime.now().format(STAMP) + " | " + line : line;
            Document doc = logArea.getDocument();
            try {
                int count = doc.getDefaultRootElement().getElementCount();
                if (count > MAX_LOG_LINES) {
                    int excess = count - (MAX_LOG_LINES - 400);
                    int end = doc.getDefaultRootElement().getElement(excess - 1).getEndOffset();
                    doc.remove(0, Math.min(end, doc.getLength()));
                }
                doc.insertString(doc.getLength(), text + System.lineSeparator(), null);
            } catch (BadLocationException e) {
                logArea.append(text + System.lineSeparator());
            }
            if (autoScrollBox.isSelected()) {
                logArea.setCaretPosition(logArea.getDocument().getLength());
            }
        });
    }
}
