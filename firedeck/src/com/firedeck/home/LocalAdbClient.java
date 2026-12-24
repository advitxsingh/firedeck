package com.firedeck.home;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;

public class LocalAdbClient {
    private static final String TAG = "FireDeckADB";

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int VERSION = 0x01000000;
    private static final int MAXDATA = 256 * 1024;

    private static final byte[] SHA1_DIGEST_INFO_PREFIX = new byte[] {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };

    private final Context context;
    private KeyPair keyPair;
    private volatile String lastStatus = "idle";
    private volatile String lastStage = "init";
    private final Object lock = new Object();

    public LocalAdbClient(Context context) {
        this.context = context.getApplicationContext();
    }

    public String getLastStatus() {
        return lastStatus;
    }

    public String getLastStage() {
        return lastStage;
    }

    public synchronized void ensureKeyPair() throws Exception {
        if (keyPair != null) return;
        File dir = context.getFilesDir();
        File privFile = new File(dir, "adb_priv.der");
        File pubFile = new File(dir, "adb_pub.der");
        if (privFile.exists() && pubFile.exists()) {
            byte[] privBytes = readAll(privFile);
            byte[] pubBytes = readAll(pubFile);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            keyPair = new KeyPair(
                    kf.generatePublic(new X509EncodedKeySpec(pubBytes)),
                    kf.generatePrivate(new PKCS8EncodedKeySpec(privBytes))
            );
            return;
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        keyPair = kpg.generateKeyPair();
        writeAll(privFile, keyPair.getPrivate().getEncoded());
        writeAll(pubFile, keyPair.getPublic().getEncoded());
    }

    public byte[] execShellBytes(String command, int timeoutMs) throws Exception {
        synchronized (lock) {
            ensureKeyPair();
            Socket socket = new Socket();
            try {
                lastStage = "connect";
                String targetHost = RemoteService.getLocalIpAddress(context);
                if (targetHost == null || targetHost.isEmpty()) targetHost = "127.0.0.1";
                try {
                    socket.connect(new InetSocketAddress(targetHost, 5555), 3000);
                    lastStage = "connected_lan_" + targetHost;
                } catch (Exception first) {
                    socket.close();
                    socket = new Socket();
                    socket.connect(new InetSocketAddress("127.0.0.1", 5555), 3000);
                    lastStage = "connected_loopback";
                }
                socket.setSoTimeout(timeoutMs);
                socket.setTcpNoDelay(true);
                DataInputStream in = new DataInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();

                lastStage = "send_cnxn";
                lastStatus = "sending_cnxn";
                sendPacket(out, A_CNXN, VERSION, MAXDATA, "host::features=stat_v2,cmd\0".getBytes(StandardCharsets.US_ASCII));

                boolean sentSignature = false;
                boolean connected = false;
                while (!connected) {
                    lastStage = "read_auth";
                    Packet p = readPacket(in);
                    lastStage = "got_pkt_0x" + Integer.toHexString(p.command) + "_arg0=" + p.arg0 + "_len=" + p.payload.length;
                    Log.i(TAG, lastStage);
                    if (p.command == A_CNXN) {
                        connected = true;
                        lastStatus = "connected";
                    } else if (p.command == A_AUTH && p.arg0 == AUTH_TOKEN) {
                        if (!sentSignature) {
                            lastStage = "send_sig";
                            lastStatus = "sending_sig";
                            byte[] sig = signToken(keyPair.getPrivate(), p.payload);
                            sendPacket(out, A_AUTH, AUTH_SIGNATURE, 0, sig);
                            sentSignature = true;
                        } else {
                            lastStage = "send_pubkey";
                            byte[] pub = encodeAdbPublicKey((RSAPublicKey) keyPair.getPublic());
                            lastStatus = "awaiting_auth";
                            sendPacket(out, A_AUTH, AUTH_RSAPUBLICKEY, 0, pub);
                        }
                    } else {
                        throw new IOException("Unexpected ADB packet: 0x" + Integer.toHexString(p.command));
                    }
                }

                lastStage = "send_open";
                int localId = 1;
                byte[] openPayload = ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8);
                sendPacket(out, A_OPEN, localId, 0, openPayload);

                ByteArrayOutputStream result = new ByteArrayOutputStream();
                int remoteId = 0;
                while (true) {
                    Packet p = readPacket(in);
                    if (p.command == A_OKAY) {
                        if (remoteId == 0) remoteId = p.arg0;
                    } else if (p.command == A_WRTE) {
                        if (remoteId == 0) remoteId = p.arg0;
                        if (p.payload.length > 0) {
                            result.write(p.payload);
                        }
                        sendPacket(out, A_OKAY, localId, remoteId, new byte[0]);
                    } else if (p.command == A_CLSE) {
                        if (remoteId != 0) {
                            sendPacket(out, A_CLSE, localId, remoteId, new byte[0]);
                        }
                        break;
                    }
                }
                return result.toByteArray();
            } catch (Exception e) {
                if (!"awaiting_auth".equals(lastStatus)) {
                    lastStatus = "error@" + lastStage + ": " + e.getMessage();
                }
                Log.w(TAG, "ADB exec failed @" + lastStage + ": " + e.getMessage(), e);
                throw e;
            } finally {
                try { socket.close(); } catch (Exception ignored) {}
            }
        }
    }

