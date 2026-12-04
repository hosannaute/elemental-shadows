package com.hosannaute.elementalshadows;

import android.app.Activity;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.webkit.JavascriptInterface;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Hardened 100% offline Android LAN & Wi-Fi Hotspot 2-Player Duet transport (v3.12.0).
 * - Universal Android 6-16 IP, subnet broadcast, ConnectivityManager/DhcpInfo SoftAP gateway & NSD discovery
 * - Cellular + offline Hotspot Network.bindSocket routing with seamless fallback
 * - Dual-channel transport: authenticated ESU2 UDP fast-path (60Hz state + zero-HOL inputs/pings) paired with TCP_NODELAY reliable control stream
 * - Zero-latency WebMessagePort native->JS push (0ms coalescing delay, zero V8 script re-parse) with evaluateJavascript fallback
 * - Proactive WIFI_MODE_FULL_LOW_LATENCY + DSCP EF (AC_VO voice WMM queue) QoS prioritization
 * - Bounded UTF-8 frame reader, strict LAN IPv4/port allowlists, HMAC-SHA256 PIN challenge-response & knock approval
 */
public class WifiDuelManager {
    public static final int DISCOVERY_PORT = 42870;
    public static final int BASE_TCP_PORT = 42871;
    public static final int MAX_TCP_PORT = BASE_TCP_PORT + 19;
    public static final int MAX_LINE_BYTES = 16384;

    private static final String BEACON_PREFIX = "ES_DUEL|v2|";
    private static final String PROBE_TOKEN = "ES_PROBE|v2";
    private static final String NSD_SERVICE_TYPE = "_esduel._tcp.";
    private static final byte[] BEACON_HMAC_KEY =
            "ElementalShadows_DojoBeacon_v3.2_HMAC".getBytes(StandardCharsets.UTF_8);

    private static final byte[] UDP_MAGIC = new byte[]{'E', 'S', 'U', '2'};
    private static final int UDP_HEADER_BYTES = 12; // 4-byte magic + 8-byte binary session tag
    private static final int UDP_MAX_PAYLOAD_BYTES = 3800;
    private static final int UDP_TARGET_MTU_BYTES = 1360;

    private static final int CONNECT_TIMEOUT_MS = 4500;
    private static final int HANDSHAKE_TIMEOUT_MS = 3500;
    private static final int KNOCK_APPROVAL_TIMEOUT_MS = 15000;
    private static final int PEER_SO_TIMEOUT_MS = 2500;
    private static final long PEER_HEARTBEAT_TX_MS = 1800L;
    private static final long UDP_HEARTBEAT_TX_MS = 900L;
    private static final long PEER_IDLE_TIMEOUT_MS = 12000L;
    private static final long UDP_LIVE_WINDOW_MS = 1500L;

    private static final int SEND_QUEUE_CAPACITY = 128;
    private static final long JS_COALESCE_FRAME_MS = 0L;
    private static final int MAX_JS_BATCH_ITEMS = 48;
    private static final int MAX_CONCURRENT_HANDSHAKES = 4;

    private final Activity activity;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SecureRandom secureRandom = new SecureRandom();

    private final Object stateLock = new Object();
    private final Object nsdLock = new Object();
    private final AtomicInteger sessionSeq = new AtomicInteger(0);
    private final AtomicInteger scanSeq = new AtomicInteger(0);
    private final AtomicInteger knockSeq = new AtomicInteger(0);
    private final AtomicInteger activeHandshakes = new AtomicInteger(0);
    private final AtomicInteger tcpSnapFallbackCounter = new AtomicInteger(0);

    private volatile WebView webView;
    private volatile WebMessagePort jsPort;
    private volatile boolean destroyed = false;
    private volatile boolean paused = false;
    private boolean scanningActive = false;
    private boolean resumeScanOnResume = false;

    private ServerSocket serverSocket;
    private Socket connectingSocket;
    private Socket pendingKnockSocket;
    private int pendingKnockId = 0;
    private Boolean pendingKnockDecision = null;
    private Socket peerSocket;
    private DatagramSocket peerUdpSocket;
    private DatagramSocket beaconSocket;
    private DatagramSocket scanSocket;
    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;

    private OutboundQueue sendQueue;
    private UdpFastQueue udpQueue;
    private volatile InetAddress activePeerAddr;
    private volatile int activePeerUdpPort = 0;
    private volatile byte[] activeUdpTag8;
    private volatile long lastUdpRxAt = 0L;

    private volatile String hostName = "SHADOW";
    private volatile String hostEl = "water";
    private volatile String clientName = "SHADOW";
    private volatile String clientEl = "fire";
    private int activeTcpPort = BASE_TCP_PORT;
    private String activeRole = "";
    private String roomPin = "";
    private String hostId = "";

    private volatile String cachedLocalIp = "192.168.43.1";
    private volatile long cachedIpUpdatedAt = 0L;

    private NsdManager.RegistrationListener nsdRegListener;
    private NsdManager.DiscoveryListener nsdDiscListener;
    private final Map<String, Long> nsdProbedHosts = new LinkedHashMap<>();

    // Rate-limit failed handshakes per source IP to neutralize LAN port-scanner sniping
    private final Map<String, int[]> failedAuthByIp = new HashMap<>();

    // Immediate UI JS dispatch state (coalesces snapshots only while UI handler turnaround is pending)
    private final Object jsLock = new Object();
    private final List<JsItem> pendingJsItems = new ArrayList<>();
    private boolean jsFlushScheduled = false;
    private long lastJsFlushAt = 0L;
    private final Runnable jsFlushRunnable = this::flushJsOnUiThread;

    private static final class JsItem {
        final boolean isEvent;
        String payload;
        final boolean isPureSnapshot;
        final boolean isHeartbeat;

        JsItem(boolean isEvent, String payload, boolean isPureSnapshot, boolean isHeartbeat) {
            this.isEvent = isEvent;
            this.payload = payload;
            this.isPureSnapshot = isPureSnapshot;
            this.isHeartbeat = isHeartbeat;
        }
    }

    /**
     * Bounded UTF-8 newline frame reader. Never allocates beyond MAX_LINE_BYTES (16384),
     * preventing OOM or GC stalls on malformed or newline-less streams.
     */
    static final class BoundedUtf8Reader {
        private final InputStream in;
        private final byte[] chunk = new byte[4096];
        private int chunkPos = 0;
        private int chunkLen = 0;
        private final byte[] lineBuf = new byte[MAX_LINE_BYTES];

        BoundedUtf8Reader(InputStream in) {
            this.in = in;
        }

        String readLine() throws IOException {
            int lineLen = 0;
            while (true) {
                if (chunkPos >= chunkLen) {
                    int n = in.read(chunk);
                    if (n < 0) {
                        if (lineLen == 0) return null;
                        return decodeLine(lineLen);
                    }
                    chunkPos = 0;
                    chunkLen = n;
                }
                while (chunkPos < chunkLen) {
                    byte b = chunk[chunkPos++];
                    if (b == '\n') {
                        return decodeLine(lineLen);
                    }
                    if (lineLen >= MAX_LINE_BYTES) {
                        throw new ProtocolException("TCP frame exceeded MAX_LINE_BYTES (" + MAX_LINE_BYTES + ")");
                    }
                    lineBuf[lineLen++] = b;
                }
            }
        }

        private String decodeLine(int len) {
            if (len > 0 && lineBuf[len - 1] == '\r') {
                len--;
            }
            return new String(lineBuf, 0, len, StandardCharsets.UTF_8);
        }
    }

    /**
     * Bounded outbound TCP queue that coalesces stale snapshots and strictly protects
     * control packets (go, over, lobby, rm, ev, lob) from eviction.
     */
    static final class OutboundQueue {
        private final ArrayDeque<String> deque = new ArrayDeque<>(SEND_QUEUE_CAPACITY);
        private boolean closed = false;

        static boolean isPureStateSnapshot(String line) {
            return line.startsWith("{\"t\":\"st\"") && !line.contains("\"ev\":");
        }

        static boolean isPingOrPong(String line) {
            return line.startsWith("{\"t\":\"ping\"") || line.startsWith("{\"t\":\"pong\"");
        }

        static boolean isDroppable(String line) {
            return isPureStateSnapshot(line)
                    || isPingOrPong(line)
                    || line.startsWith("{\"t\":\"hb\"");
        }

        static boolean isInputPacket(String line) {
            return line.startsWith("{\"t\":\"in\"");
        }

        synchronized void offerPacket(String line) {
            if (closed || line == null || line.isEmpty() || line.length() > MAX_LINE_BYTES) return;

            if (isPureStateSnapshot(line)) {
                deque.removeIf(OutboundQueue::isPureStateSnapshot);
            } else if (line.startsWith("{\"t\":\"st\"") && deque.size() >= 6) {
                deque.removeIf(OutboundQueue::isPureStateSnapshot);
            }

            if (deque.size() >= SEND_QUEUE_CAPACITY) {
                boolean freed = removeFirstMatching(OutboundQueue::isDroppable);
                if (!freed) {
                    if (isDroppable(line)) {
                        return;
                    }
                    if (isInputPacket(line)) {
                        int inCount = 0;
                        for (String item : deque) {
                            if (isInputPacket(item)) inCount++;
                        }
                        if (inCount >= SEND_QUEUE_CAPACITY / 2) {
                            removeFirstMatching(OutboundQueue::isInputPacket);
                        } else {
                            return;
                        }
                    } else {
                        if (!removeFirstMatching(s -> s.startsWith("{\"t\":\"st\""))) {
                            if (!removeFirstMatching(OutboundQueue::isInputPacket)) {
                                return;
                            }
                        }
                    }
                }
            }
            deque.addLast(line);
            notifyAll();
        }

        private boolean removeFirstMatching(java.util.function.Predicate<String> pred) {
            Iterator<String> it = deque.iterator();
            while (it.hasNext()) {
                if (pred.test(it.next())) {
                    it.remove();
                    return true;
                }
            }
            return false;
        }

        synchronized String pollFirst(long timeoutMs) throws InterruptedException {
            if (deque.isEmpty() && !closed && timeoutMs > 0) {
                wait(timeoutMs);
            }
            if (closed || deque.isEmpty()) return null;
            return deque.pollFirst();
        }

        synchronized void drainTo(List<String> batch, int maxItems) {
            while (!deque.isEmpty() && batch.size() < maxItems) {
                batch.add(deque.pollFirst());
            }
        }

        synchronized void close() {
            closed = true;
            deque.clear();
            notifyAll();
        }
    }

    /**
     * Zero-backlog real-time UDP transmission queue: always overwrites latest pure state snapshot
     * in O(1) while dispatching urgent packets (in/ping/pong/hb) immediately.
     */
    static final class UdpFastQueue {
        private final ArrayDeque<String> urgentQueue = new ArrayDeque<>(64);
        private String latestSnapshot = null;
        private boolean closed = false;

        synchronized void offerSnapshot(String line) {
            if (closed || line == null || line.isEmpty()) return;
            latestSnapshot = line;
            notifyAll();
        }

        synchronized void offerUrgent(String line) {
            if (closed || line == null || line.isEmpty()) return;
            if (urgentQueue.size() >= 64) {
                urgentQueue.pollFirst();
            }
            urgentQueue.addLast(line);
            notifyAll();
        }

        synchronized int drainBatch(List<String> out, long timeoutMs) throws InterruptedException {
            if (urgentQueue.isEmpty() && latestSnapshot == null && !closed && timeoutMs > 0) {
                wait(timeoutMs);
            }
            if (closed) return -1;
            while (!urgentQueue.isEmpty()) {
                out.add(urgentQueue.pollFirst());
            }
            if (latestSnapshot != null) {
                out.add(latestSnapshot);
                latestSnapshot = null;
            }
            return out.size();
        }

        synchronized void close() {
            closed = true;
            latestSnapshot = null;
            urgentQueue.clear();
            notifyAll();
        }
    }

    public WifiDuelManager(Activity activity) {
        this.activity = activity;
        refreshCachedLocalIpAsync();
    }

    public void attachWebView(WebView view) {
        this.webView = view;
    }

