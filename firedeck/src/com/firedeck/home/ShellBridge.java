package com.firedeck.home;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public class ShellBridge {
    public static final int PORT = 8766;

    public static void main(String[] args) throws Exception {
        ServerSocket ss = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"));
        ss.setReuseAddress(true);
        System.out.println("FireDeck ShellBridge listening on 127.0.0.1:" + PORT);
        while (true) {
            final Socket client = ss.accept();
            new Thread(() -> handle(client)).start();
        }
    }

    private static void handle(Socket s) {
        try {
            s.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            String line = in.readLine();
            if (line == null || line.isEmpty()) return;

            if ("PING".equals(line)) {
                byte[] b = "PONG".getBytes(StandardCharsets.UTF_8);
                out.writeInt(b.length);
                out.write(b);
                out.flush();
                return;
            }

            if (line.startsWith("KEY ")) {
                String code = line.substring(4).trim();
                int kc = Integer.parseInt(code);
                runCmd(new String[]{"input", "keyevent", String.valueOf(kc)});
                byte[] b = "OK".getBytes(StandardCharsets.UTF_8);
                out.writeInt(b.length);
                out.write(b);
                out.flush();
                return;
            }

            if (line.startsWith("TEXT ")) {
                String txt = line.substring(5);
                runCmd(new String[]{"input", "text", txt});
                byte[] b = "OK".getBytes(StandardCharsets.UTF_8);
                out.writeInt(b.length);
                out.write(b);
                out.flush();
                return;
            }

            if ("SCREENCAP".equals(line)) {
                byte[] png = runCmdBytes(new String[]{"screencap", "-p"});
                out.writeInt(png.length);
                out.write(png);
                out.flush();
                return;
            }

            byte[] err = "ERR".getBytes(StandardCharsets.UTF_8);
            out.writeInt(err.length);
            out.write(err);
            out.flush();
        } catch (Exception ignored) {
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static void runCmd(String[] cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        InputStream is = p.getInputStream();
        byte[] buf = new byte[1024];
        while (is.read(buf) != -1) {}
        p.waitFor();
    }

    private static byte[] runCmdBytes(String[] cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).start();
        InputStream is = p.getInputStream();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int r;
        while ((r = is.read(buf)) != -1) baos.write(buf, 0, r);
        p.waitFor();
        return baos.toByteArray();
    }
}
