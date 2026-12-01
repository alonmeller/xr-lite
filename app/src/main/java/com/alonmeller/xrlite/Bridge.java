package com.alonmeller.xrlite;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * XR·LITE bridge: talks OSC/UDP to a Behringer XR18/XR16/XR12 and serves the web UI
 * plus a small HTTP + Server-Sent-Events API on port 8018.
 * Plain Java 8 (runs inside the Android app and on a desktop JVM for testing).
 */
public final class Bridge implements RecCore.MixState {

  public interface Platform {
    InputStream openAsset(String path) throws IOException;
    String loadConfig();
    void saveConfig(String json);
    void log(String msg);
  }

  public static final int HTTP_PORT = 8018;
  public static final int XR_PORT = 10024;
  private static final Charset UTF8 = Charset.forName("UTF-8");
  private static final Charset LATIN1 = Charset.forName("ISO-8859-1");

  private final Platform pf;
  private DatagramSocket udp;
  private ServerSocket http;
  private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2);
  private final ExecutorService pool = Executors.newCachedThreadPool();
  private volatile boolean running;

  /* mixer state */
  private static final class Mixer { String ip, name, model, fw, mac; }
  private volatile String status = "searching";
  private volatile Mixer mixer;
  private volatile String manualIp;
  private volatile long lastSeen;
  private final Map<String, Object> state = new ConcurrentHashMap<String, Object>();
  private volatile double[] meters;
  private volatile boolean metersDirty;

  /* config */
  private String lockedIp, lockedName, pinSalt, pinHash;
  private final List<String> tokens = Collections.synchronizedList(new ArrayList<String>());

  /* SSE clients */
  private final Map<Integer, Socket> clients = new ConcurrentHashMap<Integer, Socket>();
  private int nextId = 1;
  private int failures;
  private long lockUntil;
  private final SecureRandom rnd = new SecureRandom();

  public Bridge(Platform pf) {
    this.pf = pf;
    loadConfig();
  }

  /* ======================= public helpers (used by the recorder) ======================= */
  public Object get(String addr) { return state.get(addr); }
  public float getFloat(String addr, float def) {
    Object o = state.get(addr);
    return o instanceof Number ? ((Number) o).floatValue() : def;
  }
  public int getInt(String addr, int def) {
    Object o = state.get(addr);
    return o instanceof Number ? ((Number) o).intValue() : def;
  }
  public String getString(String addr, String def) {
    Object o = state.get(addr);
    return o instanceof String && ((String) o).length() > 0 ? (String) o : def;
  }
  public boolean isRunning() { return running; }

  /** Broadcast an arbitrary event to every connected page (e.g. recorder status). */
  public void event(Map<String, Object> msg) { broadcast(msg); }

  /* ======================= config ======================= */
  private void loadConfig() {
    Map<String, Object> c = Json.obj(pf.loadConfig());
    lockedIp = (String) c.get("lockedIp");
    lockedName = (String) c.get("lockedName");
    pinSalt = (String) c.get("pinSalt");
    pinHash = (String) c.get("pinHash");
    Object t = c.get("tokens");
    if (t instanceof List) for (Object o : (List<?>) t) if (o instanceof String) tokens.add((String) o);
  }
  private synchronized void saveConfig() {
    Map<String, Object> c = new LinkedHashMap<String, Object>();
    c.put("lockedIp", lockedIp);
    c.put("lockedName", lockedName);
    c.put("pinSalt", pinSalt);
    c.put("pinHash", pinHash);
    synchronized (tokens) { c.put("tokens", new ArrayList<String>(tokens)); }
    pf.saveConfig(Json.str(c));
  }
  private static String sha256(String s) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] d = md.digest(s.getBytes(UTF8));
      return hex(d);
    } catch (Exception e) { throw new RuntimeException(e); }
  }
  private static String hex(byte[] d) {
    StringBuilder sb = new StringBuilder();
    for (byte b : d) sb.append(String.format("%02x", b & 0xff));
    return sb.toString();
  }
  private String randomHex(int n) { byte[] b = new byte[n]; rnd.nextBytes(b); return hex(b); }

  /* ======================= OSC ======================= */
  static byte[] oscStr(String s) {
    byte[] b = s.getBytes(UTF8);
    int len = b.length + 1;
    byte[] o = new byte[len + ((4 - len % 4) % 4)];
    System.arraycopy(b, 0, o, 0, b.length);
    return o;
  }
  static byte[] encode(String addr, Object... args) {
    StringBuilder tags = new StringBuilder(",");
    ByteArrayOutputStream data = new ByteArrayOutputStream();
    for (Object a : args) {
      if (a instanceof Integer) {
        tags.append('i');
        byte[] b = ByteBuffer.allocate(4).putInt((Integer) a).array();
        data.write(b, 0, 4);
      } else if (a instanceof Float) {
        tags.append('f');
        byte[] b = ByteBuffer.allocate(4).putFloat((Float) a).array();
        data.write(b, 0, 4);
      } else {
        tags.append('s');
        byte[] b = oscStr(String.valueOf(a));
        data.write(b, 0, b.length);
      }
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] a1 = oscStr(addr), a2 = oscStr(tags.toString()), a3 = data.toByteArray();
    out.write(a1, 0, a1.length);
    out.write(a2, 0, a2.length);
    out.write(a3, 0, a3.length);
    return out.toByteArray();
  }
  private static String readStr(byte[] b, int n, int[] off) {
    int e = off[0];
    while (e < n && b[e] != 0) e++;
    String s = new String(b, off[0], e - off[0], UTF8);
    int nx = e + 1;
    nx += (4 - nx % 4) % 4;
    off[0] = nx;
    return s;
  }
  static final class Msg { String addr; final List<Object> args = new ArrayList<Object>(); }
  static Msg decode(byte[] b, int n) {
    Msg m = new Msg();
    int[] off = {0};
    m.addr = readStr(b, n, off);
    if (off[0] >= n) return m;
    String tags = readStr(b, n, off);
    ByteBuffer bb = ByteBuffer.wrap(b, 0, n);
    for (int i = 1; i < tags.length(); i++) {
      char t = tags.charAt(i);
      if (t == 'i') { m.args.add(bb.getInt(off[0])); off[0] += 4; }
      else if (t == 'f') { m.args.add(bb.getFloat(off[0])); off[0] += 4; }
      else if (t == 's') { m.args.add(readStr(b, n, off)); }
      else if (t == 'b') {
        int len = bb.getInt(off[0]); off[0] += 4;
        m.args.add(Arrays.copyOfRange(b, off[0], off[0] + len));
        off[0] += len + ((4 - len % 4) % 4);
      } else break;
    }
    return m;
  }

  private void sendTo(String ip, String addr, Object... args) {
    try {
      byte[] b = encode(addr, args);
      udp.send(new DatagramPacket(b, b.length, InetAddress.getByName(ip), XR_PORT));
    } catch (Exception ignored) { }
  }
  private void send(String addr, Object... args) {
    Mixer m = mixer;
    if (m != null) sendTo(m.ip, addr, args);
  }

  /* ======================= network helpers ======================= */
  private static final class Lan { String address, netmask, broadcast; }
  private static List<Lan> lanAddresses() {
    List<Lan> out = new ArrayList<Lan>();
    try {
      Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
      while (en != null && en.hasMoreElements()) {
        NetworkInterface ni = en.nextElement();
        if (!ni.isUp() || ni.isLoopback()) continue;
        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
          InetAddress a = ia.getAddress();
          if (!(a instanceof Inet4Address)) continue;
          Lan l = new Lan();
          l.address = a.getHostAddress();
          int p = ia.getNetworkPrefixLength();
          long mask = p == 0 ? 0 : (0xffffffffL << (32 - p)) & 0xffffffffL;
          l.netmask = ((mask >> 24) & 255) + "." + ((mask >> 16) & 255) + "." + ((mask >> 8) & 255) + "." + (mask & 255);
          l.broadcast = ia.getBroadcast() != null ? ia.getBroadcast().getHostAddress() : null;
          out.add(l);
        }
      }
    } catch (Exception ignored) { }
    return out;
  }
  private List<String> broadcastTargets() {
    if (lockedIp != null) return Collections.singletonList(lockedIp);
    Set<String> t = new LinkedHashSet<String>();
    t.add("255.255.255.255");
    t.add("192.168.1.1");
    for (Lan l : lanAddresses()) if (l.broadcast != null) t.add(l.broadcast);
    if (manualIp != null) t.add(manualIp);
    return new ArrayList<String>(t);
  }
  private List<String> urls() {
    List<String> u = new ArrayList<String>();
    for (Lan l : lanAddresses()) u.add("http://" + l.address + ":" + HTTP_PORT);
    return u;
  }
  private void lookupMac(final String ip) {
    pool.execute(new Runnable() { public void run() {
      try {
        InputStream in = new java.io.FileInputStream("/proc/net/arp");
        String txt = new String(readAll(in), LATIN1);
        in.close();
        for (String line : txt.split("\n")) {
          String[] f = line.trim().split("\\s+");
          if (f.length >= 4 && f[0].equals(ip) && f[3].matches("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}") && !f[3].equals("00:00:00:00:00:00")) {
            Mixer m = mixer;
            if (m != null && m.ip.equals(ip)) { m.mac = f[3].toUpperCase(Locale.ROOT); broadcastStatus(); }
          }
        }
      } catch (Exception ignored) { /* not readable on newer Android — fine */ }
    }});
  }

  /* ======================= mixer protocol ======================= */
  private static String pad(int n) { return n < 10 ? "0" + n : String.valueOf(n); }
  private static List<String> fxPar(int f) {
    List<String> a = new ArrayList<String>();
    for (int p = 1; p <= 16; p++) a.add("/fx/" + f + "/par/" + pad(p));
    return a;
  }
  private static List<String> allQueryAddresses() {
    List<String> a = new ArrayList<String>();
    List<String> bases = new ArrayList<String>();
    for (int c = 1; c <= 16; c++) bases.add("/ch/" + pad(c));
    bases.add("/rtn/aux");
    for (String b : bases) {
      a.addAll(Arrays.asList(b + "/config/name", b + "/config/color", b + "/mix/fader", b + "/mix/on", b + "/mix/pan"));
      for (int i = 7; i <= 10; i++) a.add(b + "/mix/" + pad(i) + "/level");
      a.add(b + "/eq/on");
      for (int band = 1; band <= 4; band++) {
        a.add(b + "/eq/" + band + "/type"); a.add(b + "/eq/" + band + "/f");
        a.add(b + "/eq/" + band + "/g"); a.add(b + "/eq/" + band + "/q");
      }
    }
    for (int f = 1; f <= 4; f++) {
      a.add("/rtn/" + f + "/mix/fader"); a.add("/rtn/" + f + "/mix/on"); a.add("/fx/" + f + "/type");
      a.addAll(fxPar(f));
    }
    a.add("/lr/mix/fader"); a.add("/lr/mix/on");
    return a;
  }
  private void queryList(final List<String> list) {
    pool.execute(new Runnable() { public void run() {
      int i = 0;
      for (String a : list) {
        send(a);
        if (++i % 4 == 0) { try { Thread.sleep(5); } catch (InterruptedException e) { return; } }
      }
    }});
  }
  private Map<String, Object> mixerJson() {
    Mixer m = mixer;
    if (m == null) return null;
    Map<String, Object> o = new LinkedHashMap<String, Object>();
    o.put("ip", m.ip); o.put("name", m.name); o.put("model", m.model); o.put("fw", m.fw); o.put("mac", m.mac);
    return o;
  }
  private void broadcastStatus() {
    Map<String, Object> o = new LinkedHashMap<String, Object>();
    o.put("t", "status"); o.put("status", status); o.put("mixer", mixerJson()); o.put("locked", lockedIp);
    broadcast(o);
  }
  private void setStatus(String s) { status = s; broadcastStatus(); }

  private void onConnect() {
    Mixer m = mixer;
    pf.log("Connected to " + m.name + " (" + m.model + " " + m.fw + ") at " + m.ip);
    state.clear();
    setStatus("connected");
    send("/xremote");
    send("/meters", "/meters/1");
    queryList(allQueryAddresses());
    final String ip = m.ip;
    timer.schedule(new Runnable() { public void run() { lookupMac(ip); } }, 800, TimeUnit.MILLISECONDS);
  }

  private void onPacket(byte[] buf, int n, String from) {
    Msg m;
    try { m = decode(buf, n); } catch (RuntimeException e) { return; }
    if ("/xinfo".equals(m.addr)) {
      if (lockedIp != null && !from.equals(lockedIp)) return;
      if (!"connected".equals(status)) {
        Mixer x = new Mixer();
        x.ip = from;
        x.name = m.args.size() > 1 ? String.valueOf(m.args.get(1)) : "XR";
        x.model = m.args.size() > 2 ? String.valueOf(m.args.get(2)) : "XR";
        x.fw = m.args.size() > 3 ? String.valueOf(m.args.get(3)) : "";
        mixer = x;
        lastSeen = System.currentTimeMillis();
        onConnect();
      } else if (mixer != null && from.equals(mixer.ip)) lastSeen = System.currentTimeMillis();
      return;
    }
    Mixer mx = mixer;
    if (mx == null || !from.equals(mx.ip)) return;
    lastSeen = System.currentTimeMillis();
    if ("/meters/1".equals(m.addr)) {
      if (!m.args.isEmpty() && m.args.get(0) instanceof byte[]) {
        byte[] b = (byte[]) m.args.get(0);
        if (b.length >= 6) {
          ByteBuffer le = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
          int cnt = Math.min(le.getInt(0), (b.length - 4) / 2);
          double[] out = new double[Math.max(0, cnt)];
          for (int i = 0; i < cnt; i++) out[i] = Math.round(le.getShort(4 + i * 2) / 256.0 * 10) / 10.0;
          meters = out; metersDirty = true;
        }
      }
      return;
    }
    if (!m.args.isEmpty() && !(m.args.get(0) instanceof byte[])) {
      state.put(m.addr, m.args.get(0));
      Map<String, Object> o = new LinkedHashMap<String, Object>();
      o.put("t", "p"); o.put("a", m.addr); o.put("v", m.args.get(0));
      broadcast(o);
    }
  }

  /* ======================= SSE ======================= */
  private void broadcast(Map<String, Object> msg) {
    if (clients.isEmpty()) return;
    byte[] data = ("data: " + Json.str(msg) + "\n\n").getBytes(UTF8);
    writeAll(data);
  }
  private void writeAll(byte[] data) {
    for (Map.Entry<Integer, Socket> e : clients.entrySet()) {
      Socket s = e.getValue();
      try {
        synchronized (s) { OutputStream o = s.getOutputStream(); o.write(data); o.flush(); }
      } catch (IOException ex) {
        clients.remove(e.getKey());
        try { s.close(); } catch (IOException ignored) { }
      }
    }
  }
  private void kickAll() {
    for (Socket s : clients.values()) { try { s.close(); } catch (IOException ignored) { } }
    clients.clear();
  }

  /* ======================= lifecycle ======================= */
  public synchronized void start() throws IOException {
    if (running) return;
    udp = new DatagramSocket(null);
    udp.setReuseAddress(true);
    udp.bind(new InetSocketAddress(0));
    udp.setBroadcast(true);
    http = new ServerSocket();
    http.setReuseAddress(true);
    http.bind(new InetSocketAddress(HTTP_PORT));
    running = true;

    Thread rx = new Thread(new Runnable() { public void run() {
      byte[] buf = new byte[8192];
      while (running) {
        try {
          DatagramPacket p = new DatagramPacket(buf, buf.length);
          udp.receive(p);
          onPacket(p.getData(), p.getLength(), p.getAddress().getHostAddress());
        } catch (IOException e) { if (!running) return; }
      }
    }}, "xr-udp");
    rx.setDaemon(true);
    rx.start();

    Thread acc = new Thread(new Runnable() { public void run() {
      while (running) {
        try {
          final Socket s = http.accept();
          pool.execute(new Runnable() { public void run() { handle(s); } });
        } catch (IOException e) { if (!running) return; }
      }
    }}, "xr-http");
    acc.setDaemon(true);
    acc.start();

    timer.scheduleAtFixedRate(new Runnable() { public void run() {
      if (!"connected".equals(status)) for (String ip : broadcastTargets()) sendTo(ip, "/xinfo");
    }}, 0, 1500, TimeUnit.MILLISECONDS);
    timer.scheduleAtFixedRate(new Runnable() { public void run() {
      if (!"connected".equals(status)) return;
      send("/xinfo");
      send("/xremote");
      if (System.currentTimeMillis() - lastSeen > 10000) {
        pf.log("Lost connection to mixer - searching again");
        mixer = null;
        setStatus("searching");
      }
    }}, 3000, 3000, TimeUnit.MILLISECONDS);
    timer.scheduleAtFixedRate(new Runnable() { public void run() {
      if ("connected".equals(status)) send("/meters", "/meters/1");
    }}, 8000, 8000, TimeUnit.MILLISECONDS);
    timer.scheduleAtFixedRate(new Runnable() { public void run() {
      if (metersDirty && !clients.isEmpty()) {
        metersDirty = false;
        Map<String, Object> o = new LinkedHashMap<String, Object>();
        o.put("t", "m"); o.put("v", meters);
        broadcast(o);
      }
    }}, 66, 66, TimeUnit.MILLISECONDS);
    timer.scheduleAtFixedRate(new Runnable() { public void run() {
      writeAll(": ping\n\n".getBytes(UTF8));
    }}, 15, 15, TimeUnit.SECONDS);
    pf.log("XR-LITE bridge on port " + HTTP_PORT + (lockedIp != null ? " (fixed mixer " + lockedIp + ")" : ""));
  }

  public synchronized void stop() {
    running = false;
    kickAll();
    try { if (http != null) http.close(); } catch (IOException ignored) { }
    if (udp != null) udp.close();
    timer.shutdownNow();
    pool.shutdownNow();
  }

  /* ======================= HTTP ======================= */
  private static final Pattern ADDR_OK = Pattern.compile("^/(ch/(0[1-9]|1[0-6])|rtn/(aux|[1-4])|lr|fx/[1-4])/[a-z0-9/]+$");
  private static final Pattern IP_OK = Pattern.compile("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$");
  private static final Pattern FX_TYPE = Pattern.compile("^/fx/([1-4])/type$");

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] b = new byte[8192];
    int n;
    while ((n = in.read(b)) > 0) o.write(b, 0, n);
    return o.toByteArray();
  }
  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    int c;
    while ((c = in.read()) != -1) {
      if (c == '\n') break;
      if (c != '\r') o.write(c);
      if (o.size() > 8192) throw new IOException("line too long");
    }
    if (c == -1 && o.size() == 0) return null;
    return new String(o.toByteArray(), LATIN1);
  }
  private static String reason(int code) {
    switch (code) {
      case 200: return "OK"; case 204: return "No Content"; case 400: return "Bad Request";
      case 401: return "Unauthorized"; case 403: return "Forbidden"; case 404: return "Not Found";
      case 429: return "Too Many Requests"; default: return "Error";
    }
  }
  private static void respond(Socket s, int code, String type, byte[] body) throws IOException {
    OutputStream o = s.getOutputStream();
    String h = "HTTP/1.1 " + code + " " + reason(code) + "\r\n"
        + (type != null ? "Content-Type: " + type + "\r\n" : "")
        + "Content-Length: " + body.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
    o.write(h.getBytes(LATIN1));
    o.write(body);
    o.flush();
    s.close();
  }
  private static void json(Socket s, int code, Object obj) throws IOException {
    respond(s, code, "application/json; charset=utf-8", Json.str(obj).getBytes(UTF8));
  }
  private static Map<String, Object> map(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<String, Object>();
    for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }

  private Map<String, Object> snapshot() {
    return map("status", status, "mixer", mixerJson(), "state", new HashMap<String, Object>(state),
        "urls", urls(), "locked", lockedIp, "pinSet", pinHash != null);
  }
  private Map<String, Object> settings() {
    List<Object> lan = new ArrayList<Object>();
    for (Lan l : lanAddresses()) lan.add(map("address", l.address, "netmask", l.netmask));
    return map("locked", lockedIp, "lockedName", lockedName, "pinSet", pinHash != null, "mixer", mixerJson(),
        "status", status, "lan", lan, "urls", urls());
  }
  private boolean authed(Map<String, String> headers, Map<String, String> query) {
    if (pinHash == null) return true;
    String t = headers.get("x-token");
    if (t == null || t.length() == 0) t = query.get("t");
    return t != null && t.length() > 0 && tokens.contains(t);
  }
  private String newToken() {
    String t = randomHex(18);
    synchronized (tokens) {
      tokens.add(t);
      while (tokens.size() > 60) tokens.remove(0);
    }
    saveConfig();
    return t;
  }

  private void handle(Socket s) {
    try {
      s.setSoTimeout(15000);
      InputStream in = new BufferedInputStream(s.getInputStream());
      String line = readLine(in);
      if (line == null) { s.close(); return; }
      String[] parts = line.split(" ");
      if (parts.length < 2) { s.close(); return; }
      String method = parts[0];
      String target = parts[1];
      Map<String, String> headers = new HashMap<String, String>();
      String h;
      while ((h = readLine(in)) != null && h.length() > 0) {
        int c = h.indexOf(':');
        if (c > 0) headers.put(h.substring(0, c).trim().toLowerCase(Locale.ROOT), h.substring(c + 1).trim());
      }
      int cl = 0;
      try { cl = Integer.parseInt(headers.containsKey("content-length") ? headers.get("content-length") : "0"); } catch (NumberFormatException ignored) { }
      if (cl > 200000) { s.close(); return; }
      byte[] body = new byte[Math.max(0, cl)];
      int got = 0;
      while (got < cl) { int n = in.read(body, got, cl - got); if (n < 0) break; got += n; }
      String path = target;
      Map<String, String> query = new HashMap<String, String>();
      int q = target.indexOf('?');
      if (q >= 0) {
        path = target.substring(0, q);
        for (String kv : target.substring(q + 1).split("&")) {
          int e = kv.indexOf('=');
          if (e > 0) query.put(URLDecoder.decode(kv.substring(0, e), "UTF-8"), URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
        }
      }
      route(s, method, path, headers, query, new String(body, UTF8));
    } catch (Exception e) {
      try { s.close(); } catch (IOException ignored) { }
    }
  }

  private void route(Socket s, String method, String path, Map<String, String> headers, Map<String, String> query, String body) throws IOException {
    if (path.startsWith("/api/")) {
      if ("POST".equals(method) && "/api/login".equals(path)) {
        Map<String, Object> b = Json.obj(body);
        if (pinHash == null) { json(s, 200, map("token", "")); return; }
        long now = System.currentTimeMillis();
        if (now < lockUntil) { json(s, 429, map("error", "wait", "wait", (lockUntil - now + 999) / 1000)); return; }
        String pin = b.get("pin") == null ? "" : String.valueOf(b.get("pin"));
        if (sha256(pinSalt + ":" + pin).equals(pinHash)) {
          failures = 0;
          pf.log("Device unlocked with PIN");
          json(s, 200, map("token", newToken()));
        } else {
          if (++failures >= 5) { lockUntil = now + 30000; failures = 0; }
          json(s, 403, map("error", "wrong"));
        }
        return;
      }
      if (!authed(headers, query)) { json(s, 401, map("auth", true)); return; }

      if ("/api/state".equals(path)) { json(s, 200, snapshot()); return; }
      if ("/api/events".equals(path)) {
        int id;
        synchronized (this) { id = nextId++; }
        s.setSoTimeout(0);
        Map<String, Object> hello = snapshot();
        hello.put("t", "hello");
        hello.put("id", id);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\nConnection: keep-alive\r\n\r\n";
        byte[] first = (head + "retry: 1500\n\ndata: " + Json.str(hello) + "\n\n").getBytes(UTF8);
        synchronized (s) { s.getOutputStream().write(first); s.getOutputStream().flush(); }
        clients.put(id, s);
        return; // socket stays open
      }
      if ("POST".equals(method) && "/api/set".equals(path)) {
        Map<String, Object> b = Json.obj(body);
        Object items = b.get("items");
        Set<Integer> requery = new LinkedHashSet<Integer>();
        if (items instanceof List) {
          int count = 0;
          for (Object o : (List<?>) items) {
            if (!(o instanceof Map) || ++count > 300) continue;
            Map<?, ?> it = (Map<?, ?>) o;
            Object a0 = it.get("a");
            if (!(a0 instanceof String) || !ADDR_OK.matcher((String) a0).matches()) continue;
            String a = (String) a0;
            Object v = it.get("v");
            String type = it.get("type") instanceof String ? (String) it.get("type") : "f";
            Object arg;
            if ("i".equals(type)) arg = (int) Math.round(v instanceof Number ? ((Number) v).doubleValue() : 0);
            else if ("s".equals(type)) { String str = String.valueOf(v); arg = str.length() > 12 ? str.substring(0, 12) : str; }
            else { double d = v instanceof Number ? ((Number) v).doubleValue() : 0; arg = (float) Math.max(0, Math.min(1, d)); }
            send(a, arg);
            state.put(a, arg);
            Matcher fm = FX_TYPE.matcher(a);
            if (fm.matches()) requery.add(Integer.parseInt(fm.group(1)));
            broadcast(map("t", "p", "a", a, "v", arg, "src", b.get("src")));
          }
        }
        for (final Integer f : requery) {
          timer.schedule(new Runnable() { public void run() {
            List<String> l = new ArrayList<String>();
            l.add("/fx/" + f + "/type");
            l.addAll(fxPar(f));
            queryList(l);
          }}, 250, TimeUnit.MILLISECONDS);
        }
        respond(s, 204, null, new byte[0]);
        return;
      }
      if ("/api/settings".equals(path) && "GET".equals(method)) { json(s, 200, settings()); return; }
      if ("/api/settings".equals(path) && "POST".equals(method)) {
        Map<String, Object> b = Json.obj(body);
        String token = null;
        if (b.containsKey("lock")) {
          Object l = b.get("lock");
          if (l == null || Boolean.FALSE.equals(l)) { lockedIp = null; lockedName = null; pf.log("Fixed connection removed"); }
          else {
            Mixer m = mixer;
            String ip = Boolean.TRUE.equals(l) ? (m != null ? m.ip : "") : String.valueOf(l).trim();
            if (!IP_OK.matcher(ip).matches()) { json(s, 400, map("error", "bad ip")); return; }
            lockedIp = ip;
            lockedName = (m != null && m.ip.equals(ip)) ? m.name : null;
            pf.log("Fixed connection set to " + ip);
            if (m == null || !m.ip.equals(ip)) { mixer = null; setStatus("searching"); }
          }
        }
        boolean pinChanged = false;
        if (b.containsKey("pin")) {
          String pin = b.get("pin") == null ? "" : String.valueOf(b.get("pin"));
          if (pin.length() == 0) { pinHash = null; pinSalt = null; tokens.clear(); }
          else {
            if (!pin.matches("^\\d{4,8}$")) { json(s, 400, map("error", "pin must be 4-8 digits")); return; }
            pinSalt = randomHex(8);
            pinHash = sha256(pinSalt + ":" + pin);
            tokens.clear();
            token = newToken();
          }
          pinChanged = true;
        }
        saveConfig();
        Map<String, Object> res = settings();
        res.put("token", token);
        json(s, 200, res);
        if (pinChanged) timer.schedule(new Runnable() { public void run() { kickAll(); } }, 150, TimeUnit.MILLISECONDS);
        else broadcastStatus();
        return;
      }
      if ("POST".equals(method) && "/api/connect".equals(path)) {
        Map<String, Object> b = Json.obj(body);
        String ip = b.get("ip") == null ? "" : String.valueOf(b.get("ip")).trim();
        if (!IP_OK.matcher(ip).matches()) { json(s, 400, map("error", "bad ip")); return; }
        manualIp = ip; mixer = null; setStatus("searching");
        sendTo(ip, "/xinfo");
        respond(s, 204, null, new byte[0]);
        return;
      }
      if ("POST".equals(method) && "/api/refresh".equals(path)) {
        if ("connected".equals(status)) queryList(allQueryAddresses());
        respond(s, 204, null, new byte[0]);
        return;
      }
      json(s, 404, map("error", "not found"));
      return;
    }
    // static files from assets/www
    String p = path.equals("/") ? "/index.html" : URLDecoder.decode(path, "UTF-8");
    if (p.contains("..")) { respond(s, 403, "text/plain", new byte[0]); return; }
    try {
      InputStream in = pf.openAsset("www" + p);
      byte[] data = readAll(in);
      in.close();
      respond(s, 200, mime(p), data);
    } catch (IOException e) {
      respond(s, 404, "text/plain", "not found".getBytes(UTF8));
    }
  }
  private static String mime(String p) {
    if (p.endsWith(".html")) return "text/html; charset=utf-8";
    if (p.endsWith(".js")) return "text/javascript";
    if (p.endsWith(".css")) return "text/css";
    if (p.endsWith(".png")) return "image/png";
    if (p.endsWith(".svg")) return "image/svg+xml";
    if (p.endsWith(".json")) return "application/json";
    return "application/octet-stream";
  }
}