    public String execShell(String command, int timeoutMs) throws Exception {
        return new String(execShellBytes(command, timeoutMs), StandardCharsets.UTF_8);
    }

    public boolean probeConnection() {
        try {
            String out = execShell("echo ok", 4500);
            return out != null && out.contains("ok");
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] signToken(PrivateKey privateKey, byte[] token) throws Exception {
        // Build PKCS#1 v1.5 padded block for 2048-bit (256-byte) RSA key
        int keyBytes = 256;
        byte[] digestInfo = new byte[SHA1_DIGEST_INFO_PREFIX.length + token.length];
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.length);
        System.arraycopy(token, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.length, token.length);

        byte[] padded = new byte[keyBytes];
        padded[0] = 0x00;
        padded[1] = 0x01;
        int padLen = keyBytes - 3 - digestInfo.length;
        for (int i = 0; i < padLen; i++) {
            padded[2 + i] = (byte) 0xff;
        }
        padded[2 + padLen] = 0x00;
        System.arraycopy(digestInfo, 0, padded, 3 + padLen, digestInfo.length);

        Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, privateKey);
        return cipher.doFinal(padded);
    }

    private static byte[] encodeAdbPublicKey(RSAPublicKey pubKey) {
        // Android RSAPublicKey binary format (524 bytes for 2048-bit key)
        final int RSANUMBYTES = 256;
        final int RSANUMWORDS = RSANUMBYTES / 4; // 64
        BigInteger n = pubKey.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32));
        BigInteger r = BigInteger.ONE.shiftLeft(RSANUMBYTES * 8);
        BigInteger rr = r.multiply(r).mod(n);

        ByteBuffer buf = ByteBuffer.allocate(4 + 4 + RSANUMBYTES + RSANUMBYTES + 4);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(RSANUMWORDS);
        buf.putInt(n0inv.intValue());
        writeBigIntLE(buf, n, RSANUMBYTES);
        writeBigIntLE(buf, rr, RSANUMBYTES);
        buf.putInt(pubKey.getPublicExponent().intValue());

        String b64 = Base64.encodeToString(buf.array(), Base64.NO_WRAP);
        return (b64 + " firedeck@firetv\0").getBytes(StandardCharsets.US_ASCII);
    }

    private static void writeBigIntLE(ByteBuffer buf, BigInteger val, int length) {
        byte[] be = val.toByteArray();
        byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
            int srcIdx = be.length - 1 - i;
            if (srcIdx >= 0) {
                out[i] = be[srcIdx];
            }
        }
        buf.put(out);
    }

    private static void sendPacket(OutputStream out, int cmd, int arg0, int arg1, byte[] payload) throws IOException {
        int checksum = 0;
        for (byte b : payload) checksum += (b & 0xff);
        ByteBuffer pkt = ByteBuffer.allocate(24 + payload.length);
        pkt.order(ByteOrder.LITTLE_ENDIAN);
        pkt.putInt(cmd);
        pkt.putInt(arg0);
        pkt.putInt(arg1);
        pkt.putInt(payload.length);
        pkt.putInt(checksum);
        pkt.putInt(cmd ^ 0xffffffff);
        if (payload.length > 0) pkt.put(payload);
        out.write(pkt.array());
        out.flush();
    }

    private static Packet readPacket(DataInputStream in) throws IOException {
        byte[] hdr = new byte[24];
        in.readFully(hdr);
        ByteBuffer bb = ByteBuffer.wrap(hdr);
        bb.order(ByteOrder.LITTLE_ENDIAN);
        int cmd = bb.getInt();
        int arg0 = bb.getInt();
        int arg1 = bb.getInt();
        int len = bb.getInt();
        bb.getInt(); // checksum
        bb.getInt(); // magic
        byte[] payload = new byte[len];
        if (len > 0) {
            in.readFully(payload);
        }
        return new Packet(cmd, arg0, arg1, payload);
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] b = new byte[(int) f.length()];
        try (FileInputStream fis = new FileInputStream(f)) {
            int off = 0;
            while (off < b.length) {
                int r = fis.read(b, off, b.length - off);
                if (r < 0) break;
                off += r;
            }
        }
        return b;
    }

    private static void writeAll(File f, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }

    private static class Packet {
        final int command;
        final int arg0;
        final int arg1;
        final byte[] payload;
        Packet(int command, int arg0, int arg1, byte[] payload) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload;
        }
    }
}
