package com.botwrecompandroid;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Direct Wi-Fi / LAN cross-save sync between AYN Thor and Galaxy S23 Ultra (or another Android device). */
final class LanSaveSync {
    private static final String TAG = "LanSaveSync";
    static final int DISCOVERY_PORT = 18882;
    static final int TRANSFER_PORT = 18883;
    private static final int MAX_SAVE_ZIP = 64 * 1024 * 1024;
    private static final Pattern SLOT_SAV = Pattern.compile("(?:^|.*/)[0-7]/game_data\\.sav$");

    private static final class Peer {
        String id, name, ip;
        int port, version, slots;
        long mtime, lastSeenMs;
        String hash;
        boolean pinRequired;
    }

    private final BOTWRecompAndroidActivity activity;
    private final SharedPreferences prefs;
    private final String deviceId;
    private final ConcurrentHashMap<String, Peer> peers = new ConcurrentHashMap<>();

    private volatile boolean enabled;
    private volatile boolean requirePin;
    private volatile String pin;
    private volatile boolean busy;
    private volatile String status = "";
    private volatile String lastPeerHost;

    private volatile ServerSocket tcpServer;
    private volatile DatagramSocket udpSocket;
    private WifiManager.MulticastLock multicastLock;
    private Thread tcpThread, udpRecvThread, udpSendThread;

    LanSaveSync(BOTWRecompAndroidActivity activity) {
        this.activity = activity;
        this.prefs = activity.getSharedPreferences("lan_save_sync", Context.MODE_PRIVATE);
        String id = prefs.getString("device_id", null);
        if (id == null || id.isEmpty()) {
            id = UUID.randomUUID().toString();
            prefs.edit().putString("device_id", id).apply();
        }
        this.deviceId = id;
        String p = prefs.getString("pin", null);
        if (p == null || p.length() != 4) {
            p = String.format(Locale.ROOT, "%04d", new Random().nextInt(10000));
            prefs.edit().putString("pin", p).apply();
        }
        this.pin = p;
        this.requirePin = prefs.getBoolean("require_pin", true);
        this.enabled = prefs.getBoolean("enabled", false);
        this.lastPeerHost = prefs.getString("last_peer", "");
    }

    void resume() {
        if (enabled) start();
    }

    void pause() {
        stop();
    }

    synchronized void setEnabled(boolean on) {
        enabled = on;
        prefs.edit().putBoolean("enabled", on).apply();
        if (on) {
            start();
            status = "Listening on Wi-Fi (" + localIpAddress() + ":" + TRANSFER_PORT + ")";
        } else {
            stop();
            status = "Wi-Fi save sync off";
        }
    }

    synchronized void setPin(String newPin, boolean require) {
        if (newPin != null) {
            String digits = newPin.replaceAll("[^0-9]", "");
            if (digits.length() >= 4) pin = digits.substring(0, 4);
        }
        requirePin = require;
        prefs.edit().putString("pin", pin).putBoolean("require_pin", requirePin).apply();
    }

