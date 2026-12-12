import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.table.AbstractTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Swing client for TodoSyncServer. */
public final class TodoSyncClientGUI extends JFrame {
    private static final long serialVersionUID = 1L;
    private final JLabel connectionLabel = new JLabel("Disconnected");
    private final JLabel usernameLabel = new JLabel();
    private final JLabel versionLabel = new JLabel("v0");
    private final JLabel statusLabel = new JLabel(" ");
    private final JTextArea logArea = new JTextArea(7, 80);
    private final JTextField addField = new JTextField(35);
    private final TaskTableModel tableModel = new TaskTableModel();
    private final JTable table = new JTable(tableModel);
    private final transient Map<Integer, TaskRow> rows = new LinkedHashMap<>();
    private transient volatile Socket socket;
    private transient volatile BufferedWriter writer;
    private volatile long connectionId;
    private String host;
    private int port;
    private String username;
    private int version;
    private boolean closing;

    private TodoSyncClientGUI(String host, int port, String username) {
        super("Real-Time Shared To-Do & Notes");
        this.host = host;
        this.port = port;
        this.username = username;
        buildUi();
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() { @Override public void windowClosing(WindowEvent e) { quit(); } });
        connect();
    }

    private void buildUi() {
        setLayout(new BorderLayout(8, 8));
        JPanel header = new JPanel(new FlowLayout(FlowLayout.LEFT));
        connectionLabel.setOpaque(true);
        connectionLabel.setForeground(Color.WHITE);
        setConnected(false);
        usernameLabel.setText("User: " + username);
        header.add(connectionLabel);
        header.add(usernameLabel);
        header.add(new JLabel("Version:"));
        header.add(versionLabel);
        JButton sync = new JButton("Sync"); sync.addActionListener(e -> send("SYNC")); header.add(sync);
        JButton reconnect = new JButton("Reconnect"); reconnect.addActionListener(e -> connect()); header.add(reconnect);
        JButton quit = new JButton("Quit"); quit.addActionListener(e -> quit()); header.add(quit);
        add(header, BorderLayout.NORTH);

        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFillsViewportHeight(true);
        table.getColumnModel().getColumn(0).setPreferredWidth(50);
        table.getColumnModel().getColumn(1).setPreferredWidth(70);
        table.getColumnModel().getColumn(2).setPreferredWidth(450);
        table.getColumnModel().getColumn(3).setPreferredWidth(140);
        table.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) { if (e.getClickCount() == 2) toggleSelected(); }
        });
        add(new JScrollPane(table), BorderLayout.CENTER);

        JPanel controls = new JPanel(new BorderLayout(5, 5));
        JPanel addPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton addButton = new JButton("Add");
        addButton.addActionListener(e -> addTask());
        addField.addActionListener(e -> addTask());
        addPanel.add(addField); addPanel.add(addButton);
        JPanel actionPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JButton toggle = new JButton("Toggle Done"); toggle.addActionListener(e -> toggleSelected());
        JButton edit = new JButton("Edit Selected"); edit.addActionListener(e -> editSelected());
        JButton delete = new JButton("Delete"); delete.addActionListener(e -> deleteSelected());
        actionPanel.add(toggle); actionPanel.add(edit); actionPanel.add(delete);
        controls.add(addPanel, BorderLayout.NORTH); controls.add(actionPanel, BorderLayout.CENTER);
        controls.add(statusLabel, BorderLayout.SOUTH);

        JPanel logPanel = new JPanel(new BorderLayout());
        logPanel.setBorder(BorderFactory.createTitledBorder("Live TCP Socket Frame Log"));
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        logPanel.add(new JScrollPane(logArea), BorderLayout.CENTER);
        JPanel south = new JPanel(new GridLayout(2, 1, 2, 2));
        south.add(controls); south.add(logPanel);
        add(south, BorderLayout.SOUTH);
        setSize(900, 650);
        setLocationByPlatform(true);
    }

    private void connect() {
        if (closing) return;
        closeConnection(false);
        long id = ++connectionId;
        setConnected(false);
        appendLog("[SOCKET] Connecting to " + host + ":" + port);
        Thread thread = new Thread(() -> {
            try {
                Socket newSocket = new Socket(host, port);
                BufferedWriter newWriter = new BufferedWriter(new OutputStreamWriter(newSocket.getOutputStream(), StandardCharsets.UTF_8));
                BufferedReader reader = new BufferedReader(new InputStreamReader(newSocket.getInputStream(), StandardCharsets.UTF_8));
                socket = newSocket; writer = newWriter;
                SwingUtilities.invokeLater(() -> {
                    if (id != connectionId || closing) { closeConnection(false); return; }
                    setConnected(true); appendLog("[SOCKET] Connection established");
                    send("HELLO|" + clean(username)); send("SYNC");
                });
                String frame;
                while ((frame = reader.readLine()) != null) {
                    String received = frame;
                    SwingUtilities.invokeLater(() -> { if (id == connectionId) { appendLog("<<< " + received); handleFrame(received); } });
                }
                SwingUtilities.invokeLater(() -> { if (id == connectionId) { appendLog("[SOCKET] Server EOF"); disconnected("Server closed the connection"); } });
            } catch (IOException e) {
                SwingUtilities.invokeLater(() -> { if (id == connectionId) { appendLog("[SOCKET] " + e.getMessage()); disconnected("Connection failed: " + e.getMessage()); } });
            }
        }, "todo-server-listener");
        thread.setDaemon(true); thread.start();
    }

    private void send(String frame) {
        BufferedWriter out = writer;
        if (out == null) { appendLog("[SOCKET] Not connected"); return; }
        try {
            synchronized (out) { out.write(frame); out.newLine(); out.flush(); }
            appendLog(">>> " + frame);
        } catch (IOException e) { appendLog("[SOCKET] Send failed: " + e.getMessage()); disconnected("Disconnected"); }
    }

    private void handleFrame(String frame) {
        String[] p = frame.split("\\|", 7);
        if (p.length >= 3 && p[0].equals("SNAPSHOT")) {
            try { version = Integer.parseInt(p[1]); } catch (NumberFormatException ignored) { return; }
            rows.clear(); tableModel.fireTableDataChanged(); versionLabel.setText("v" + version); statusLabel.setText("Snapshot received");
        } else if (p.length >= 5 && p[0].equals("ITEM")) {
            putTask(p[1], p[2], p[3], p.length > 4 ? frame.substring(nthIndex(frame, 4) + 1) : "");
        } else if (p.length >= 7 && p[0].equals("EVENT")) {
            try { version = Integer.parseInt(p[1]); } catch (NumberFormatException ignored) { return; }
            versionLabel.setText("v" + version);
            String action = p[2];
            if (action.equals("DELETE")) removeTask(p[3]);
            else putTask(p[3], p[4], p[5], p[6]);
            statusLabel.setText(action + " received (v" + version + ")");
        } else if (p[0].equals("ERROR")) {
            statusLabel.setText(frame.substring("ERROR|".length()));
        }
    }

    private static int nthIndex(String value, int delimiters) {
        int index = -1;
        for (int i = 0; i < delimiters; i++) index = value.indexOf('|', index + 1);
        return index;
    }

    private void putTask(String idText, String completedText, String author, String text) {
        try {
            int id = Integer.parseInt(idText);
            rows.put(id, new TaskRow(id, completedText.equals("1"), author, text));
            tableModel.fireTableDataChanged();
        } catch (NumberFormatException ignored) { }
    }

    private void removeTask(String idText) {
        try { rows.remove(Integer.parseInt(idText)); tableModel.fireTableDataChanged(); } catch (NumberFormatException ignored) { }
    }

    private void addTask() {
        String text = addField.getText().trim();
        if (text.isEmpty()) return;
        send("ADD|" + clean(text)); addField.setText("");
    }

    private void toggleSelected() { TaskRow task = selectedTask(); if (task != null) send("TOGGLE|" + task.id); }
    private void deleteSelected() { TaskRow task = selectedTask(); if (task != null) send("DELETE|" + task.id); }
    private void editSelected() {
        TaskRow task = selectedTask(); if (task == null) return;
        String text = JOptionPane.showInputDialog(this, "Update task / note:", task.text);
        if (text != null && !text.trim().isEmpty()) send("EDIT|" + task.id + "|" + clean(text.trim()));
    }

    private TaskRow selectedTask() {
        int viewRow = table.getSelectedRow();
        if (viewRow < 0) { statusLabel.setText("Select a task first"); return null; }
        int modelRow = table.convertRowIndexToModel(viewRow);
        return modelRow >= 0 && modelRow < rows.size() ? new ArrayList<>(rows.values()).get(modelRow) : null;
    }

    private void setConnected(boolean connected) {
        connectionLabel.setText(connected ? "Connected" : "Disconnected");
        connectionLabel.setBackground(connected ? new Color(35, 135, 65) : new Color(170, 45, 45));
    }

    private void disconnected(String message) { setConnected(false); statusLabel.setText(message); closeConnection(false); }

    private void closeConnection(boolean halfClose) {
        BufferedWriter out = writer; Socket current = socket;
        writer = null; socket = null;
        if (out != null) try { if (halfClose) { synchronized (out) { out.write("QUIT"); out.newLine(); out.flush(); appendLog(">>> QUIT"); } } } catch (IOException ignored) { }
        if (current != null) {
            if (halfClose) try { current.shutdownOutput(); appendLog("[SOCKET] shutdownOutput() half-close"); } catch (IOException ignored) { }
            try { current.close(); } catch (IOException ignored) { }
        }
    }

    private void quit() {
        if (closing) return;
        closing = true; connectionId++; closeConnection(true); dispose();
    }

    private void appendLog(String line) {
        logArea.append(line + "\n");
        logArea.setCaretPosition(logArea.getDocument().getLength());
    }

    private static String clean(String text) { return text.replace('|', '/').replace('\r', ' ').replace('\n', ' '); }

    private static void launch(String[] args) {
        String host = args.length > 0 ? args[0] : "127.0.0.1";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 9090;
        String username = args.length > 2 ? args[2] : "Alice";
        if (args.length < 3) {
            JTextField hostField = new JTextField(host, 20);
            JTextField portField = new JTextField(String.valueOf(port), 8);
            JTextField nameField = new JTextField(username, 20);
            JPanel panel = new JPanel(new GridLayout(0, 2, 5, 5));
            panel.add(new JLabel("Server host:")); panel.add(hostField);
            panel.add(new JLabel("Port:")); panel.add(portField);
            panel.add(new JLabel("Username:")); panel.add(nameField);
            if (JOptionPane.showConfirmDialog(null, panel, "Connect to To-Do Server", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
            host = hostField.getText().trim(); username = nameField.getText().trim();
            try { port = Integer.parseInt(portField.getText().trim()); } catch (NumberFormatException e) { JOptionPane.showMessageDialog(null, "Port must be a number"); return; }
        }
        final String finalHost = host;
        final String finalUsername = username.isBlank() ? "Guest" : username;
        final int finalPort = port;
        SwingUtilities.invokeLater(() -> new TodoSyncClientGUI(finalHost, finalPort, finalUsername).setVisible(true));
    }

    public static void main(String[] args) { launch(args); }

    private static final class TaskRow {
        final int id; final boolean completed; final String author; final String text;
        TaskRow(int id, boolean completed, String author, String text) { this.id = id; this.completed = completed; this.author = author; this.text = text; }
    }

    private final class TaskTableModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private final String[] columns = {"ID", "Status", "Task / Note", "Last Updated By"};
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return columns.length; }
        @Override public String getColumnName(int column) { return columns[column]; }
        @Override public Object getValueAt(int row, int column) {
            List<TaskRow> values = new ArrayList<>(rows.values());
            if (row < 0 || row >= values.size()) return "";
            TaskRow item = values.get(row);
            return switch (column) { case 0 -> item.id; case 1 -> item.completed ? "[X]" : "[ ]"; case 2 -> item.text; case 3 -> item.author; default -> ""; };
        }
        @Override public boolean isCellEditable(int row, int column) { return false; }
    }
}
