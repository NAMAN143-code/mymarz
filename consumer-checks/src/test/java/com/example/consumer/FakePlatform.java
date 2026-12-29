package com.example.consumer;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A minimal local WebSocket server, enough to stand in for the platform. */
class FakePlatform implements AutoCloseable {

    final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    /** How often a client has connected. */
    final AtomicInteger connections = new AtomicInteger();
    private final ServerSocket server;
    private volatile Socket client;

    FakePlatform() throws IOException {
        server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        Thread thread = new Thread(this::serve, "fake-platform");
        thread.setDaemon(true);
        thread.start();
    }

    String endpoint() {
        return "ws://127.0.0.1:" + server.getLocalPort() + "/agent";
    }

    /** Wait for a message that contains the given text, skipping others. */
    String await(String text) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            String message = received.poll(1, TimeUnit.SECONDS);
            if (message != null && message.contains(text)) return message;
        }
        throw new AssertionError("no message containing " + text);
    }

    void send(String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x81); // final text frame
        if (payload.length < 126) {
            frame.write(payload.length);
        } else {
            frame.write(126);
            frame.write(payload.length >> 8);
            frame.write(payload.length & 0xff);
        }
        frame.write(payload);
        OutputStream out = client.getOutputStream();
        out.write(frame.toByteArray());
        out.flush();
    }

    /** Break the connection without a closing handshake. */
    void drop() throws IOException {
        client.close();
    }

    private void serve() {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                handshake(in, socket.getOutputStream());
                client = socket;
                connections.incrementAndGet();
                while (true) readFrame(in);
            } catch (Exception connectionEnded) {
                // accept the next connection, unless closed
            }
        }
    }

    private static void handshake(DataInputStream in, OutputStream out) throws Exception {
        String key = null;
        for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
            if (line.toLowerCase().startsWith("sec-websocket-key:")) key = line.substring(line.indexOf(':') + 1).trim();
        }
        byte[] digest = MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + Base64.getEncoder().encodeToString(digest) + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String readLine(DataInputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int c = in.readUnsignedByte(); c != '\n'; c = in.readUnsignedByte()) {
            if (c != '\r') line.append((char) c);
        }
        return line.toString();
    }

    private void readFrame(DataInputStream in) throws IOException {
        int opcode = in.readUnsignedByte() & 0x0f;
        long length = in.readUnsignedByte() & 0x7f; // client frames are always masked
        if (length == 126) length = in.readUnsignedShort();
        else if (length == 127) length = in.readLong();
        byte[] mask = in.readNBytes(4);
        byte[] payload = in.readNBytes((int) length);
        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
        if (opcode == 1) received.add(new String(payload, StandardCharsets.UTF_8));
        if (opcode == 8) throw new IOException("closed by client");
    }

    @Override
    public void close() throws IOException {
        server.close();
        if (client != null) client.close();
    }
}