    public void attachWebMessagePort(WebMessagePort port) {
        WebMessagePort prev = this.jsPort;
        this.jsPort = port;
        if (prev != null && prev != port) {
            try { prev.close(); } catch (Throwable ignored) { }
        }
    }

    public boolean hasActiveSession() {
        synchronized (stateLock) {
            return !destroyed && peerSocket != null;
        }
    }

    @JavascriptInterface
    public boolean isAvailable() {
        return true;
    }

    @JavascriptInterface
    public String getLocalIp() {
        long now = SystemClock.elapsedRealtime();
        if (now - cachedIpUpdatedAt > 5000L) {
            refreshCachedLocalIpAsync();
        }
        return cachedLocalIp;
    }

    @JavascriptInterface
    public void updateHostMeta(String name, String el) {
        this.hostName = sanitizeToken(name, "SHADOW");
        this.hostEl = sanitizeElement(el, "water");
    }

    @JavascriptInterface
    public void startHost(String name, String el) {
        final int sid;
        final String pin = String.format(Locale.US, "%04d", 1000 + secureRandom.nextInt(9000));
        final String hid = randomHex(8);
        stopNsdAll();
        synchronized (stateLock) {
            if (destroyed) return;
            sid = sessionSeq.incrementAndGet();
            scanSeq.incrementAndGet();
            scanningActive = false;
            resumeScanOnResume = false;
            closeSocketsLocked();
            this.hostName = sanitizeToken(name, "SHADOW");
            this.hostEl = sanitizeElement(el, "water");
            this.activeRole = "host";
            this.roomPin = pin;
            this.hostId = hid;
            failedAuthByIp.clear();
            syncMulticastLockLocked();
        }
        clearPendingJsQueue();

        Thread hostThread = new Thread(() -> runHostLoop(sid, pin, hid), "ES-WifiHost-" + sid);
        hostThread.setDaemon(true);
        hostThread.start();
    }

    @JavascriptInterface
    public void approveChallenger(int reqId, boolean accept) {
        synchronized (stateLock) {
            if (pendingKnockSocket != null && pendingKnockId == reqId) {
                pendingKnockDecision = accept;
                stateLock.notifyAll();
            }
        }
    }

    @JavascriptInterface
    public void startScan() {
        final int scId;
        stopNsdDiscovery();
        synchronized (stateLock) {
            if (destroyed) return;
            scId = scanSeq.incrementAndGet();
            closeDatagramQuietly(scanSocket);
            scanSocket = null;
            scanningActive = true;
            if (paused) {
                resumeScanOnResume = true;
                syncMulticastLockLocked();
                return;
            }
            syncMulticastLockLocked();
        }

        Thread scanThread = new Thread(() -> runScanLoop(scId), "ES-WifiScan-" + scId);
        scanThread.setDaemon(true);
        scanThread.start();
    }

    @JavascriptInterface
    public void stopScan() {
        stopNsdDiscovery();
        synchronized (stateLock) {
            scanSeq.incrementAndGet();
            scanningActive = false;
            resumeScanOnResume = false;
            closeDatagramQuietly(scanSocket);
            scanSocket = null;
            syncMulticastLockLocked();
        }
    }

    @JavascriptInterface
    public void connectToHost(String rawTarget, int port) {
        connectToHostAuth(rawTarget, port, "", this.clientName, this.clientEl);
    }

    @JavascriptInterface
    public void connectToHostAuth(String rawTarget, int port, String rawPin, String cName, String cEl) {
        final int sid;
        stopNsdDiscovery();
        synchronized (stateLock) {
            if (destroyed) return;
            sid = sessionSeq.incrementAndGet();
            scanSeq.incrementAndGet();
            scanningActive = false;
            resumeScanOnResume = false;
            closeSocketsLocked();
            this.activeRole = "client";
            this.clientName = sanitizeToken(cName, "SHADOW");
            this.clientEl = sanitizeElement(cEl, "fire");
            syncMulticastLockLocked();
        }
        clearPendingJsQueue();

        final String safeTarget = rawTarget == null ? "" : rawTarget.trim();
        final String safePin = rawPin == null ? "" : rawPin.trim();
        Thread clientThread = new Thread(
                () -> runClientConnect(sid, safeTarget, port, safePin),
                "ES-WifiClient-" + sid
        );
        clientThread.setDaemon(true);
        clientThread.start();
    }

    @JavascriptInterface
    public void send(String jsonLine) {
        if (jsonLine == null || jsonLine.isEmpty() || jsonLine.length() > MAX_LINE_BYTES) return;
        final OutboundQueue tcpQ;
        final UdpFastQueue udpQ;
        final int udpPort;
        final long udpRxAt;
        synchronized (stateLock) {
            tcpQ = this.sendQueue;
            udpQ = this.udpQueue;
            udpPort = this.activePeerUdpPort;
            udpRxAt = this.lastUdpRxAt;
        }
        if (tcpQ == null && udpQ == null) return;

        boolean udpAvailable = udpQ != null && udpPort > 0 && jsonLine.length() <= UDP_MAX_PAYLOAD_BYTES;
        if (OutboundQueue.isPureStateSnapshot(jsonLine)) {
            if (udpAvailable) {
                udpQ.offerSnapshot(jsonLine);
                boolean udpLive = udpRxAt > 0L && (SystemClock.elapsedRealtime() - udpRxAt) <= UDP_LIVE_WINDOW_MS;
                if (!udpLive && tcpQ != null && (tcpSnapFallbackCounter.incrementAndGet() & 1) == 0) {
                    tcpQ.offerPacket(jsonLine);
                }
            } else if (tcpQ != null) {
                tcpQ.offerPacket(jsonLine);
            }
            return;
        }

        if (OutboundQueue.isInputPacket(jsonLine) || OutboundQueue.isPingOrPong(jsonLine)) {
            if (udpAvailable) {
                udpQ.offerUrgent(jsonLine);
            }
            if (tcpQ != null) {
                tcpQ.offerPacket(jsonLine);
            }
            return;
        }

        if (tcpQ != null) {
            tcpQ.offerPacket(jsonLine);
        }
    }

    @JavascriptInterface
    public void disconnect() {
        stopNsdAll();
        synchronized (stateLock) {
            sessionSeq.incrementAndGet();
            scanSeq.incrementAndGet();
            activeRole = "";
            scanningActive = false;
            resumeScanOnResume = false;
            roomPin = "";
            closeSocketsLocked();
            syncMulticastLockLocked();
        }
        clearPendingJsQueue();
    }

    public void onPause() {
        final int scId;
        OutboundQueue clientResetQueue = null;
        UdpFastQueue clientUdpQueue = null;
        synchronized (stateLock) {
            if (destroyed || paused) return;
            paused = true;
            resumeScanOnResume = scanningActive;
            scId = scanSeq.incrementAndGet();
            closeDatagramQuietly(scanSocket);
            scanSocket = null;
            closeDatagramQuietly(beaconSocket);
            beaconSocket = null;
            if ("client".equals(activeRole) && peerSocket != null) {
                clientResetQueue = sendQueue;
                clientUdpQueue = udpQueue;
            }
            syncMulticastLockLocked();
        }
        stopNsdAll();
        if (clientUdpQueue != null) {
            clientUdpQueue.offerUrgent("{\"t\":\"in\",\"a\":\"rst\"}");
        }
        if (clientResetQueue != null) {
            clientResetQueue.offerPacket("{\"t\":\"in\",\"a\":\"rst\"}");
        }
        synchronized (jsLock) {
            jsFlushScheduled = false;
            pendingJsItems.removeIf(it -> it.isPureSnapshot || it.isHeartbeat);
        }
        mainHandler.removeCallbacks(jsFlushRunnable);
        if (scId < 0) { /* keep compiler happy */ }
    }

    public void onResume() {
        boolean restartBeacon = false;
        int hostSid = 0;
        int tcpPort = BASE_TCP_PORT;
        String hid = "";
        boolean restartScan = false;

        synchronized (stateLock) {
            if (destroyed || !paused) return;
            paused = false;
            if ("host".equals(activeRole) && peerSocket == null && serverSocket != null && !serverSocket.isClosed()) {
                restartBeacon = true;
                hostSid = sessionSeq.get();
                tcpPort = activeTcpPort;
                hid = hostId;
            } else if (resumeScanOnResume && activeRole.isEmpty() && peerSocket == null) {
                restartScan = true;
                scanningActive = true;
            }
            resumeScanOnResume = false;
            syncMulticastLockLocked();
        }

        boolean shouldFlush = false;
        synchronized (jsLock) {
            if (!destroyed && !pendingJsItems.isEmpty() && !jsFlushScheduled) {
                jsFlushScheduled = true;
                shouldFlush = true;
            }
        }
        if (shouldFlush) {
            mainHandler.post(jsFlushRunnable);
        }

        refreshCachedLocalIpAsync();
        if (restartBeacon) {
            final int fSid = hostSid;
            final int fPort = tcpPort;
            final String fHid = hid;
            registerNsdService(fPort, fHid);
            Thread beaconThread = new Thread(() -> runBeaconLoop(fSid, fPort, fHid), "ES-WifiBeacon-" + fSid);
            beaconThread.setDaemon(true);
            beaconThread.start();
        } else if (restartScan) {
            startScan();
        }
    }

    public void destroy() {
        stopNsdAll();
        synchronized (stateLock) {
            destroyed = true;
            sessionSeq.incrementAndGet();
            scanSeq.incrementAndGet();
            activeRole = "";
            scanningActive = false;
            resumeScanOnResume = false;
            closeSocketsLocked();
            syncMulticastLockLocked();
        }
        clearPendingJsQueue();
        attachWebMessagePort(null);
        webView = null;
    }

    private void clearPendingJsQueue() {
        synchronized (jsLock) {
            pendingJsItems.clear();
            jsFlushScheduled = false;
        }
        mainHandler.removeCallbacks(jsFlushRunnable);
    }

    private void runHostLoop(int sid, String pin, String hid) {
        String localIp = refreshCachedLocalIpSync();
        ServerSocket ss = null;
        int boundPort = BASE_TCP_PORT;
        for (int p = BASE_TCP_PORT; p <= MAX_TCP_PORT; p++) {
            try {
                ServerSocket candidate = new ServerSocket();
                candidate.setReuseAddress(true);
                candidate.bind(new InetSocketAddress(p));
                ss = candidate;
                boundPort = p;
                break;
            } catch (Exception ignored) { }
        }

        boolean startBeaconNow = false;
        synchronized (stateLock) {
            if (ss == null || sid != sessionSeq.get() || destroyed || !"host".equals(activeRole)) {
                closeServerQuietly(ss);
                syncMulticastLockLocked();
                if (ss == null && sid == sessionSeq.get() && !destroyed) {
                    emitEvent("error", "Could not open local Wi-Fi server port.", null);
                }
                return;
            }
            serverSocket = ss;
            activeTcpPort = boundPort;
            startBeaconNow = !paused;
            syncMulticastLockLocked();
        }

        emitHostReady(localIp, boundPort, pin);

        if (startBeaconNow) {
            final int tcpPort = boundPort;
            registerNsdService(tcpPort, hid);
            Thread beaconThread = new Thread(() -> runBeaconLoop(sid, tcpPort, hid), "ES-WifiBeacon-" + sid);
            beaconThread.setDaemon(true);
            beaconThread.start();
        }

        try {
            ss.setSoTimeout(800);
            while (isSessionActive(sid) && getPeerSocket() == null) {
                Socket candidate;
                try {
                    candidate = ss.accept();
                } catch (SocketTimeoutException ignored) {
                    continue;
                } catch (IOException acceptErr) {
                    break;
                }
                if (candidate == null) continue;
                if (!isSessionActive(sid) || getPeerSocket() != null) {
                    closeSocketQuietly(candidate);
                    break;
                }
                String candIp = candidate.getInetAddress() != null ? candidate.getInetAddress().getHostAddress() : "";
                if (!isAllowedLanIpv4(candIp) || isIpRateLimited(candIp)
                        || activeHandshakes.get() >= MAX_CONCURRENT_HANDSHAKES) {
                    closeSocketQuietly(candidate);
                    continue;
                }

                activeHandshakes.incrementAndGet();
                Thread hsThread = new Thread(
                        () -> handleIncomingChallenger(sid, pin, hid, candidate, candIp),
                        "ES-WifiHs-" + sid
                );
                hsThread.setDaemon(true);
                hsThread.start();
            }
        } catch (Exception e) {
            if (isSessionActive(sid) && getPeerSocket() == null) {
                emitEvent("error", "Host connection error: " + safeMsg(e), null);
            }
        } finally {
            stopNsdRegistration();
            closeServerQuietly(ss);
            synchronized (stateLock) {
                if (serverSocket == ss) serverSocket = null;
                syncMulticastLockLocked();
            }
        }
    }

