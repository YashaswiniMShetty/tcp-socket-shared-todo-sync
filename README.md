# Real-Time Shared To-Do & Notes Sync Engine

A Computer Networks project that lets multiple users share a live to-do list and notes over persistent TCP connections. The server manages the shared, versioned task list; each Java Swing client can add, edit, toggle, and delete items and receives updates from other clients.

## Requirements

- Java 17 or later
- No external libraries

## Compile

Open a terminal in the project folder and run:

```bash
javac TodoSyncServer.java TodoSyncClientGUI.java
```

## Run

Start the server in one terminal:

```bash
java TodoSyncServer
```

The server listens on port `9090` by default and creates `tasks.db` in its working directory. To choose a port and database file, pass both as arguments:

```bash
java TodoSyncServer 9090 tasks.db
```

Start each client in a separate terminal:

```bash
java TodoSyncClientGUI 127.0.0.1 9090 Alice
java TodoSyncClientGUI 127.0.0.1 9090 Bob
```

The client arguments are `[host] [port] [username]`. With no arguments, the client opens a dialog with defaults `127.0.0.1`, `9090`, and `Alice`.

## Computer Networks Concepts Demonstrated

- **TCP sockets:** `TodoSyncServer` listens using a `ServerSocket`; each GUI client connects through a persistent `Socket`.
- **Socket reuse:** The server enables `SO_REUSEADDR` before binding.
- **Concurrent clients:** The server handles each connection on its own thread, allowing multiple clients to stay connected at once.
- **Full-duplex communication:** Clients can send commands while the server sends snapshots and broadcasts updates over the same TCP connection.
- **Newline framing:** UTF-8 text frames end with a newline, allowing each side to read one protocol message at a time from the TCP byte stream.
- **Versioned synchronization:** The server increments a version on every task mutation. Clients can request a snapshot with `SYNC`; mutations are broadcast as `EVENT` frames.
- **Persistence:** The server writes the version and task list to a local pipe-delimited `tasks.db` file after each mutation and reloads it at startup.
- **TCP half-close and EOF:** On quit, a client sends `QUIT`, calls `shutdownOutput()`, and closes the socket. The server also handles EOF and abrupt disconnects.

## Five-Step Demonstration

1. Compile the two Java files and start the server. Show the server's listening log.
2. Launch Alice's and Bob's clients in separate terminals and point both at `127.0.0.1:9090`.
3. Add a task in Alice's window. Show the task appear in Bob's window and the `EVENT` frame in each client's socket log.
4. Toggle, edit, and delete tasks from either window. Show the version increase and updates arrive in the other window.
5. Stop and restart the server, then reconnect the clients. Show the tasks and version restored from `tasks.db`; quit a client and show its disconnect in the server log.

## Files

- `TodoSyncServer.java` — TCP server, shared state, broadcasts, and disk persistence.
- `TodoSyncClientGUI.java` — Swing GUI client and live socket frame log.
- `tasks.db` — Runtime data file created by the server; it contains the saved task list and version.