    private synchronized void start() {
        if (tcpServer != null) return;
        try {
            WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("botw-lan-save-sync");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "multicast lock: " + t);
        }
        try {
            ServerSocket srv = new ServerSocket();
            srv.setReuseAddress(true);
            srv.bind(new InetSocketAddress(TRANSFER_PORT));
            tcpServer = srv;
            tcpThread = new Thread(() -> serveTcp(srv), "lan-save-tcp");
            tcpThread.setDaemon(true);
            tcpThread.start();
        } catch (IOException e) {
            Log.e(TAG, "tcp bind: " + e);
            status = "Port " + TRANSFER_PORT + " busy: " + e.getMessage();
            return;
        }
        try {
            DatagramSocket ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            ds.setBroadcast(true);
            ds.bind(new InetSocketAddress(DISCOVERY_PORT));
            udpSocket = ds;
            udpRecvThread = new Thread(() -> listenUdp(ds), "lan-save-udp-in");
            udpRecvThread.setDaemon(true);
            udpRecvThread.start();
            udpSendThread = new Thread(() -> beaconUdp(ds), "lan-save-udp-out");
            udpSendThread.setDaemon(true);
            udpSendThread.start();
        } catch (IOException e) {
            Log.w(TAG, "udp discovery: " + e);
        }
    }

    private synchronized void stop() {
        ServerSocket srv = tcpServer;
        tcpServer = null;
        if (srv != null) try { srv.close(); } catch (IOException ignored) { }
        DatagramSocket ds = udpSocket;
        udpSocket = null;
        if (ds != null) ds.close();
        if (multicastLock != null) {
            try { if (multicastLock.isHeld()) multicastLock.release(); } catch (Throwable ignored) { }
            multicastLock = null;
        }
        peers.clear();
    }

    private static final class SaveSummary {
        int version = 190;
        int slots;
        long mtime;
        String hash = "";
    }

    private SaveSummary summarizeLocalSaves() {
        SaveSummary s = new SaveSummary();
        try {
            String dirPath = BOTWRecompAndroidActivity.querySaveDir();
            s.version = parseVersion(dirPath);
            File dir = dirPath.isEmpty() ? null : new File(dirPath);
            if (dir == null || !dir.isDirectory()) return s;
            ArrayList<File> files = new ArrayList<>();
            collectFiles(dir, files);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            String root = dir.getCanonicalPath() + File.separator;
            for (File f : files) {
                String rel = f.getCanonicalPath().substring(root.length()).replace('\\', '/');
                if (rel.endsWith("/game_data.sav")) s.slots++;
                if (f.lastModified() > s.mtime) s.mtime = f.lastModified();
                md.update(rel.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                try (InputStream in = new FileInputStream(f)) {
                    for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
                }
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8 && i < digest.length; i++) hex.append(String.format(Locale.ROOT, "%02x", digest[i] & 255));
            s.hash = hex.toString();
        } catch (Exception e) {
            Log.w(TAG, "summarize saves: " + e);
        }
        return s;
    }

    private static int parseVersion(String dir) {
        if (dir == null) return 190;
        if (dir.contains("/v160/")) return 160;
        if (dir.contains("/v182/")) return 182;
        if (dir.contains("/v190/")) return 190;
        return 100;
    }

    private static void collectFiles(File dir, ArrayList<File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids);
        for (File k : kids) {
            if (k.isDirectory()) collectFiles(k, out);
            else if (k.isFile()) out.add(k);
        }
    }

    private JSONObject infoJson() {
        SaveSummary s = summarizeLocalSaves();
        JSONObject o = new JSONObject();
        try {
            o.put("proto", 1);
            o.put("id", deviceId);
            o.put("name", Build.MODEL);
            o.put("port", TRANSFER_PORT);
            o.put("ver", s.version);
            o.put("slots", s.slots);
            o.put("mtime", s.mtime);
            o.put("hash", s.hash);
            o.put("pin", requirePin);
        } catch (Exception ignored) { }
        return o;
    }

    private void beaconUdp(DatagramSocket ds) {
        while (!ds.isClosed() && udpSocket == ds) {
            try {
                byte[] payload = infoJson().toString().getBytes(StandardCharsets.UTF_8);
                InetAddress bcast = InetAddress.getByName("255.255.255.255");
                ds.send(new DatagramPacket(payload, payload.length, bcast, DISCOVERY_PORT));
                prunePeers();
            } catch (Exception ignored) { }
            try { Thread.sleep(2000); } catch (InterruptedException e) { break; }
        }
    }

    private void listenUdp(DatagramSocket ds) {
        byte[] buf = new byte[2048];
        while (!ds.isClosed() && udpSocket == ds) {
            try {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                ds.receive(pkt);
                String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                JSONObject o = new JSONObject(msg);
                if (o.optInt("proto", 0) != 1) continue;
                String id = o.optString("id", "");
                if (id.isEmpty() || id.equals(deviceId)) continue;
                Peer p = new Peer();
                p.id = id;
                p.name = o.optString("name", "Android");
                p.ip = pkt.getAddress().getHostAddress();
                p.port = o.optInt("port", TRANSFER_PORT);
                p.version = o.optInt("ver", 190);
                p.slots = o.optInt("slots", 0);
                p.mtime = o.optLong("mtime", 0);
                p.hash = o.optString("hash", "");
                p.pinRequired = o.optBoolean("pin", true);
                p.lastSeenMs = System.currentTimeMillis();
                peers.put(id, p);
            } catch (Exception ignored) { }
        }
    }

    private void prunePeers() {
        long cutoff = System.currentTimeMillis() - 10000L;
        Iterator<Map.Entry<String, Peer>> it = peers.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().lastSeenMs < cutoff) it.remove();
        }
    }

    private void serveTcp(ServerSocket srv) {
        while (!srv.isClosed() && tcpServer == srv) {
            try (Socket s = srv.accept()) {
                s.setSoTimeout(15000);
                handleTcp(s);
            } catch (Exception ignored) { }
        }
    }

    private void handleTcp(Socket s) throws IOException {
        BufferedInputStream in = new BufferedInputStream(s.getInputStream());
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        int tail = 0;
        boolean done = false;
        for (int i = 0; i < 8192; i++) {
            int b = in.read();
            if (b < 0) break;
            hdr.write(b);
            tail = (tail << 8) | b;
            if (tail == 0x0d0a0d0a) { done = true; break; }
        }
        if (!done) { writeHttp(s, 400, "text/plain", "Bad request".getBytes(StandardCharsets.UTF_8)); return; }
        String headText = hdr.toString(StandardCharsets.US_ASCII.name());
        String[] lines = headText.split("\r\n");
        String[] req = lines[0].split(" ");
        if (req.length < 2) { writeHttp(s, 400, "text/plain", new byte[0]); return; }
        String method = req[0], path = req[1], reqPin = "";
        long contentLen = 0;
        for (int i = 1; i < lines.length; i++) {
            int col = lines[i].indexOf(':');
            if (col <= 0) continue;
            String k = lines[i].substring(0, col).trim().toLowerCase(Locale.ROOT);
            String v = lines[i].substring(col + 1).trim();
            if ("content-length".equals(k)) contentLen = Long.parseLong(v);
            else if ("x-sync-pin".equals(k)) reqPin = v;
        }
        if ("GET".equals(method) && "/info".equals(path)) {
            writeHttp(s, 200, "application/json", infoJson().toString().getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (requirePin && !pin.equals(reqPin)) {
            writeHttp(s, 403, "text/plain", "Invalid sync PIN".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if ("GET".equals(method) && "/pull".equals(path)) {
            File zip = File.createTempFile("lan-save-out-", ".zip", activity.getCacheDir());
            try {
                if (!buildSaveZip(zip)) {
                    writeHttp(s, 404, "text/plain", "No saves on device".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                byte[] body = readBytes(zip);
                writeHttp(s, 200, "application/zip", body);
                status = "Sent saves to " + s.getInetAddress().getHostAddress();
            } finally {
                zip.delete();
            }
            return;
        }
        if ("POST".equals(method) && "/push".equals(path)) {
            if (contentLen <= 0 || contentLen > MAX_SAVE_ZIP) {
                writeHttp(s, 413, "text/plain", "Invalid save archive size".getBytes(StandardCharsets.UTF_8));
                return;
            }
            File zip = File.createTempFile("lan-save-in-", ".zip", activity.getCacheDir());
            try {
                try (OutputStream out = new FileOutputStream(zip)) {
                    byte[] buf = new byte[1 << 15];
                    long left = contentLen;
                    while (left > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n <= 0) throw new IOException("Truncated upload");
                        out.write(buf, 0, n);
                        left -= n;
                    }
                }
                String err = unpackAndInstallZip(zip);
                if (err != null) {
                    writeHttp(s, 400, "text/plain", err.getBytes(StandardCharsets.UTF_8));
                } else {
                    status = "Received saves from " + s.getInetAddress().getHostAddress();
                    writeHttp(s, 200, "text/plain", "OK".getBytes(StandardCharsets.UTF_8));
                }
            } finally {
                zip.delete();
            }
            return;
        }
        writeHttp(s, 404, "text/plain", new byte[0]);
    }

    private static void writeHttp(Socket s, int code, String type, byte[] body) throws IOException {
        String reason = code == 200 ? "OK" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : "Error";
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n" +
                "Content-Type: " + type + "\r\n" +
                "Content-Length: " + body.length + "\r\n" +
                "Connection: close\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private boolean buildSaveZip(File dst) throws IOException {
        String path = BOTWRecompAndroidActivity.querySaveDir();
        if (path.isEmpty()) return false;
        File src = new File(path);
        if (!src.isDirectory()) return false;
        String[] kids = src.list();
        if (kids == null || kids.length == 0) return false;
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(dst))) {
            zipTree(z, src, "");
            z.finish();
        }
        return true;
    }

    private static void zipTree(ZipOutputStream z, File dir, String prefix) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids);
        for (File k : kids) {
            if (!k.canRead()) continue;
            String name = prefix + k.getName();
            if (k.isDirectory()) {
                z.putNextEntry(new ZipEntry(name + "/"));
                z.closeEntry();
                zipTree(z, k, name + "/");
            } else if (k.isFile()) {
                z.putNextEntry(new ZipEntry(name));
                try (InputStream in = new FileInputStream(k)) {
                    byte[] buf = new byte[1 << 15];
                    for (int r; (r = in.read(buf)) > 0; ) z.write(buf, 0, r);
                }
                z.closeEntry();
            }
        }
    }

    private String unpackAndInstallZip(File zip) {
        try {
            String prefix = null;
            try (ZipInputStream z = new ZipInputStream(new FileInputStream(zip))) {
                for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                    String n = e.getName().replace('\\', '/');
                    if (!SLOT_SAV.matcher(n).matches()) continue;
                    String p = n.substring(0, n.length() - "0/game_data.sav".length());
                    if (prefix == null || p.length() < prefix.length()) prefix = p;
                }
            }
            if (prefix == null) return "No BOTW save slots found in archive";
            File tmp = activity.prepareSyncImportDir();
            String root = tmp.getCanonicalPath() + File.separator;
            try (ZipInputStream z = new ZipInputStream(new FileInputStream(zip))) {
                for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                    String n = e.getName().replace('\\', '/');
                    if (!n.startsWith(prefix) || n.length() == prefix.length()) continue;
                    File f = new File(tmp, n.substring(prefix.length()));
                    if (!f.getCanonicalPath().startsWith(root)) return "Unsafe path in archive";
                    if (e.isDirectory()) { f.mkdirs(); continue; }
                    f.getParentFile().mkdirs();
                    try (OutputStream o = new FileOutputStream(f)) {
                        byte[] buf = new byte[1 << 15];
                        for (int r; (r = z.read(buf)) > 0; ) o.write(buf, 0, r);
                    }
                }
            }
            activity.installSaveFromSync(tmp);
            return null;
        } catch (Exception e) {
            return e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    void pullFrom(String hostPort, String remotePin) {
        if (busy) return;
        String target = normalizeHostPort(hostPort);
        if (target.isEmpty()) { status = "Enter peer IP or pick a nearby device"; return; }
        busy = true;
        status = "Pulling saves from " + target + "...";
        new Thread(() -> {
            File zip = null;
            try {
                String[] hp = splitHostPort(target);
                zip = File.createTempFile("lan-pull-", ".zip", activity.getCacheDir());
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])), 5000);
                    s.setSoTimeout(20000);
                    String req = "GET /pull HTTP/1.1\r\nHost: " + hp[0] + "\r\n" +
                            "X-Sync-Pin: " + (remotePin != null ? remotePin.trim() : "") + "\r\n" +
                            "Connection: close\r\n\r\n";
                    s.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                    BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                    int code = readHttpHeaders(in);
                    if (code != 200) {
                        String msg = new String(readAll(in), StandardCharsets.UTF_8).trim();
                        throw new IOException(msg.isEmpty() ? ("HTTP " + code) : msg);
                    }
                    try (OutputStream out = new FileOutputStream(zip)) {
                        byte[] buf = new byte[1 << 15];
                        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    }
                }
                String err = unpackAndInstallZip(zip);
                if (err != null) throw new IOException(err);
                saveLastPeer(target);
                status = "Pulled saves from " + target + " (previous saves kept as backup)";
            } catch (Exception e) {
                status = "Pull failed: " + (e.getMessage() != null ? e.getMessage() : e.toString());
            } finally {
                if (zip != null) zip.delete();
                busy = false;
            }
        }, "lan-pull").start();
    }

    void pushTo(String hostPort, String remotePin) {
        if (busy) return;
        String target = normalizeHostPort(hostPort);
        if (target.isEmpty()) { status = "Enter peer IP or pick a nearby device"; return; }
        busy = true;
        status = "Sending saves to " + target + "...";
        new Thread(() -> {
            File zip = null;
            try {
                zip = File.createTempFile("lan-push-", ".zip", activity.getCacheDir());
                if (!buildSaveZip(zip)) throw new IOException("No local saves to send");
                byte[] body = readBytes(zip);
                String[] hp = splitHostPort(target);
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])), 5000);
                    s.setSoTimeout(20000);
                    String req = "POST /push HTTP/1.1\r\nHost: " + hp[0] + "\r\n" +
                            "X-Sync-Pin: " + (remotePin != null ? remotePin.trim() : "") + "\r\n" +
                            "Content-Type: application/zip\r\n" +
                            "Content-Length: " + body.length + "\r\n" +
                            "Connection: close\r\n\r\n";
                    OutputStream out = s.getOutputStream();
                    out.write(req.getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.flush();
                    BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                    int code = readHttpHeaders(in);
                    String resp = new String(readAll(in), StandardCharsets.UTF_8).trim();
                    if (code != 200) throw new IOException(resp.isEmpty() ? ("HTTP " + code) : resp);
                }
                saveLastPeer(target);
                status = "Pushed saves to " + target;
            } catch (Exception e) {
                status = "Push failed: " + (e.getMessage() != null ? e.getMessage() : e.toString());
            } finally {
                if (zip != null) zip.delete();
                busy = false;
            }
        }, "lan-push").start();
    }

    private void saveLastPeer(String target) {
        lastPeerHost = target;
        prefs.edit().putString("last_peer", target).apply();
    }

    private static String normalizeHostPort(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.isEmpty()) return "";
        return s.contains(":") ? s : (s + ":" + TRANSFER_PORT);
    }

    private static String[] splitHostPort(String hp) {
        int idx = hp.lastIndexOf(':');
        if (idx <= 0) return new String[]{hp, String.valueOf(TRANSFER_PORT)};
        return new String[]{hp.substring(0, idx), hp.substring(idx + 1)};
    }

    private static int readHttpHeaders(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        int tail = 0;
        for (int i = 0; i < 8192; i++) {
            int b = in.read();
            if (b < 0) break;
            hdr.write(b);
            tail = (tail << 8) | b;
            if (tail == 0x0d0a0d0a) break;
        }
        String[] first = hdr.toString(StandardCharsets.US_ASCII.name()).split("\r\n", 2)[0].split(" ");
        return first.length >= 2 ? Integer.parseInt(first[1]) : 0;
    }

    private static byte[] readBytes(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
        return o.toByteArray();
    }

    String stateJson() {
        prunePeers();
        SaveSummary local = summarizeLocalSaves();
        JSONObject root = new JSONObject();
        try {
            root.put("enabled", enabled);
            root.put("localIp", localIpAddress());
            root.put("port", TRANSFER_PORT);
            root.put("pin", pin);
            root.put("requirePin", requirePin);
            root.put("busy", busy);
            root.put("status", status);
            root.put("lastPeer", lastPeerHost != null ? lastPeerHost : "");
            root.put("localSlots", local.slots);
            root.put("localMtime", local.mtime);
            root.put("localHash", local.hash);
            JSONArray arr = new JSONArray();
            for (Peer p : peers.values()) {
                JSONObject jp = new JSONObject();
                jp.put("id", p.id);
                jp.put("name", p.name);
                jp.put("ip", p.ip);
                jp.put("port", p.port);
                jp.put("ver", p.version);
                jp.put("slots", p.slots);
                jp.put("mtime", p.mtime);
                jp.put("hash", p.hash);
                jp.put("pinRequired", p.pinRequired);
                jp.put("sameHash", !local.hash.isEmpty() && local.hash.equals(p.hash));
                arr.put(jp);
            }
            root.put("peers", arr);
        } catch (Exception ignored) { }
        return root.toString();
    }

    private static String localIpAddress() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return "127.0.0.1";
    }
}