    private void emitHostReady(String ip, int port, String pin) {
        String shortCode = makeShortCode(ip, port);
        try {
            JSONObject extra = new JSONObject();
            extra.put("ip", ip);
            extra.put("port", port);
            extra.put("shortCode", shortCode);
            extra.put("pin", pin);
            extra.put("fullCode", shortCode + "-" + pin);
            emitEvent("host_ready", "Waiting for Player 2 on Wi-Fi or Hotspot...", extra);
        } catch (Exception ignored) { }
    }

    private void handleIncomingChallenger(int sid, String expectedPin, String hid, Socket cand, String candIp) {
        boolean promoted = false;
        DatagramSocket hostUdpSock = null;
        try {
            configureRealtimeSocket(cand, HANDSHAKE_TIMEOUT_MS);
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(cand.getOutputStream(), StandardCharsets.UTF_8)
            );
            BoundedUtf8Reader reader = new BoundedUtf8Reader(cand.getInputStream());

            String sNonce = randomHex(16);
            JSONObject chal = new JSONObject();
            chal.put("t", "hs_chal");
            chal.put("v", 2);
            chal.put("sNonce", sNonce);
            chal.put("hostId", hid);
            writer.write(chal.toString());
            writer.write('\n');
            writer.flush();

            String respLine = reader.readLine();
            if (respLine == null || respLine.isEmpty()) {
                recordAuthFailure(candIp);
                return;
            }
            JSONObject resp = new JSONObject(respLine);
            if (!"hs_resp".equals(resp.optString("t")) || resp.optInt("v") != 2) {
                recordAuthFailure(candIp);
                return;
            }

            String mode = resp.optString("mode", "");
            String cNonce = resp.optString("cNonce", "");
            String joinerName = sanitizeToken(resp.optString("name", "CHALLENGER"), "CHALLENGER");
            String joinerEl = sanitizeElement(resp.optString("el", "fire"), "fire");
            int clientUdpPort = resp.optInt("uPort", 0);
            if (cNonce.length() < 16 || cNonce.length() > 64) {
                recordAuthFailure(candIp);
                return;
            }

            String sProof = "";
            if ("pin".equals(mode)) {
                String clientProof = resp.optString("proof", "");
                String expectedProof = hmacSha256Hex(
                        expectedPin.getBytes(StandardCharsets.UTF_8),
                        "C|" + sNonce + "|" + cNonce + "|" + hid
                );
                if (!constantTimeEqualsHex(clientProof, expectedProof)) {
                    recordAuthFailure(candIp);
                    sendHandshakeError(writer, "Incorrect 4-digit Dojo PIN.");
                    return;
                }
                sProof = hmacSha256Hex(
                        expectedPin.getBytes(StandardCharsets.UTF_8),
                        "S|" + cNonce + "|" + sNonce + "|" + hid
                );
            } else if ("knock".equals(mode)) {
                int reqId = knockSeq.incrementAndGet();
                synchronized (stateLock) {
                    if (!isSessionActiveLocked(sid) || peerSocket != null) return;
                    if (pendingKnockSocket != null && !pendingKnockSocket.isClosed()) {
                        sendHandshakeError(writer, "Host is reviewing another Challenger — enter the 4-digit PIN.");
                        return;
                    }
                    pendingKnockSocket = cand;
                    pendingKnockId = reqId;
                    pendingKnockDecision = null;
                }

                try {
                    JSONObject waitMsg = new JSONObject();
                    waitMsg.put("t", "hs_wait");
                    waitMsg.put("msg", "Waiting for Host to accept your challenge...");
                    writer.write(waitMsg.toString());
                    writer.write('\n');
                    writer.flush();

                    JSONObject knockEv = new JSONObject();
                    knockEv.put("reqId", reqId);
                    knockEv.put("name", joinerName);
                    knockEv.put("el", joinerEl);
                    knockEv.put("ip", candIp);
                    emitEvent("challenger_knock", joinerName + " wants to join your Dojo!", knockEv);

                    long deadline = SystemClock.elapsedRealtime() + KNOCK_APPROVAL_TIMEOUT_MS;
                    Boolean decision = null;
                    synchronized (stateLock) {
                        while (isSessionActiveLocked(sid) && peerSocket == null
                                && pendingKnockSocket == cand && pendingKnockDecision == null) {
                            long rem = deadline - SystemClock.elapsedRealtime();
                            if (rem <= 0) break;
                            stateLock.wait(Math.min(500L, rem));
                        }
                        if (pendingKnockSocket == cand) {
                            decision = pendingKnockDecision;
                            pendingKnockSocket = null;
                            pendingKnockId = 0;
                            pendingKnockDecision = null;
                        }
                    }

                    if (!Boolean.TRUE.equals(decision)) {
                        recordAuthFailure(candIp);
                        emitEvent("challenger_cleared", "", null);
                        sendHandshakeError(writer, "Host declined or timed out — enter the 4-digit Dojo PIN.");
                        return;
                    }
                } finally {
                    synchronized (stateLock) {
                        if (pendingKnockSocket == cand) {
                            pendingKnockSocket = null;
                            pendingKnockId = 0;
                            pendingKnockDecision = null;
                        }
                    }
                }
            } else {
                recordAuthFailure(candIp);
                return;
            }

            String sessionTok = randomHex(16);
            byte[] udpTag8 = decodeSessionTag8(sessionTok);
            if (clientUdpPort >= 1 && clientUdpPort <= 65535 && udpTag8 != null) {
                hostUdpSock = openSessionUdpSocket(cand.getLocalAddress(), null);
            }

            JSONObject ok = new JSONObject();
            ok.put("t", "hs_ok");
            ok.put("v", 2);
            ok.put("tok", sessionTok);
            if (!sProof.isEmpty()) ok.put("sProof", sProof);
            if (hostUdpSock != null) ok.put("uPort", hostUdpSock.getLocalPort());
            writer.write(ok.toString());
            writer.write('\n');
            writer.flush();

            final OutboundQueue hostQueue = new OutboundQueue();
            final UdpFastQueue hostUdpQueue = hostUdpSock != null ? new UdpFastQueue() : null;
            final InetAddress peerAddr = cand.getInetAddress();
            synchronized (stateLock) {
                if (!isSessionActiveLocked(sid) || peerSocket != null) {
                    hostQueue.close();
                    if (hostUdpQueue != null) hostUdpQueue.close();
                    return;
                }
                peerSocket = cand;
                sendQueue = hostQueue;
                peerUdpSocket = hostUdpSock;
                udpQueue = hostUdpQueue;
                activePeerAddr = peerAddr;
                activePeerUdpPort = hostUdpSock != null ? clientUdpPort : 0;
                activeUdpTag8 = hostUdpSock != null ? udpTag8 : null;
                lastUdpRxAt = 0L;
                tcpSnapFallbackCounter.set(0);

                if (pendingKnockSocket != null && pendingKnockSocket != cand) {
                    closeSocketQuietly(pendingKnockSocket);
                    pendingKnockSocket = null;
                    pendingKnockId = 0;
                    pendingKnockDecision = null;
                }
                closeDatagramQuietly(beaconSocket);
                beaconSocket = null;
                closeServerQuietly(serverSocket);
                serverSocket = null;
                syncMulticastLockLocked();
                promoted = true;
            }
            stopNsdRegistration();

            configureRealtimeSocket(cand, PEER_SO_TIMEOUT_MS);
            try {
                JSONObject extra = new JSONObject();
                extra.put("role", "host");
                extra.put("peerIp", candIp);
                extra.put("peerName", joinerName);
                extra.put("peerEl", joinerEl);
                emitEvent("connected", "Challenger joined your Dojo!", extra);
            } catch (Exception ignored) { }

            final BoundedUtf8Reader sessionReader = reader;
            final DatagramSocket udpRef = hostUdpSock;
            Thread sessionThread = new Thread(
                    () -> runPeerSession(sid, cand, sessionReader, hostQueue, udpRef, hostUdpQueue, peerAddr, udpTag8),
                    "ES-WifiHostPeer-" + sid
            );
            sessionThread.setDaemon(true);
            sessionThread.start();
        } catch (Exception ignored) {
            recordAuthFailure(candIp);
            if (promoted) {
                synchronized (stateLock) {
                    if (peerSocket == cand) peerSocket = null;
                }
            }
            closeSocketQuietly(cand);
        } finally {
            activeHandshakes.decrementAndGet();
            if (!promoted) {
                closeDatagramQuietly(hostUdpSock);
                closeSocketQuietly(cand);
            }
        }
    }

    private void sendHandshakeError(BufferedWriter writer, String msg) {
        try {
            JSONObject err = new JSONObject();
            err.put("t", "hs_err");
            err.put("msg", msg);
            writer.write(err.toString());
            writer.write('\n');
            writer.flush();
        } catch (Exception ignored) { }
    }

    private void runBeaconLoop(int sid, int tcpPort, String hid) {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            ds.setBroadcast(true);
            try {
                ds.bind(new InetSocketAddress(DISCOVERY_PORT));
            } catch (Exception bindErr) {
                ds.bind(new InetSocketAddress(0));
            }
            ds.setSoTimeout(500);

            synchronized (stateLock) {
                if (!isSessionActiveLocked(sid) || paused || !"host".equals(activeRole) || peerSocket != null) {
                    closeDatagramQuietly(ds);
                    return;
                }
                closeDatagramQuietly(beaconSocket);
                beaconSocket = ds;
            }

            byte[] rxBuf = new byte[256];
            long lastBroadcast = 0L;

            while (isBeaconActive(sid, ds)) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastBroadcast >= 550L) {
                    lastBroadcast = now;
                    String localIp = refreshCachedLocalIpSync();
                    byte[] payload = buildSignedBeaconPayload(localIp, tcpPort, hid);
                    for (InetAddress bcast : getBroadcastAddresses()) {
                        try {
                            ds.send(new DatagramPacket(payload, payload.length, bcast, DISCOVERY_PORT));
                        } catch (Exception ignored) { }
                    }
                }

                long waitMs = Math.max(40L, 550L - (SystemClock.elapsedRealtime() - lastBroadcast));
                try {
                    ds.setSoTimeout((int) Math.min(550L, waitMs));
                    DatagramPacket rx = new DatagramPacket(rxBuf, rxBuf.length);
                    ds.receive(rx);
                    String msg = new String(rx.getData(), 0, rx.getLength(), StandardCharsets.UTF_8).trim();
                    InetAddress rxAddr = rx.getAddress();
                    if (PROBE_TOKEN.equals(msg) && rxAddr != null
                            && isAllowedLanIpv4(rxAddr.getHostAddress())) {
                        String routeIp = probeLocalIpViaUdpRoute(rxAddr);
                        String localIp = isAllowedLanIpv4(routeIp) ? routeIp : cachedLocalIp;
                        if (isAllowedLanIpv4(localIp) && !localIp.equals(cachedLocalIp)) {
                            cachedLocalIp = localIp;
                            cachedIpUpdatedAt = SystemClock.elapsedRealtime();
                            String curPin;
                            synchronized (stateLock) {
                                curPin = roomPin;
                            }
                            if (isSessionActive(sid) && getPeerSocket() == null && !curPin.isEmpty()) {
                                emitHostReady(localIp, tcpPort, curPin);
                            }
                        }
                        byte[] reply = buildSignedBeaconPayload(localIp, tcpPort, hid);
                        ds.send(new DatagramPacket(reply, reply.length, rxAddr, rx.getPort()));
                    }
                } catch (SocketTimeoutException ignored) {
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) {
        } finally {
            closeDatagramQuietly(ds);
            synchronized (stateLock) {
                if (beaconSocket == ds) beaconSocket = null;
            }
        }
    }

    private void runScanLoop(int scId) {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            ds.setBroadcast(true);
            try {
                ds.bind(new InetSocketAddress(DISCOVERY_PORT));
            } catch (Exception e) {
                ds.bind(new InetSocketAddress(0));
            }
            ds.setSoTimeout(600);

            synchronized (stateLock) {
                if (scId != scanSeq.get() || destroyed || paused || !scanningActive) {
                    closeDatagramQuietly(ds);
                    return;
                }
                closeDatagramQuietly(scanSocket);
                scanSocket = ds;
            }

            startNsdDiscovery(scId, ds);

            byte[] rxBuf = new byte[512];
            byte[] probeBytes = PROBE_TOKEN.getBytes(StandardCharsets.UTF_8);
            long lastProbe = 0L;
            Map<String, Long> lastEmitByIp = new LinkedHashMap<>();

            while (isScanActive(scId, ds)) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastProbe >= 850L) {
                    lastProbe = now;
                    refreshCachedLocalIpSync();
                    List<InetAddress> bcasts = getBroadcastAddresses();
                    for (InetAddress bcast : bcasts) {
                        try {
                            ds.send(new DatagramPacket(probeBytes, probeBytes.length, bcast, DISCOVERY_PORT));
                        } catch (Exception ignored) { }
                    }
                    for (InetAddress gw : getCandidateHotspotGateways(cachedLocalIp)) {
                        try {
                            ds.send(new DatagramPacket(probeBytes, probeBytes.length, gw, DISCOVERY_PORT));
                        } catch (Exception ignored) { }
                    }
                    // Also fire a Wi-Fi-bound probe socket if active Wi-Fi network has no internet (cellular data is active)
                    Network wifiNet = findActiveWifiNetwork(null);
                    if (wifiNet != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        DatagramSocket wifiProbe = null;
                        try {
                            wifiProbe = new DatagramSocket(0);
                            wifiProbe.setBroadcast(true);
                            wifiNet.bindSocket(wifiProbe);
                            for (InetAddress bcast : bcasts) {
                                try {
                                    wifiProbe.send(new DatagramPacket(probeBytes, probeBytes.length, bcast, DISCOVERY_PORT));
                                } catch (Exception ignored) { }
                            }
                            for (InetAddress gw : getCandidateHotspotGateways(cachedLocalIp)) {
                                try {
                                    wifiProbe.send(new DatagramPacket(probeBytes, probeBytes.length, gw, DISCOVERY_PORT));
                                } catch (Exception ignored) { }
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            closeDatagramQuietly(wifiProbe);
                        }
                    }
                }

                try {
                    DatagramPacket rx = new DatagramPacket(rxBuf, rxBuf.length);
                    ds.receive(rx);
                    InetAddress srcAddr = rx.getAddress();
                    String srcIp = srcAddr != null ? srcAddr.getHostAddress() : "";
                    if (!isAllowedLanIpv4(srcIp)) continue;

                    String txt = new String(rx.getData(), 0, rx.getLength(), StandardCharsets.UTF_8).trim();
                    if (!txt.startsWith(BEACON_PREFIX)) continue;

                    String[] parts = txt.split("\\|");
                    if (parts.length < 8) continue;
                    String hName = sanitizeToken(parts[2], "SHADOW");
                    String hEl = sanitizeElement(parts[3], "water");
                    String advertisedIp = parts[4];
                    int hPort;
                    try {
                        hPort = Integer.parseInt(parts[5]);
                    } catch (Exception e) {
                        continue;
                    }
                    if (!isValidDojoPort(hPort)) continue;
                    String hid = sanitizeToken(parts[6], "");
                    String rxMac = parts[7];
                    if (hid.isEmpty() || rxMac.length() != 16) continue;

                    String signedCore = BEACON_PREFIX + parts[2] + "|" + parts[3] + "|" + advertisedIp + "|" + hPort + "|" + parts[6];
                    String expectedMac = hmacSha256Hex(BEACON_HMAC_KEY, signedCore).substring(0, 16);
                    if (!constantTimeEqualsHex(rxMac, expectedMac)) continue;

                    String rateKey = srcIp;
                    Long prevAt = lastEmitByIp.get(rateKey);
                    long tNow = SystemClock.elapsedRealtime();
                    if (prevAt != null && tNow - prevAt < 400L) continue;
                    if (lastEmitByIp.size() >= 24 && !lastEmitByIp.containsKey(rateKey)) {
                        Iterator<String> it = lastEmitByIp.keySet().iterator();
                        if (it.hasNext()) { it.next(); it.remove(); }
                    }
                    lastEmitByIp.put(rateKey, tNow);
                    synchronized (nsdLock) {
                        nsdProbedHosts.put(srcIp, tNow);
                    }

                    JSONObject extra = new JSONObject();
                    extra.put("name", hName);
                    extra.put("el", hEl);
                    extra.put("ip", srcIp);
                    extra.put("port", hPort);
                    extra.put("hostId", hid);
                    extra.put("shortCode", makeShortCode(srcIp, hPort));
                    emitEvent("host_found", "", extra);
                } catch (SocketTimeoutException ignored) {
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) {
        } finally {
            stopNsdDiscovery();
            closeDatagramQuietly(ds);
            synchronized (stateLock) {
                if (scanSocket == ds) scanSocket = null;
                syncMulticastLockLocked();
            }
        }
    }

    private void runClientConnect(int sid, String rawTarget, int rawPort, String explicitPin) {
        String ownIp = refreshCachedLocalIpSync();

        String cleaned = rawTarget == null ? "" : rawTarget.trim();
        String parsedPin = explicitPin == null ? "" : explicitPin.replaceAll("[^0-9]", "");
        int pinSep = Math.max(cleaned.lastIndexOf('-'), cleaned.lastIndexOf('#'));
        if (pinSep > 0 && pinSep < cleaned.length() - 1) {
            String tail = cleaned.substring(pinSep + 1).trim();
            if (tail.matches("\\d{4}")) {
                if (parsedPin.isEmpty()) parsedPin = tail;
                cleaned = cleaned.substring(0, pinSep).trim();
            }
        }
        if (parsedPin.length() != 4) {
            parsedPin = "";
        }

        int resolvedPort = rawPort > 0 ? rawPort : BASE_TCP_PORT;
        int colonIdx = cleaned.lastIndexOf(':');
        if (colonIdx > 0 && colonIdx < cleaned.length() - 1) {
            try {
                resolvedPort = Integer.parseInt(cleaned.substring(colonIdx + 1).trim());
            } catch (Exception e) {
                resolvedPort = -1;
            }
            cleaned = cleaned.substring(0, colonIdx).trim();
        }

        String resolvedIp = expandRoomCode(cleaned, ownIp);
        InetAddress targetAddr = parseAllowedLanInetAddress(resolvedIp);
        if (targetAddr == null || !isValidDojoPort(resolvedPort)) {
            synchronized (stateLock) {
                if (sid == sessionSeq.get() && !destroyed) {
                    activeRole = "";
                    emitEvent("error", "Enter a valid local Wi-Fi / Hotspot Dojo Code or LAN IPv4 address.", null);
                }
            }
            return;
        }

        Socket sock = null;
        DatagramSocket clientUdpSock = null;
        boolean promoted = false;
        Network boundWifiNet = null;
        try {
            Network wifiNet = findActiveWifiNetwork(targetAddr);
            if (wifiNet != null) {
                Socket wifiSock = new Socket();
                synchronized (stateLock) {
                    if (!isSessionActiveLocked(sid) || !"client".equals(activeRole)) {
                        closeSocketQuietly(wifiSock);
                        return;
                    }
                    connectingSocket = wifiSock;
                }
                try {
                    wifiNet.bindSocket(wifiSock);
                    wifiSock.connect(new InetSocketAddress(targetAddr, resolvedPort), CONNECT_TIMEOUT_MS);
                    sock = wifiSock;
                    boundWifiNet = wifiNet;
                } catch (Exception bindErr) {
                    closeSocketQuietly(wifiSock);
                    synchronized (stateLock) {
                        if (connectingSocket == wifiSock) connectingSocket = null;
                    }
                }
            }

            if (sock == null) {
                Socket fallbackSock = new Socket();
                synchronized (stateLock) {
                    if (!isSessionActiveLocked(sid) || !"client".equals(activeRole)) {
                        closeSocketQuietly(fallbackSock);
                        return;
                    }
                    connectingSocket = fallbackSock;
                }
                fallbackSock.connect(new InetSocketAddress(targetAddr, resolvedPort), CONNECT_TIMEOUT_MS);
                sock = fallbackSock;
            }

            configureRealtimeSocket(sock, HANDSHAKE_TIMEOUT_MS);
            clientUdpSock = openSessionUdpSocket(sock.getLocalAddress(), boundWifiNet);

            BoundedUtf8Reader reader = new BoundedUtf8Reader(sock.getInputStream());
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
            );

            String chalLine = reader.readLine();
            if (chalLine == null || chalLine.isEmpty()) {
                throw new ProtocolException("Host closed before handshake.");
            }
            JSONObject chal = new JSONObject(chalLine);
            if (!"hs_chal".equals(chal.optString("t")) || chal.optInt("v") != 2) {
                throw new ProtocolException("Incompatible Dojo protocol.");
            }
            String sNonce = chal.optString("sNonce", "");
            String hid = chal.optString("hostId", "");
            if (sNonce.length() < 16 || hid.isEmpty()) {
                throw new ProtocolException("Invalid Host challenge.");
            }

            String cNonce = randomHex(16);
            boolean usePin = parsedPin.length() == 4;
            JSONObject resp = new JSONObject();
            resp.put("t", "hs_resp");
            resp.put("v", 2);
            resp.put("cNonce", cNonce);
            resp.put("name", this.clientName);
            resp.put("el", this.clientEl);
            if (clientUdpSock != null) resp.put("uPort", clientUdpSock.getLocalPort());
            if (usePin) {
                resp.put("mode", "pin");
                resp.put("proof", hmacSha256Hex(
                        parsedPin.getBytes(StandardCharsets.UTF_8),
                        "C|" + sNonce + "|" + cNonce + "|" + hid
                ));
            } else {
                resp.put("mode", "knock");
            }
            writer.write(resp.toString());
            writer.write('\n');
            writer.flush();

            String resLine = reader.readLine();
            if (resLine == null) throw new ProtocolException("Connection rejected by Host.");
            JSONObject res = new JSONObject(resLine);
            if ("hs_wait".equals(res.optString("t"))) {
                emitEvent("waiting_approval", res.optString("msg", "Waiting for Host to tap ACCEPT..."), null);
                sock.setSoTimeout(KNOCK_APPROVAL_TIMEOUT_MS + 1000);
                resLine = reader.readLine();
                if (resLine == null) throw new ProtocolException("Host did not accept in time.");
                res = new JSONObject(resLine);
            }

            if ("hs_err".equals(res.optString("t"))) {
                String errMsg = res.optString("msg", "Connection declined by Host.");
                if (isSessionActive(sid)) {
                    synchronized (stateLock) { activeRole = ""; }
                    emitEvent("error", errMsg, null);
                }
                return;
            }
            if (!"hs_ok".equals(res.optString("t"))) {
                throw new ProtocolException("Unexpected handshake response.");
            }

            if (usePin) {
                String sProof = res.optString("sProof", "");
                String expectedServerProof = hmacSha256Hex(
                        parsedPin.getBytes(StandardCharsets.UTF_8),
                        "S|" + cNonce + "|" + sNonce + "|" + hid
                );
                if (!constantTimeEqualsHex(sProof, expectedServerProof)) {
                    if (isSessionActive(sid)) {
                        synchronized (stateLock) { activeRole = ""; }
                        emitEvent("error", "Rejected spoofed Dojo host (PIN verification failed).", null);
                    }
                    return;
                }
            }

            String sessionTok = res.optString("tok", "");
            int hostUdpPort = res.optInt("uPort", 0);
            byte[] udpTag8 = decodeSessionTag8(sessionTok);
            if (clientUdpSock == null || hostUdpPort < 1 || hostUdpPort > 65535 || udpTag8 == null) {
                closeDatagramQuietly(clientUdpSock);
                clientUdpSock = null;
                udpTag8 = null;
                hostUdpPort = 0;
            }

            final OutboundQueue clientQueue = new OutboundQueue();
            final UdpFastQueue clientUdpQueue = clientUdpSock != null ? new UdpFastQueue() : null;
            final InetAddress peerAddr = sock.getInetAddress() != null ? sock.getInetAddress() : targetAddr;
            synchronized (stateLock) {
                if (!isSessionActiveLocked(sid) || !"client".equals(activeRole)) {
                    clientQueue.close();
                    if (clientUdpQueue != null) clientUdpQueue.close();
                    return;
                }
                if (connectingSocket == sock) connectingSocket = null;
                peerSocket = sock;
                sendQueue = clientQueue;
                peerUdpSocket = clientUdpSock;
                udpQueue = clientUdpQueue;
                activePeerAddr = peerAddr;
                activePeerUdpPort = hostUdpPort;
                activeUdpTag8 = udpTag8;
                lastUdpRxAt = 0L;
                tcpSnapFallbackCounter.set(0);
                promoted = true;
            }

            configureRealtimeSocket(sock, PEER_SO_TIMEOUT_MS);
            try {
                JSONObject extra = new JSONObject();
                extra.put("role", "client");
                extra.put("peerIp", resolvedIp);
                emitEvent("connected", "Connected to Host Dojo!", extra);
            } catch (Exception ignored) { }

            runPeerSession(sid, sock, reader, clientQueue, clientUdpSock, clientUdpQueue, peerAddr, udpTag8);
        } catch (Exception e) {
            if (isSessionActive(sid) && !promoted) {
                synchronized (stateLock) { activeRole = ""; }
                emitEvent("error", "Could not reach " + resolvedIp + ":" + resolvedPort + " — check Wi-Fi/Hotspot or Dojo PIN.", null);
            }
        } finally {
            synchronized (stateLock) {
                if (connectingSocket == sock) connectingSocket = null;
            }
            if (!promoted) {
                closeDatagramQuietly(clientUdpSock);
                closeSocketQuietly(sock);
            }
        }
    }

    private void runPeerSession(
            int sid,
            Socket sock,
            BoundedUtf8Reader reader,
            OutboundQueue queue,
            DatagramSocket udpSock,
            UdpFastQueue uQueue,
            InetAddress peerAddr,
            byte[] udpTag8
    ) {
        synchronized (stateLock) {
            if (!isSessionActiveLocked(sid)) {
                queue.close();
                if (uQueue != null) uQueue.close();
                closeDatagramQuietly(udpSock);
                closeSocketQuietly(sock);
                return;
            }
        }

        final AtomicLong lastRxAtRef = new AtomicLong(SystemClock.elapsedRealtime());

        Thread writerThread = new Thread(() -> {
            List<String> batch = new ArrayList<>(16);
            long lastTxAt = SystemClock.elapsedRealtime();
            try {
                BufferedWriter out = new BufferedWriter(
                        new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
                );
                while (isSessionActive(sid) && !sock.isClosed()) {
                    String first = queue.pollFirst(500L);
                    long now = SystemClock.elapsedRealtime();
                    if (first == null) {
                        if (now - lastTxAt >= PEER_HEARTBEAT_TX_MS) {
                            out.write("{\"t\":\"hb\"}\n");
                            out.flush();
                            lastTxAt = now;
                        }
                        continue;
                    }
                    out.write(first);
                    out.write('\n');
                    batch.clear();
                    queue.drainTo(batch, 16);
                    for (int i = 0; i < batch.size(); i++) {
                        out.write(batch.get(i));
                        out.write('\n');
                    }
                    out.flush();
                    lastTxAt = now;
                }
            } catch (Exception ignored) {
                closeSocketQuietly(sock);
            }
        }, "ES-WifiWriter-" + sid);
        writerThread.setDaemon(true);
        writerThread.start();

        if (udpSock != null && uQueue != null && peerAddr != null && udpTag8 != null) {
            uQueue.offerUrgent("{\"t\":\"hb\"}");
            Thread udpTxThread = new Thread(
                    () -> runUdpWriterLoop(sid, sock, udpSock, uQueue, peerAddr, udpTag8),
                    "ES-WifiUdpTx-" + sid
            );
            udpTxThread.setDaemon(true);
            udpTxThread.start();

            Thread udpRxThread = new Thread(
                    () -> runUdpReaderLoop(sid, sock, udpSock, peerAddr, udpTag8, lastRxAtRef),
                    "ES-WifiUdpRx-" + sid
            );
            udpRxThread.setDaemon(true);
            udpRxThread.start();
        }

        try {
            while (isSessionActive(sid) && !sock.isClosed()) {
                try {
                    String line = reader.readLine();
                    if (line == null) break;
                    lastRxAtRef.set(SystemClock.elapsedRealtime());
                    if (!line.isEmpty()) {
                        emitRawMessage(line);
                    }
                } catch (SocketTimeoutException ste) {
                    if (SystemClock.elapsedRealtime() - lastRxAtRef.get() > PEER_IDLE_TIMEOUT_MS) {
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            queue.close();
            if (uQueue != null) uQueue.close();
            closeDatagramQuietly(udpSock);
            closeSocketQuietly(sock);
            boolean shouldNotify = false;
            synchronized (stateLock) {
                if (this.sendQueue == queue) this.sendQueue = null;
                if (this.udpQueue == uQueue) this.udpQueue = null;
                if (this.peerUdpSocket == udpSock) this.peerUdpSocket = null;
                if (this.peerSocket == sock) this.peerSocket = null;
                this.activePeerAddr = null;
                this.activePeerUdpPort = 0;
                this.activeUdpTag8 = null;
                if (isSessionActiveLocked(sid)) {
                    this.activeRole = "";
                    shouldNotify = true;
                }
                syncMulticastLockLocked();
            }
            if (shouldNotify) {
                emitEvent("disconnected", "Opponent disconnected.", null);
            }
        }
    }

    private void runUdpWriterLoop(
            int sid,
            Socket tcpSock,
            DatagramSocket udpSock,
            UdpFastQueue uQueue,
            InetAddress peerAddr,
            byte[] tag8
    ) {
        final byte[] txBuf = new byte[UDP_HEADER_BYTES + UDP_MAX_PAYLOAD_BYTES + 256];
        System.arraycopy(UDP_MAGIC, 0, txBuf, 0, 4);
        System.arraycopy(tag8, 0, txBuf, 4, 8);
        final List<String> batch = new ArrayList<>(12);
        long lastTxAt = 0L;

        try {
            while (isSessionActive(sid) && !tcpSock.isClosed() && !udpSock.isClosed()) {
                batch.clear();
                int count = uQueue.drainBatch(batch, 450L);
                if (count < 0) break;
                long now = SystemClock.elapsedRealtime();
                int dstPort = activePeerUdpPort;
                if (dstPort <= 0) continue;

                if (count == 0) {
                    if (now - lastTxAt >= UDP_HEARTBEAT_TX_MS) {
                        batch.add("{\"t\":\"hb\"}");
                    } else {
                        continue;
                    }
                }

                int pos = UDP_HEADER_BYTES;
                for (int i = 0; i < batch.size(); i++) {
                    byte[] raw = batch.get(i).getBytes(StandardCharsets.UTF_8);
                    if (raw.length > UDP_MAX_PAYLOAD_BYTES) continue;

                    boolean wouldExceedMtu = pos > UDP_HEADER_BYTES
                            && (pos + 1 + raw.length) > UDP_TARGET_MTU_BYTES;
                    boolean wouldOverflowBuf = (pos + 1 + raw.length) > txBuf.length;
                    if (wouldExceedMtu || wouldOverflowBuf) {
                        try {
                            udpSock.send(new DatagramPacket(txBuf, pos, peerAddr, dstPort));
                            lastTxAt = SystemClock.elapsedRealtime();
                        } catch (Exception ignored) { }
                        pos = UDP_HEADER_BYTES;
                    }
                    if (pos > UDP_HEADER_BYTES) {
                        txBuf[pos++] = '\n';
                    }
                    System.arraycopy(raw, 0, txBuf, pos, raw.length);
                    pos += raw.length;
                }
                if (pos > UDP_HEADER_BYTES) {
                    try {
                        udpSock.send(new DatagramPacket(txBuf, pos, peerAddr, dstPort));
                        lastTxAt = SystemClock.elapsedRealtime();
                    } catch (Exception ignored) { }
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception ignored) { }
    }

    private void runUdpReaderLoop(
            int sid,
            Socket tcpSock,
            DatagramSocket udpSock,
            InetAddress peerAddr,
            byte[] tag8,
            AtomicLong lastRxAtRef
    ) {
        final byte[] rxBuf = new byte[UDP_HEADER_BYTES + UDP_MAX_PAYLOAD_BYTES + 256];
        final DatagramPacket rxPkt = new DatagramPacket(rxBuf, rxBuf.length);

        while (isSessionActive(sid) && !tcpSock.isClosed() && !udpSock.isClosed()) {
            try {
                rxPkt.setLength(rxBuf.length);
                udpSock.receive(rxPkt);
                int len = rxPkt.getLength();
                if (len <= UDP_HEADER_BYTES) continue;
                InetAddress src = rxPkt.getAddress();
                if (src == null || !src.equals(peerAddr)) continue;
                if (rxBuf[0] != UDP_MAGIC[0] || rxBuf[1] != UDP_MAGIC[1]
                        || rxBuf[2] != UDP_MAGIC[2] || rxBuf[3] != UDP_MAGIC[3]) continue;
                int diff = 0;
                for (int i = 0; i < 8; i++) {
                    diff |= (rxBuf[4 + i] ^ tag8[i]);
                }
                if (diff != 0) continue;

                long now = SystemClock.elapsedRealtime();
                int srcPort = rxPkt.getPort();
                if (srcPort >= 1 && srcPort <= 65535 && srcPort != activePeerUdpPort) {
                    activePeerUdpPort = srcPort;
                }
                lastUdpRxAt = now;
                lastRxAtRef.set(now);

                String body = new String(rxBuf, UDP_HEADER_BYTES, len - UDP_HEADER_BYTES, StandardCharsets.UTF_8);
                int start = 0;
                int bodyLen = body.length();
                while (start < bodyLen) {
                    int nl = body.indexOf('\n', start);
                    String line = (nl < 0 ? body.substring(start) : body.substring(start, nl)).trim();
                    if (!line.isEmpty()) {
                        emitRawMessage(line);
                    }
                    if (nl < 0) break;
                    start = nl + 1;
                }
            } catch (SocketTimeoutException ignored) {
            } catch (Exception ignored) {
                if (udpSock.isClosed() || tcpSock.isClosed() || !isSessionActive(sid)) break;
            }
        }
    }

    private DatagramSocket openSessionUdpSocket(InetAddress localAddr, Network wifiNet) {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            try {
                ds.bind(localAddr != null ? new InetSocketAddress(localAddr, 0) : new InetSocketAddress(0));
            } catch (Exception e) {
                ds.bind(new InetSocketAddress(0));
            }
            if (wifiNet != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try { wifiNet.bindSocket(ds); } catch (Throwable ignored) { }
            }
            try { ds.setReceiveBufferSize(65536); } catch (Exception ignored) { }
            try { ds.setSendBufferSize(65536); } catch (Exception ignored) { }
            try {
                ds.setTrafficClass(0xB8);
            } catch (Exception ignored) {
                try { ds.setTrafficClass(0x10); } catch (Exception ignored2) { }
            }
            ds.setSoTimeout(600);
            return ds;
        } catch (Throwable ignored) {
            closeDatagramQuietly(ds);
            return null;
        }
    }

    private static byte[] decodeSessionTag8(String hexTok) {
        if (hexTok == null || hexTok.length() < 16) return null;
        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) {
            int hi = Character.digit(hexTok.charAt(i * 2), 16);
            int lo = Character.digit(hexTok.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private boolean isSessionActive(int sid) {
        synchronized (stateLock) {
            return isSessionActiveLocked(sid);
        }
    }

    private boolean isSessionActiveLocked(int sid) {
        return !destroyed && sid == sessionSeq.get();
    }

    private Socket getPeerSocket() {
        synchronized (stateLock) {
            return peerSocket;
        }
    }

    private boolean isBeaconActive(int sid, DatagramSocket ds) {
        synchronized (stateLock) {
            return !destroyed && !paused && sid == sessionSeq.get()
                    && "host".equals(activeRole) && peerSocket == null && beaconSocket == ds;
        }
    }

    private boolean isScanActive(int scId, DatagramSocket ds) {
        synchronized (stateLock) {
            return !destroyed && !paused && scanningActive
                    && scId == scanSeq.get() && scanSocket == ds;
        }
    }

    private boolean isIpRateLimited(String ip) {
        synchronized (stateLock) {
            int[] entry = failedAuthByIp.get(ip);
            if (entry == null) return false;
            int nowSec = (int) (SystemClock.elapsedRealtime() / 1000L);
            if (nowSec - entry[1] > 10) {
                failedAuthByIp.remove(ip);
                return false;
            }
            return entry[0] >= 5;
        }
    }

    private void recordAuthFailure(String ip) {
        if (ip == null || ip.isEmpty()) return;
        synchronized (stateLock) {
            int nowSec = (int) (SystemClock.elapsedRealtime() / 1000L);
            if (failedAuthByIp.size() > 32 && !failedAuthByIp.containsKey(ip)) {
                Iterator<Map.Entry<String, int[]>> it = failedAuthByIp.entrySet().iterator();
                String oldestIp = null;
                int oldestTs = Integer.MAX_VALUE;
                while (it.hasNext()) {
                    Map.Entry<String, int[]> e = it.next();
                    int ts = e.getValue()[1];
                    if (nowSec - ts > 10) {
                        it.remove();
                    } else if (ts < oldestTs) {
                        oldestTs = ts;
                        oldestIp = e.getKey();
                    }
                }
                if (failedAuthByIp.size() > 32 && oldestIp != null) {
                    failedAuthByIp.remove(oldestIp);
                }
            }
            int[] entry = failedAuthByIp.get(ip);
            if (entry == null || nowSec - entry[1] > 10) {
                failedAuthByIp.put(ip, new int[]{1, nowSec});
            } else {
                entry[0]++;
                entry[1] = nowSec;
            }
        }
    }

    private void configureRealtimeSocket(Socket sock, int soTimeoutMs) {
        try { sock.setTcpNoDelay(true); } catch (Exception ignored) { }
        try { sock.setKeepAlive(true); } catch (Exception ignored) { }
        try { sock.setReceiveBufferSize(65536); } catch (Exception ignored) { }
        try { sock.setSendBufferSize(65536); } catch (Exception ignored) { }
        try {
            sock.setTrafficClass(0xB8); // DSCP EF -> 802.11e WMM AC_VO hardware priority queue
        } catch (Exception ignored) {
            try { sock.setTrafficClass(0x10); } catch (Exception ignored2) { }
        }
        try { sock.setSoTimeout(soTimeoutMs); } catch (Exception ignored) { }
    }

    private void registerNsdService(int tcpPort, String hid) {
        stopNsdRegistration();
        try {
            NsdManager nsd = (NsdManager) activity.getApplicationContext().getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            String shortHid = (hid != null && hid.length() >= 6) ? hid.substring(0, 6) : randomHex(3);
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName("ESDojo-" + shortHid);
            info.setServiceType(NSD_SERVICE_TYPE);
            info.setPort(tcpPort);

            NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
                @Override
                public void onServiceRegistered(NsdServiceInfo serviceInfo) { }
                @Override
                public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) { }
                @Override
                public void onServiceUnregistered(NsdServiceInfo serviceInfo) { }
                @Override
                public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) { }
            };
            synchronized (nsdLock) {
                if (destroyed || paused) return;
                nsdRegListener = listener;
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
            }
        } catch (Throwable ignored) { }
    }

    private void stopNsdRegistration() {
        final NsdManager.RegistrationListener listener;
        synchronized (nsdLock) {
            listener = nsdRegListener;
            nsdRegListener = null;
        }
        if (listener != null) {
            try {
                NsdManager nsd = (NsdManager) activity.getApplicationContext().getSystemService(Context.NSD_SERVICE);
                if (nsd != null) nsd.unregisterService(listener);
            } catch (Throwable ignored) { }
        }
    }

    @SuppressWarnings("deprecation")
    private void startNsdDiscovery(int scId, DatagramSocket ds) {
        stopNsdDiscovery();
        try {
            NsdManager nsd = (NsdManager) activity.getApplicationContext().getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
            final AtomicBoolean resolving = new AtomicBoolean(false);

            final Runnable pumpResolve = new Runnable() {
                @Override
                public void run() {
                    if (!isScanActive(scId, ds) || !resolving.compareAndSet(false, true)) return;
                    final NsdServiceInfo next;
                    synchronized (resolveQueue) {
                        next = resolveQueue.pollFirst();
                    }
                    if (next == null) {
                        resolving.set(false);
                        return;
                    }
                    try {
                        nsd.resolveService(next, new NsdManager.ResolveListener() {
                            @Override
                            public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                                resolving.set(false);
                                synchronized (resolveQueue) {
                                    if (!resolveQueue.isEmpty()) run();
                                }
                            }

                            @Override
                            public void onServiceResolved(NsdServiceInfo resolved) {
                                try {
                                    InetAddress host = resolved.getHost();
                                    int port = resolved.getPort();
                                    String ip = host != null ? host.getHostAddress() : "";
                                    if (host != null && isAllowedLanIpv4(ip) && isValidDojoPort(port)
                                            && isScanActive(scId, ds)) {
                                        handleNsdResolvedHost(scId, ds, host, ip, port, resolved.getServiceName());
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    resolving.set(false);
                                    synchronized (resolveQueue) {
                                        if (!resolveQueue.isEmpty()) run();
                                    }
                                }
                            }
                        });
                    } catch (Throwable t) {
                        resolving.set(false);
                    }
                }
            };

            NsdManager.DiscoveryListener discListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onDiscoveryStarted(String regType) { }

                @Override
                public void onServiceFound(NsdServiceInfo serviceInfo) {
                    if (!isScanActive(scId, ds) || serviceInfo == null) return;
                    String sName = serviceInfo.getServiceName();
                    if (sName == null || !sName.startsWith("ESDojo-")) return;
                    String myHid = hostId;
                    if (!activeRole.isEmpty() && myHid != null && myHid.length() >= 6
                            && sName.contains(myHid.substring(0, 6))) {
                        return;
                    }
                    synchronized (resolveQueue) {
                        if (resolveQueue.size() < 12) {
                            resolveQueue.addLast(serviceInfo);
                        }
                    }
                    pumpResolve.run();
                }

                @Override
                public void onServiceLost(NsdServiceInfo serviceInfo) { }

                @Override
                public void onDiscoveryStopped(String serviceType) { }

                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) { }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) { }
            };

            synchronized (nsdLock) {
                if (!isScanActive(scId, ds)) return;
                nsdDiscListener = discListener;
                nsd.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener);
            }
        } catch (Throwable ignored) { }
    }

    private void handleNsdResolvedHost(int scId, DatagramSocket ds, InetAddress host, String ip, int port, String serviceName) {
        Thread t = new Thread(() -> {
            try {
                byte[] probeBytes = PROBE_TOKEN.getBytes(StandardCharsets.UTF_8);
                ds.send(new DatagramPacket(probeBytes, probeBytes.length, host, DISCOVERY_PORT));
                Thread.sleep(240L);
                if (!isScanActive(scId, ds)) return;
                long now = SystemClock.elapsedRealtime();
                synchronized (nsdLock) {
                    Long seenAt = nsdProbedHosts.get(ip);
                    if (seenAt != null && now - seenAt < 2500L) return;
                    nsdProbedHosts.put(ip, now);
                }
                JSONObject extra = new JSONObject();
                String label = (serviceName != null && serviceName.startsWith("ESDojo-") && serviceName.length() > 7)
                        ? ("DOJO " + serviceName.substring(7))
                        : ("DOJO " + makeShortCode(ip, port));
                extra.put("name", sanitizeToken(label, "DOJO"));
                extra.put("el", "water");
                extra.put("ip", ip);
                extra.put("port", port);
                extra.put("shortCode", makeShortCode(ip, port));
                emitEvent("host_found", "", extra);
            } catch (Throwable ignored) { }
        }, "ES-NsdProbe");
        t.setDaemon(true);
        t.start();
    }

    private void stopNsdDiscovery() {
        final NsdManager.DiscoveryListener listener;
        synchronized (nsdLock) {
            listener = nsdDiscListener;
            nsdDiscListener = null;
        }
        if (listener != null) {
            try {
                NsdManager nsd = (NsdManager) activity.getApplicationContext().getSystemService(Context.NSD_SERVICE);
                if (nsd != null) nsd.stopServiceDiscovery(listener);
            } catch (Throwable ignored) { }
        }
    }

    private void stopNsdAll() {
        stopNsdRegistration();
        stopNsdDiscovery();
    }

    private byte[] buildSignedBeaconPayload(String localIp, int tcpPort, String hid) {
        String core = BEACON_PREFIX
                + sanitizeToken(hostName, "SHADOW") + "|"
                + sanitizeElement(hostEl, "water") + "|"
                + localIp + "|"
                + tcpPort + "|"
                + hid;
        String mac16 = hmacSha256Hex(BEACON_HMAC_KEY, core).substring(0, 16);
        return (core + "|" + mac16).getBytes(StandardCharsets.UTF_8);
    }

    private static String sanitizeToken(String s, String fallback) {
        if (s == null) return fallback;
        String clean = s.replace("|", "")
                .replace("\n", "")
                .replace("\r", "")
                .replace("\u2028", "")
                .replace("\u2029", "")
                .trim();
        if (clean.isEmpty()) return fallback;
        return clean.length() > 18 ? clean.substring(0, 18) : clean;
    }

    private static String sanitizeElement(String el, String fallback) {
        if (el == null) return fallback;
        switch (el.trim().toLowerCase(Locale.US)) {
            case "water":
            case "fire":
            case "ice":
            case "earth":
            case "air":
            case "lightning":
            case "shadow":
            case "lava":
            case "metal":
            case "nature":
            case "sand":
            case "spirit":
                return el.trim().toLowerCase(Locale.US);
            default:
                return fallback;
        }
    }

    static boolean isValidDojoPort(int port) {
        return port >= BASE_TCP_PORT && port <= MAX_TCP_PORT;
    }

    public static boolean isAllowedLanIpv4(String ip) {
        return parseAllowedLanOctets(ip) != null;
    }

    private static int[] parseAllowedLanOctets(String ip) {
        if (ip == null || ip.length() < 7 || ip.length() > 15) return null;
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return null;
        int[] oct = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) return null;
            for (int c = 0; c < p.length(); c++) {
                char ch = p.charAt(c);
                if (ch < '0' || ch > '9') return null;
            }
            if (p.length() > 1 && p.charAt(0) == '0') return null;
            int val;
            try {
                val = Integer.parseInt(p);
            } catch (NumberFormatException e) {
                return null;
            }
            if (val < 0 || val > 255) return null;
            oct[i] = val;
        }
        int o0 = oct[0], o1 = oct[1], o2 = oct[2], o3 = oct[3];
        if (o3 == 0 || o3 == 255) return null;
        boolean rfc1918 = (o0 == 10)
                || (o0 == 172 && o1 >= 16 && o1 <= 31)
                || (o0 == 192 && o1 == 168);
        boolean linkLocal = (o0 == 169 && o1 == 254);
        boolean cgNatTether = (o0 == 100 && o1 >= 64 && o1 <= 127);
        return (rfc1918 || linkLocal || cgNatTether) ? oct : null;
    }

    private static InetAddress parseAllowedLanInetAddress(String ip) {
        int[] oct = parseAllowedLanOctets(ip);
        if (oct == null) return null;
        try {
            return InetAddress.getByAddress(new byte[]{
                    (byte) oct[0], (byte) oct[1], (byte) oct[2], (byte) oct[3]
            });
        } catch (Exception e) {
            return null;
        }
    }

    static String expandRoomCode(String raw, String ownIp) {
        if (raw == null || raw.isEmpty()) return "";
        String[] parts = raw.split("\\.", -1);
        if (parts.length == 4) {
            return isAllowedLanIpv4(raw) ? raw : "";
        }
        if (parts.length == 3 && parts[0].matches("\\d{1,3}") && parts[1].matches("\\d{1,3}") && parts[2].matches("\\d{1,3}")) {
            String[] ownParts = (ownIp == null ? "" : ownIp).split("\\.");
            String candidate = (ownParts.length == 4 && ("10".equals(ownParts[0]) || "172".equals(ownParts[0]) || "100".equals(ownParts[0])))
                    ? (ownParts[0] + "." + parts[0] + "." + parts[1] + "." + parts[2])
                    : ("192." + parts[0] + "." + parts[1] + "." + parts[2]);
            return isAllowedLanIpv4(candidate) ? candidate : "";
        }
        if (parts.length == 2 && parts[0].matches("\\d{1,3}") && parts[1].matches("\\d{1,3}")) {
            String[] ownParts = (ownIp == null ? "" : ownIp).split("\\.");
            String candidate;
            if (ownParts.length == 4 && ("192".equals(ownParts[0]) || "10".equals(ownParts[0]) || "172".equals(ownParts[0]) || "100".equals(ownParts[0]))) {
                candidate = ownParts[0] + "." + ownParts[1] + "." + parts[0] + "." + parts[1];
            } else {
                candidate = "192.168." + parts[0] + "." + parts[1];
            }
            return isAllowedLanIpv4(candidate) ? candidate : "";
        }
        if (parts.length == 1 && raw.matches("\\d{1,3}")) {
            String[] ownParts = (ownIp == null ? "" : ownIp).split("\\.");
            String candidate = ownParts.length == 4
                    ? (ownParts[0] + "." + ownParts[1] + "." + ownParts[2] + "." + raw)
                    : ("192.168.43." + raw);
            return isAllowedLanIpv4(candidate) ? candidate : "";
        }
        return "";
    }

    private static String makeShortCode(String ip, int port) {
        if (ip == null) return "";
        String[] p = ip.split("\\.");
        if (p.length == 4 && "192".equals(p[0]) && "168".equals(p[1]) && port == BASE_TCP_PORT) {
            return p[2] + "." + p[3];
        }
        return port == BASE_TCP_PORT ? ip : (ip + ":" + port);
    }

    private static String guessHotspotGateway(String ownIp) {
        String[] p = (ownIp == null ? "" : ownIp).split("\\.");
        if (p.length == 4 && ("192".equals(p[0]) || "10".equals(p[0]) || "172".equals(p[0]) || "100".equals(p[0]))) {
            return p[0] + "." + p[1] + "." + p[2] + ".1";
        }
        return "192.168.43.1";
    }

    private static String intToIpv4LittleEndian(int raw) {
        if (raw == 0) return "";
        return (raw & 0xFF) + "." + ((raw >> 8) & 0xFF) + "." + ((raw >> 16) & 0xFF) + "." + ((raw >> 24) & 0xFF);
    }

    private static boolean isHotspotInterfaceName(String name) {
        return name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap")
                || name.equals("wlan1") || name.equals("wlan2") || name.startsWith("tether")
                || name.startsWith("rndis");
    }

    private static boolean isWifiInterfaceName(String name) {
        return name.startsWith("wlan") || name.startsWith("p2p") || name.startsWith("eth") || name.startsWith("en");
    }

    private void refreshCachedLocalIpAsync() {
        Thread t = new Thread(this::refreshCachedLocalIpSync, "ES-IpDetect");
        t.setDaemon(true);
        t.start();
    }

    private String refreshCachedLocalIpSync() {
        String detected = detectLocalIpv4Internal();
        this.cachedLocalIp = detected;
        this.cachedIpUpdatedAt = SystemClock.elapsedRealtime();
        return detected;
    }

    @SuppressWarnings("deprecation")
    private Network findActiveWifiNetwork(InetAddress targetAddr) {
        try {
            ConnectivityManager cm = (ConnectivityManager) activity.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            Network[] nets = cm.getAllNetworks();
            if (nets == null) return null;
            Network firstWifi = null;
            Network firstEth = null;
            byte[] targetBytes = targetAddr != null ? targetAddr.getAddress() : null;
            for (Network net : nets) {
                if (net == null) continue;
                NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                if (nc == null) continue;
                boolean isWifi = nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                boolean isEth = nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                if (!isWifi && !isEth) continue;
                if (targetBytes != null && targetBytes.length == 4) {
                    LinkProperties lp = cm.getLinkProperties(net);
                    if (lp != null) {
                        for (LinkAddress la : lp.getLinkAddresses()) {
                            InetAddress a = la.getAddress();
                            if (a instanceof Inet4Address && matchesSubnet(a.getAddress(), targetBytes, la.getPrefixLength())) {
                                return net;
                            }
                        }
                    }
                }
                if (isWifi && firstWifi == null) firstWifi = net;
                else if (isEth && firstEth == null) firstEth = net;
            }
            return firstWifi != null ? firstWifi : firstEth;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean matchesSubnet(byte[] a, byte[] b, int prefixLen) {
        if (a == null || b == null || a.length != 4 || b.length != 4) return false;
        int p = Math.max(0, Math.min(32, prefixLen));
        int mask = p == 0 ? 0 : (~0 << (32 - p));
        int ia = ((a[0] & 0xFF) << 24) | ((a[1] & 0xFF) << 16) | ((a[2] & 0xFF) << 8) | (a[3] & 0xFF);
        int ib = ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
        return (ia & mask) == (ib & mask);
    }

    private String probeLocalIpViaUdpRoute(InetAddress remoteAddr) {
        if (remoteAddr == null) return "";
        DatagramSocket tmp = null;
        try {
            tmp = new DatagramSocket();
            tmp.connect(remoteAddr, DISCOVERY_PORT);
            InetAddress local = tmp.getLocalAddress();
            if (local instanceof Inet4Address && !local.isLoopbackAddress()) {
                String host = local.getHostAddress();
                if (isAllowedLanIpv4(host)) return host;
            }
        } catch (Throwable ignored) {
        } finally {
            closeDatagramQuietly(tmp);
        }
        return "";
    }

    @SuppressWarnings("deprecation")
    private String detectLocalIpv4Internal() {
        String hotspotIp = "";
        String wifiIp = "";
        String fallback = "";

        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis != null) {
                for (NetworkInterface ni : Collections.list(nis)) {
                    if (ni == null || ni.isLoopback() || !ni.isUp()) continue;
                    String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                    if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("dummy")) continue;
                    boolean isHotspot = isHotspotInterfaceName(name);
                    boolean isWifi = isWifiInterfaceName(name);
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                            String host = a.getHostAddress();
                            if (!isAllowedLanIpv4(host)) continue;
                            if (isHotspot && hotspotIp.isEmpty()) hotspotIp = host;
                            else if (isWifi && wifiIp.isEmpty()) wifiIp = host;
                            else if (fallback.isEmpty()) fallback = host;
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }

        if (hotspotIp.isEmpty()) {
            try {
                ConnectivityManager cm = (ConnectivityManager) activity.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network[] nets = cm.getAllNetworks();
                    if (nets != null) {
                        for (Network net : nets) {
                            if (net == null) continue;
                            NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                            if (nc == null || (!nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                    && !nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue;
                            LinkProperties lp = cm.getLinkProperties(net);
                            if (lp == null) continue;
                            String ifName = lp.getInterfaceName() == null ? "" : lp.getInterfaceName().toLowerCase(Locale.US);
                            boolean isHotspot = isHotspotInterfaceName(ifName);
                            for (LinkAddress la : lp.getLinkAddresses()) {
                                InetAddress a = la.getAddress();
                                if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                                    String host = a.getHostAddress();
                                    if (!isAllowedLanIpv4(host)) continue;
                                    if (isHotspot && hotspotIp.isEmpty()) hotspotIp = host;
                                    else if (wifiIp.isEmpty()) wifiIp = host;
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) { }
        }

        if (hotspotIp.isEmpty() && wifiIp.isEmpty()) {
            try {
                WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    WifiInfo wi = wm.getConnectionInfo();
                    if (wi != null) {
                        String host = intToIpv4LittleEndian(wi.getIpAddress());
                        if (isAllowedLanIpv4(host)) wifiIp = host;
                    }
                    if (wifiIp.isEmpty()) {
                        DhcpInfo dhcp = wm.getDhcpInfo();
                        if (dhcp != null) {
                            String host = intToIpv4LittleEndian(dhcp.ipAddress);
                            if (isAllowedLanIpv4(host)) wifiIp = host;
                        }
                    }
                }
            } catch (Throwable ignored) { }
        }

        if (hotspotIp.isEmpty() && wifiIp.isEmpty() && fallback.isEmpty()) {
            String probed = probeLocalIpViaUdpRoute(parseAllowedLanInetAddress("192.168.43.1"));
            if (isAllowedLanIpv4(probed)) fallback = probed;
            else {
                probed = probeLocalIpViaUdpRoute(parseAllowedLanInetAddress("192.168.1.1"));
                if (isAllowedLanIpv4(probed)) fallback = probed;
            }
        }

        if (!hotspotIp.isEmpty()) return hotspotIp;
        if (!wifiIp.isEmpty()) return wifiIp;
        return fallback.isEmpty() ? "192.168.43.1" : fallback;
    }

    @SuppressWarnings("deprecation")
    private List<InetAddress> getBroadcastAddresses() {
        Set<InetAddress> set = new LinkedHashSet<>();

        try {
            ConnectivityManager cm = (ConnectivityManager) activity.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network[] nets = cm.getAllNetworks();
                if (nets != null) {
                    for (Network net : nets) {
                        if (net == null) continue;
                        NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                        if (nc == null || (!nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                && !nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue;
                        LinkProperties lp = cm.getLinkProperties(net);
                        if (lp == null) continue;
                        for (LinkAddress la : lp.getLinkAddresses()) {
                            InetAddress a = la.getAddress();
                            if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                                InetAddress bcast = computeDirectedBroadcast(a.getAddress(), la.getPrefixLength());
                                if (bcast != null) set.add(bcast);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }

        try {
            WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                DhcpInfo dhcp = wm.getDhcpInfo();
                if (dhcp != null && dhcp.ipAddress != 0) {
                    int ip = dhcp.ipAddress;
                    int mask = dhcp.netmask;
                    if (mask == 0) {
                        // Assume /24 if Android returned netmask 0
                        mask = 0x00FFFFFF;
                    }
                    int bcast = (ip & mask) | (~mask);
                    String bStr = intToIpv4LittleEndian(bcast);
                    if (!bStr.isEmpty()) {
                        set.add(InetAddress.getByName(bStr));
                    }
                }
            }
        } catch (Throwable ignored) { }

        try {
            String cur = cachedLocalIp;
            String[] p = cur != null ? cur.split("\\.") : new String[0];
            if (p.length == 4) {
                set.add(InetAddress.getByName(p[0] + "." + p[1] + "." + p[2] + ".255"));
            }
        } catch (Throwable ignored) { }

        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis != null) {
                for (NetworkInterface ni : Collections.list(nis)) {
                    if (ni == null || ni.isLoopback() || !ni.isUp()) continue;
                    String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                    if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("dummy")) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress b = ia.getBroadcast();
                        if (b instanceof Inet4Address) set.add(b);
                    }
                }
            }
        } catch (Throwable ignored) { }

        try {
            set.add(InetAddress.getByAddress(new byte[]{(byte) 255, (byte) 255, (byte) 255, (byte) 255}));
        } catch (Exception ignored) { }
        return new ArrayList<>(set);
    }

    private static InetAddress computeDirectedBroadcast(byte[] ipv4, int prefixLen) {
        if (ipv4 == null || ipv4.length != 4 || prefixLen < 1 || prefixLen > 30) return null;
        int ip = ((ipv4[0] & 0xFF) << 24) | ((ipv4[1] & 0xFF) << 16) | ((ipv4[2] & 0xFF) << 8) | (ipv4[3] & 0xFF);
        int mask = ~0 << (32 - prefixLen);
        int bcast = (ip & mask) | (~mask);
        try {
            return InetAddress.getByAddress(new byte[]{
                    (byte) ((bcast >>> 24) & 0xFF),
                    (byte) ((bcast >>> 16) & 0xFF),
                    (byte) ((bcast >>> 8) & 0xFF),
                    (byte) (bcast & 0xFF)
            });
        } catch (Exception ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private List<InetAddress> getCandidateHotspotGateways(String ownIp) {
        Set<InetAddress> out = new LinkedHashSet<>();

        try {
            ConnectivityManager cm = (ConnectivityManager) activity.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network[] nets = cm.getAllNetworks();
                if (nets != null) {
                    for (Network net : nets) {
                        if (net == null) continue;
                        NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                        if (nc == null || (!nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                && !nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue;
                        LinkProperties lp = cm.getLinkProperties(net);
                        if (lp == null) continue;
                        for (RouteInfo ri : lp.getRoutes()) {
                            InetAddress gw = ri.getGateway();
                            if (gw instanceof Inet4Address && isAllowedLanIpv4(gw.getHostAddress())) {
                                out.add(gw);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }

        try {
            WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                DhcpInfo dhcp = wm.getDhcpInfo();
                if (dhcp != null) {
                    InetAddress gw = parseAllowedLanInetAddress(intToIpv4LittleEndian(dhcp.gateway));
                    if (gw != null) out.add(gw);
                    InetAddress srv = parseAllowedLanInetAddress(intToIpv4LittleEndian(dhcp.serverAddress));
                    if (srv != null) out.add(srv);
                }
            }
        } catch (Throwable ignored) { }

        InetAddress guessed = parseAllowedLanInetAddress(guessHotspotGateway(ownIp));
        if (guessed != null) out.add(guessed);
        for (String common : new String[]{"192.168.43.1", "192.168.49.1", "192.168.137.1"}) {
            InetAddress a = parseAllowedLanInetAddress(common);
            if (a != null) out.add(a);
        }
        return new ArrayList<>(out);
    }

    /**
     * Must ONLY be called while holding stateLock! Eliminates all MulticastLock & WifiLock TOCTOU races.
     */
    @SuppressWarnings("deprecation")
    private void syncMulticastLockLocked() {
        boolean needMcast = !destroyed && !paused
                && (scanningActive || ("host".equals(activeRole) && peerSocket == null && serverSocket != null));
        boolean needLowLatWifi = !destroyed && !paused
                && (scanningActive || !activeRole.isEmpty() || peerSocket != null || connectingSocket != null);
        try {
            WifiManager wm = null;
            if (needMcast || needLowLatWifi) {
                wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            }
            if (needMcast) {
                if (multicastLock == null && wm != null) {
                    multicastLock = wm.createMulticastLock("ElementalShadowsDuel");
                    multicastLock.setReferenceCounted(false);
                }
                if (multicastLock != null && !multicastLock.isHeld()) {
                    multicastLock.acquire();
                }
            } else {
                WifiManager.MulticastLock lock = multicastLock;
                multicastLock = null;
                if (lock != null && lock.isHeld()) {
                    lock.release();
                }
            }
            if (needLowLatWifi) {
                if (wifiLock == null && wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "ElementalShadowsLowLat");
                    wifiLock.setReferenceCounted(false);
                }
                if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                }
            } else {
                WifiManager.WifiLock wLock = wifiLock;
                wifiLock = null;
                if (wLock != null && wLock.isHeld()) {
                    wLock.release();
                }
            }
        } catch (Throwable ignored) { }
    }

    /**
     * Escapes U+2028 and U+2029 after JSONObject.quote() for Android 7.x (API 24-25) WebViews.
     */
    public static String jsQuote(String raw) {
        String quoted = JSONObject.quote(raw == null ? "" : raw);
        if (quoted.indexOf('\u2028') >= 0 || quoted.indexOf('\u2029') >= 0) {
            quoted = quoted.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        }
        return quoted;
    }

    private void emitEvent(String type, String message, JSONObject extra) {
        try {
            JSONObject obj = extra != null ? extra : new JSONObject();
            obj.put("type", type);
            if (message != null && !message.isEmpty()) obj.put("message", message);
            enqueueJsItem(true, obj.toString(), false, false);
        } catch (Exception ignored) { }
    }

    private void emitRawMessage(String jsonLine) {
        boolean isHb = "{\"t\":\"hb\"}".equals(jsonLine);
        boolean pureSt = !isHb && OutboundQueue.isPureStateSnapshot(jsonLine);
        enqueueJsItem(false, jsonLine, pureSt, isHb);
    }

    private void enqueueJsItem(boolean isEvent, String payload, boolean isPureSnapshot, boolean isHeartbeat) {
        if (destroyed) return;
        boolean shouldSchedule = false;
        synchronized (jsLock) {
            if (destroyed) return;
            if (isHeartbeat) {
                if (paused) return;
                boolean hasHb = false;
                for (int i = pendingJsItems.size() - 1; i >= 0; i--) {
                    if (pendingJsItems.get(i).isHeartbeat) {
                        hasHb = true;
                        break;
                    }
                }
                if (!hasHb && pendingJsItems.size() < MAX_JS_BATCH_ITEMS) {
                    pendingJsItems.add(new JsItem(false, payload, false, true));
                }
            } else if (isPureSnapshot) {
                if (paused) return;
                int lastIdx = pendingJsItems.size() - 1;
                if (lastIdx >= 0 && pendingJsItems.get(lastIdx).isPureSnapshot) {
                    pendingJsItems.get(lastIdx).payload = payload;
                } else if (pendingJsItems.size() < MAX_JS_BATCH_ITEMS) {
                    pendingJsItems.add(new JsItem(false, payload, true, false));
                }
            } else if (isEvent || pendingJsItems.size() < MAX_JS_BATCH_ITEMS
                    || (!OutboundQueue.isDroppable(payload) && !OutboundQueue.isInputPacket(payload) && pendingJsItems.size() < MAX_JS_BATCH_ITEMS * 2)) {
                pendingJsItems.add(new JsItem(isEvent, payload, false, false));
            }

            if (!paused && !pendingJsItems.isEmpty() && !jsFlushScheduled) {
                jsFlushScheduled = true;
                shouldSchedule = true;
            }
        }
        if (shouldSchedule) {
            if (JS_COALESCE_FRAME_MS <= 0L) {
                mainHandler.post(jsFlushRunnable);
            } else {
                long elapsed = SystemClock.uptimeMillis() - lastJsFlushAt;
                long delayMs = elapsed >= JS_COALESCE_FRAME_MS ? 0L : (JS_COALESCE_FRAME_MS - elapsed);
                if (delayMs <= 0L) mainHandler.post(jsFlushRunnable);
                else mainHandler.postDelayed(jsFlushRunnable, delayMs);
            }
        }
    }

    private void flushJsOnUiThread() {
        final List<JsItem> batch;
        synchronized (jsLock) {
            jsFlushScheduled = false;
            if (destroyed) {
                pendingJsItems.clear();
                return;
            }
            if (paused || pendingJsItems.isEmpty()) {
                return;
            }
            lastJsFlushAt = SystemClock.uptimeMillis();
            batch = new ArrayList<>(pendingJsItems);
            pendingJsItems.clear();
        }

        WebMessagePort port = this.jsPort;
        if (port != null && !destroyed) {
            try {
                if (batch.size() == 1) {
                    JsItem item = batch.get(0);
                    String msg = item.isEvent ? ("!" + item.payload) : item.payload;
                    port.postMessage(new WebMessage(msg));
                } else {
                    StringBuilder sb = new StringBuilder(batch.size() * 192);
                    for (int i = 0; i < batch.size(); i++) {
                        if (i > 0) sb.append('\n');
                        JsItem item = batch.get(i);
                        if (item.isEvent) sb.append('!');
                        sb.append(item.payload);
                    }
                    port.postMessage(new WebMessage(sb.toString()));
                }
                return;
            } catch (Throwable ignored) {
                if (this.jsPort == port) {
                    this.jsPort = null;
                    try { port.close(); } catch (Throwable ignored2) { }
                }
            }
        }

        WebView wv = webView;
        if (wv == null || destroyed) return;

        try {
            final String js;
            if (batch.size() == 1) {
                JsItem item = batch.get(0);
                String quoted = jsQuote(item.payload);
                if (item.isEvent) {
                    js = "window.__onWifiDuelEvent && window.__onWifiDuelEvent(JSON.parse(" + quoted + "))";
                } else {
                    js = "window.__onWifiDuelMsg && window.__onWifiDuelMsg(" + quoted + ")";
                }
            } else {
                JSONArray arr = new JSONArray();
                for (int i = 0; i < batch.size(); i++) {
                    JsItem item = batch.get(i);
                    JSONArray pair = new JSONArray();
                    pair.put(item.isEvent ? 0 : 1);
                    pair.put(item.payload);
                    arr.put(pair);
                }
                String quotedBatch = jsQuote(arr.toString());
                js = "(function(b){if(window.__onWifiDuelBatch){window.__onWifiDuelBatch(b);return;}"
                        + "for(var i=0;i<b.length;i++){var p=b[i];"
                        + "if(p[0]===0){window.__onWifiDuelEvent&&window.__onWifiDuelEvent(JSON.parse(p[1]));}"
                        + "else{window.__onWifiDuelMsg&&window.__onWifiDuelMsg(p[1]);}}})(JSON.parse(" + quotedBatch + "))";
            }
            wv.evaluateJavascript(js, null);
        } catch (Throwable ignored) { }
    }

    /**
     * Must ONLY be called while holding stateLock!
     */
    private void closeSocketsLocked() {
        if (sendQueue != null) {
            sendQueue.close();
            sendQueue = null;
        }
        if (udpQueue != null) {
            udpQueue.close();
            udpQueue = null;
        }
        activePeerAddr = null;
        activePeerUdpPort = 0;
        activeUdpTag8 = null;
        lastUdpRxAt = 0L;
        closeSocketQuietly(connectingSocket);
        connectingSocket = null;
        if (pendingKnockSocket != null) {
            pendingKnockDecision = Boolean.FALSE;
            closeSocketQuietly(pendingKnockSocket);
            pendingKnockSocket = null;
            pendingKnockId = 0;
            stateLock.notifyAll();
        }
        closeDatagramQuietly(peerUdpSocket);
        peerUdpSocket = null;
        closeSocketQuietly(peerSocket);
        peerSocket = null;
        closeServerQuietly(serverSocket);
        serverSocket = null;
        closeDatagramQuietly(beaconSocket);
        beaconSocket = null;
        closeDatagramQuietly(scanSocket);
        scanSocket = null;
    }

    private void closeSocketQuietly(Socket s) {
        if (s != null) { try { s.close(); } catch (Exception ignored) { } }
    }

    private void closeServerQuietly(ServerSocket ss) {
        if (ss != null) { try { ss.close(); } catch (Exception ignored) { } }
    }

    private void closeDatagramQuietly(DatagramSocket ds) {
        if (ds != null) { try { ds.close(); } catch (Exception ignored) { } }
    }

    private String randomHex(int numBytes) {
        byte[] b = new byte[numBytes];
        secureRandom.nextBytes(b);
        return bytesToHex(b);
    }

    static String hmacSha256Hex(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return bytesToHex(digest);
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean constantTimeEqualsHex(String a, String b) {
        if (a == null || b == null || a.isEmpty() || a.length() != b.length()) return false;
        byte[] ba = a.toLowerCase(Locale.US).getBytes(StandardCharsets.US_ASCII);
        byte[] bb = b.toLowerCase(Locale.US).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(ba, bb);
    }

    private static String bytesToHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }

    private String safeMsg(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
}
