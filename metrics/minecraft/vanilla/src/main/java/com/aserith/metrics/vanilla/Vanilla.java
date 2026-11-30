package com.aserith.metrics.vanilla;

import com.aserith.metrics.Collector;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.regex.*;

public final class Vanilla {
    // Modern Java status protocol, available from 1.7.
    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("Usage: java -jar vanilla.jar <server-root> <status-port>");
            System.exit(2);
        }
        int port = Integer.parseInt(args[1]);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid status port");
        Collector collector = Collector.start(Paths.get(args[0]), "vanilla-sidecar", "unknown", sample -> {
            if (!sample.accepts("minecraft.players.online") && !sample.accepts("minecraft.players.capacity")) return;
            try {
                String response = status(port);
                Matcher players = Pattern.compile("\"players\"\\s*:\\s*\\{([^{}\\[\\]]*)").matcher(response);
                if (players.find()) {
                    String section = players.group(1);
                    sample.add("minecraft.players.online", () -> count(section, "online"));
                    sample.add("minecraft.players.capacity", () -> count(section, "max"));
                }
            } catch (IOException unavailable) {
                // The local collector can still report machine readings.
            }
        }, System.err::println);
        if (collector == null) return;
        Runtime.getRuntime().addShutdownHook(new Thread(collector::close));
        new CountDownLatch(1).await();
    }

    private static Number count(String section, String field) {
        Matcher count = Pattern.compile("\"" + field + "\"\\s*:\\s*([0-9]+)").matcher(section);
        return count.find() ? Integer.parseInt(count.group(1)) : null;
    }

    private static String status(int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            socket.setSoTimeout(1000);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream handshake = new DataOutputStream(bytes);
            writeVar(handshake, 0);
            writeVar(handshake, -1);
            writeVar(handshake, 9);
            handshake.writeBytes("localhost");
            handshake.writeShort(port);
            writeVar(handshake, 1);
            writeVar(output, bytes.size());
            bytes.writeTo(output);
            output.writeByte(1);
            output.writeByte(0);
            output.flush();
            DataInputStream input = new DataInputStream(socket.getInputStream());
            int packetSize = readVar(input);
            if (packetSize < 2 || packetSize > 262144) throw new IOException("Invalid status packet");
            byte[] packet = new byte[packetSize];
            input.readFully(packet);
            DataInputStream body = new DataInputStream(new ByteArrayInputStream(packet));
            if (readVar(body) != 0) throw new IOException("Invalid status packet id");
            int size = readVar(body);
            if (size < 0 || size != body.available()) throw new IOException("Invalid status text length");
            byte[] json = new byte[size];
            body.readFully(json);
            return new String(json, StandardCharsets.UTF_8);
        }
    }

    private static void writeVar(DataOutputStream out, int n) throws IOException {
        while ((n & ~127) != 0) { out.writeByte((n & 127) | 128); n >>>= 7; }
        out.writeByte(n);
    }

    private static int readVar(DataInputStream in) throws IOException {
        int result = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int value = in.readUnsignedByte();
            result |= (value & 127) << shift;
            if ((value & 128) == 0) return result;
        }
        throw new IOException("Invalid status VarInt");
    }
}
