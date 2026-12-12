import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Persistent TCP server for the shared to-do and notes demo. */
public final class TodoSyncServer {
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final Object stateLock = new Object();
    private final ConcurrentHashMap<ClientHandler, Boolean> clients = new ConcurrentHashMap<>();
    private final List<Task> tasks = new ArrayList<>();
    private final Path database;
    private volatile boolean running = true;
    private volatile ServerSocket serverSocket;
    private int version;
    private int nextId = 1;

    private TodoSyncServer(Path database) throws IOException {
        this.database = database;
        loadState();
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? parsePort(args[0]) : 9090;
        Path database = Path.of(args.length > 1 ? args[1] : "tasks.db").toAbsolutePath();
        new TodoSyncServer(database).serve(port);
    }

    private static int parsePort(String value) {
        int port = Integer.parseInt(value);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be between 1 and 65535");
        return port;
    }

    private void serve(int port) throws IOException {
        ServerSocket listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new java.net.InetSocketAddress(port));
        serverSocket = listener;
        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "todo-shutdown"));
        log("SERVER", "Listening on port " + port + "; database=" + database);
        while (running) {
            try {
                Socket socket = listener.accept();
                log("SOCKET", "Accepted connection from " + socket.getRemoteSocketAddress());
                ClientHandler handler = new ClientHandler(socket);
                clients.put(handler, Boolean.TRUE);
                Thread thread = new Thread(handler, "todo-client-" + socket.getPort());
                thread.setDaemon(true);
                thread.start();
            } catch (IOException e) {
                if (running) log("ERROR", "Accept failed: " + e.getMessage());
            }
        }
    }

    private void loadState() throws IOException {
        if (!Files.exists(database)) return;
        List<String> lines = Files.readAllLines(database, StandardCharsets.UTF_8);
        int loadedVersion = 0;
        int loadedNextId = 1;
        List<Task> loaded = new ArrayList<>();
        for (String line : lines) {
            String[] fields = line.split("\\|", 5);
            if (fields.length == 3 && fields[0].equals("STATE")) {
                loadedVersion = Integer.parseInt(fields[1]);
                loadedNextId = Integer.parseInt(fields[2]);
            } else if (fields.length == 5 && fields[0].equals("ITEM")) {
                loaded.add(new Task(Integer.parseInt(fields[1]), fields[2].equals("1"), fields[3], fields[4]));
            } else if (!line.isBlank()) {
                throw new IOException("Invalid database record: " + line);
            }
        }
        synchronized (stateLock) {
            version = loadedVersion;
            nextId = loadedNextId;
            tasks.addAll(loaded);
        }
        log("STORE", "Loaded " + loaded.size() + " task(s), version " + version);
    }

    private void saveStateLocked() throws IOException {
        Path parent = database.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path temporary = database.resolveSibling(database.getFileName() + ".tmp");
        try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
            writer.write("STATE|" + version + "|" + nextId);
            writer.newLine();
            for (Task task : tasks) {
                writer.write("ITEM|" + task.id + "|" + (task.completed ? "1" : "0") + "|" + clean(task.author) + "|" + clean(task.text));
                writer.newLine();
            }
        }
        try {
            Files.move(temporary, database, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicMoveFailure) {
            Files.move(temporary, database, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.replace('|', '/').replace('\r', ' ').replace('\n', ' ');
    }

    private void handle(ClientHandler client, String line) {
        if (line.equals("SYNC")) {
            sendSnapshot(client);
            return;
        }
        if (line.equals("QUIT")) {
            client.graceful = true;
            return;
        }
        String[] parts = line.split("\\|", 3);
        switch (parts[0]) {
            case "HELLO" -> {
                client.username = clean(parts.length > 1 && !parts[1].isBlank() ? parts[1] : "Guest-" + client.socket.getPort());
                log("CLIENT", client.username + " registered");
            }
            case "ADD" -> {
                int separator = line.indexOf('|');
                String text = separator < 0 ? "" : line.substring(separator + 1);
                if (text.isBlank()) { client.send("ERROR|Task text cannot be empty"); return; }
                mutateAdd(client, clean(text));
            }
            case "TOGGLE" -> {
                if (parts.length != 2) { client.send("ERROR|Malformed TOGGLE command"); return; }
                Integer id = parseId(parts[1], client);
                if (id != null) mutateToggle(client, id);
            }
            case "EDIT" -> {
                if (parts.length != 3 || parts[2].isBlank()) { client.send("ERROR|Malformed EDIT command"); return; }
                Integer id = parseId(parts[1], client);
                if (id != null) mutateEdit(client, id, clean(parts[2]));
            }
            case "DELETE" -> {
                if (parts.length != 2) { client.send("ERROR|Malformed DELETE command"); return; }
                Integer id = parseId(parts[1], client);
                if (id != null) mutateDelete(client, id);
            }
            default -> client.send("ERROR|Unknown command");
        }
    }

    private Integer parseId(String value, ClientHandler client) {
        try { return Integer.valueOf(value); }
        catch (NumberFormatException e) { client.send("ERROR|Invalid item ID"); return null; }
    }

    private void sendSnapshot(ClientHandler client) {
        int snapshotVersion;
        synchronized (client) {
            synchronized (stateLock) {
                snapshotVersion = version;
                client.send("SNAPSHOT|" + version + "|" + tasks.size());
                for (Task task : tasks) client.send(taskFrame(task));
            }
        }
        log("SYNC", "Sent snapshot v" + snapshotVersion + " to " + client.username);
    }

    private void mutateAdd(ClientHandler client, String text) {
        String event;
        synchronized (stateLock) {
            Task task = new Task(nextId++, false, client.username, text);
            tasks.add(task);
            version++;
            event = "EVENT|" + version + "|ADD|" + task.id + "|0|" + task.author + "|" + task.text;
            persistOrReport();
        }
        broadcast(event);
    }

    private void mutateToggle(ClientHandler client, int id) {
        String event;
        synchronized (stateLock) {
            Task task = find(id);
            if (task == null) { client.send("ERROR|Item #" + id + " no longer exists"); return; }
            task.completed = !task.completed;
            task.author = client.username;
            version++;
            event = "EVENT|" + version + "|TOGGLE|" + id + "|" + (task.completed ? "1" : "0") + "|" + task.author + "|" + task.text;
            persistOrReport();
        }
        broadcast(event);
    }

    private void mutateEdit(ClientHandler client, int id, String text) {
        String event;
        synchronized (stateLock) {
            Task task = find(id);
            if (task == null) { client.send("ERROR|Item #" + id + " no longer exists"); return; }
            task.text = text;
            task.author = client.username;
            version++;
            event = "EVENT|" + version + "|EDIT|" + id + "|" + (task.completed ? "1" : "0") + "|" + task.author + "|" + task.text;
            persistOrReport();
        }
        broadcast(event);
    }

    private void mutateDelete(ClientHandler client, int id) {
        String event;
        synchronized (stateLock) {
            Task task = find(id);
            if (task == null) { client.send("ERROR|Item #" + id + " no longer exists"); return; }
            tasks.remove(task);
            version++;
            event = "EVENT|" + version + "|DELETE|" + id + "|0|" + client.username + "|deleted";
            persistOrReport();
        }
        broadcast(event);
    }

    private void persistOrReport() {
        try { saveStateLocked(); }
        catch (IOException e) { log("STORE", "Save failed: " + e.getMessage()); }
    }

    private Task find(int id) {
        for (Task task : tasks) if (task.id == id) return task;
        return null;
    }

    private static String taskFrame(Task task) {
        return "ITEM|" + task.id + "|" + (task.completed ? "1" : "0") + "|" + task.author + "|" + task.text;
    }

    private void broadcast(String frame) {
        for (ClientHandler client : clients.keySet()) client.send(frame);
        log("EVENT", "Broadcasted " + frame);
    }

    private void shutdown() {
        if (!running) return;
        running = false;
        for (ClientHandler client : clients.keySet()) client.close();
        ServerSocket listener = serverSocket;
        if (listener != null) try { listener.close(); } catch (IOException ignored) { }
        log("SERVER", "Shutdown complete");
    }

    private static void log(String category, String message) {
        System.out.println("[" + category + "] [" + LocalDateTime.now().format(CLOCK) + "] " + message);
    }

    private final class ClientHandler implements Runnable {
        private final Socket socket;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile String username;
        private volatile boolean graceful;
        private BufferedReader reader;
        private BufferedWriter writer;

        ClientHandler(Socket socket) {
            this.socket = socket;
            this.username = "Guest-" + socket.getPort();
        }

        @Override public void run() {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                reader = in;
                writer = out;
                String line;
                while ((line = reader.readLine()) != null) {
                    handle(this, line);
                    if (graceful) break;
                }
                log("SOCKET", (graceful ? "Graceful QUIT" : "EOF") + " / Disconnected: " + username);
            } catch (IOException e) {
                if (running) log("SOCKET", "Disconnected: " + username + " (" + e.getMessage() + ")");
            } finally {
                close();
            }
        }

        synchronized void send(String frame) {
            if (closed.get() || writer == null) return;
            try { writer.write(frame); writer.newLine(); writer.flush(); }
            catch (IOException e) { close(); }
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            clients.remove(this);
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private static final class Task {
        private final int id;
        private boolean completed;
        private String author;
        private String text;
        Task(int id, boolean completed, String author, String text) {
            this.id = id;
            this.completed = completed;
            this.author = clean(author);
            this.text = clean(text);
        }
    }
}
