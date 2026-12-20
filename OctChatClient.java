// OctChat Java GUI 客户端（协议 0.28）
// 单文件、无第三方依赖。JDK 11+ 编译运行：
//   javac -encoding UTF-8 OctChatClient.java
//   java OctChatClient
// 自检（不开窗口，直连服务器跑一遍新协议）：
//   java OctChatClient --selftest 192.168.1.163 7777
//
// 相对 0.26.3 增加：
//  - 头像：avatar.set / avatar.get / friend.avatar，presence 只带版本号，按需拉图
//  - 昵称：name.set 改自己的名字，friend.name 广播（跳过自己）
//  - 已读回执：msg.read 上报 + 对端回执，welcome 里回填 reads 游标
//  - 撤回：msg.delete / msg.deleted，双方和多端同步
//  - 引用回复：reply_to / reply_name / reply_excerpt 原样透传
//  - 多端同步水位：sync_since 落本地配置，重连只补增量
import javax.imageio.ImageIO;
import javax.net.ssl.*;
import javax.swing.*;
import javax.swing.text.DefaultCaret;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public class OctChatClient {

    /** 本客户端对齐的协议版本（用于窗口标题和日志）。 */
    static final String PROTO = "0.28";
    /** 服务端限制：头像 base64 不超过 400KB。 */
    static final int MAX_AVATAR_BASE64 = 400 * 1024;
    static final SecureRandom RND = new SecureRandom();

    // ==================== 极简 JSON ====================
    static class Json {
        @SuppressWarnings("unchecked")
        static Map<String, Object> parse(String s) {
            return (Map<String, Object>) new P(s.toCharArray(), new int[]{0}).val();
        }

        static String write(Map<String, Object> m) {
            StringBuilder sb = new StringBuilder();
            w(m, sb);
            return sb.toString();
        }

        static void w(Object v, StringBuilder sb) {
            if (v == null) {
                sb.append("null");
            } else if (v instanceof String) {
                str((String) v, sb);
            } else if (v instanceof Number || v instanceof Boolean) {
                sb.append(v);
            } else if (v instanceof Map) {
                sb.append('{');
                boolean f = true;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                    if (!f) sb.append(',');
                    f = false;
                    str(String.valueOf(e.getKey()), sb);
                    sb.append(':');
                    w(e.getValue(), sb);
                }
                sb.append('}');
            } else if (v instanceof List) {
                sb.append('[');
                boolean f = true;
                for (Object o : (List<?>) v) {
                    if (!f) sb.append(',');
                    f = false;
                    w(o, sb);
                }
                sb.append(']');
            }
        }

        static void str(String s, StringBuilder sb) {
            sb.append('"');
            for (char c : s.toCharArray()) {
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                        else sb.append(c);
                }
            }
            sb.append('"');
        }

        static class P {
            char[] a;
            int[] i;

            P(char[] a, int[] i) { this.a = a; this.i = i; }

            Object val() {
                skip();
                char c = a[i[0]];
                if (c == '{') {
                    Map<String, Object> m = new LinkedHashMap<>();
                    i[0]++; skip();
                    if (a[i[0]] == '}') { i[0]++; return m; }
                    while (true) {
                        skip();
                        String k = (String) val();
                        skip(); i[0]++; // ':'
                        m.put(k, val());
                        skip();
                        char d = a[i[0]]; i[0]++;
                        if (d == '}') return m;
                    }
                } else if (c == '[') {
                    List<Object> l = new ArrayList<>();
                    i[0]++; skip();
                    if (a[i[0]] == ']') { i[0]++; return l; }
                    while (true) {
                        l.add(val());
                        skip();
                        char d = a[i[0]]; i[0]++;
                        if (d == ']') return l;
                    }
                } else if (c == '"') {
                    StringBuilder sb = new StringBuilder();
                    i[0]++;
                    while (a[i[0]] != '"') {
                        if (a[i[0]] == '\\') {
                            i[0]++;
                            char e = a[i[0]++];
                            switch (e) {
                                case 'n': sb.append('\n'); break;
                                case 'r': sb.append('\r'); break;
                                case 't': sb.append('\t'); break;
                                case 'b': sb.append('\b'); break;
                                case 'f': sb.append('\f'); break;
                                case 'u':
                                    sb.append((char) Integer.parseInt(new String(a, i[0], 4), 16));
                                    i[0] += 4;
                                    break;
                                default: sb.append(e);
                            }
                        } else sb.append(a[i[0]++]);
                    }
                    i[0]++;
                    return sb.toString();
                } else if (c == 't') { i[0] += 4; return Boolean.TRUE; }
                else if (c == 'f') { i[0] += 5; return Boolean.FALSE; }
                else if (c == 'n') { i[0] += 4; return null; }
                else {
                    int s = i[0];
                    while (i[0] < a.length && ",]} \t\r\n".indexOf(a[i[0]]) < 0) i[0]++;
                    String n = new String(a, s, i[0] - s);
                    return n.contains(".") || n.contains("e") ? (Object) Double.parseDouble(n)
                            : (Object) Long.parseLong(n);
                }
            }

            void skip() {
                while (i[0] < a.length && Character.isWhitespace(a[i[0]])) i[0]++;
            }
        }
    }

    // ==================== 数据模型 ====================
    /** 一条消息。撤回后就地打标记，列表里显示成「已撤回」而不是消失。 */
    static final class Msg {
        String msgId;
        String from;
        String name;
        String text;
        String replyTo;
        String replyName;
        String replyExcerpt;
        long at;
        long seq;
        boolean own;
        boolean deleted;
        boolean queued;

        Msg(String msgId, String from, String name, String text, long at, long seq, boolean own) {
            this.msgId = msgId == null ? "" : msgId;
            this.from = from == null ? "" : from;
            this.name = name == null ? "" : name;
            this.text = text == null ? "" : text;
            this.at = at;
            this.seq = seq;
            this.own = own;
        }
    }

    /** 一个会话（私聊或群聊），消息按到达顺序排列。 */
    static final class Conv {
        final String key;
        final boolean group;
        final String id;
        String title;
        final List<Msg> msgs = new ArrayList<>();
        final Set<String> msgIds = new HashSet<>();
        int unread;
        /** 别人读到了哪条（按 seq），自己的消息 <= 这个值就算已读。 */
        long peerReadUpto;
        /** 自己读到了哪条。 */
        long myReadUpto;

        Conv(boolean group, String id, String title) {
            this.group = group;
            this.id = id == null ? "" : id;
            this.key = (group ? "g:" : "u:") + this.id;
            this.title = title == null ? "" : title;
        }

        Msg byId(String msgId) {
            for (Msg m : msgs) if (m.msgId.equals(msgId)) return m;
            return null;
        }

        long maxIncomingSeq() {
            long max = 0;
            for (Msg m : msgs) if (!m.own && m.seq > max) max = m.seq;
            return max;
        }

        Msg last() {
            return msgs.isEmpty() ? null : msgs.get(msgs.size() - 1);
        }
    }

    // ==================== 运行时状态 ====================
    static volatile SSLSocket sock;
    static BufferedReader in;
    static PrintWriter out;
    static String serverToken = "";
    static final Set<String> trustedFingerprints = Collections.synchronizedSet(new HashSet<>());
    static String myUid = "", myName = "", sessionToken = "", myAvatarVer = "";
    static final Map<String, Map<String, Object>> onlineUsers = new LinkedHashMap<>();
    static List<Map<String, Object>> myGroups = new ArrayList<>();
    static final Set<String> friends = new LinkedHashSet<>();
    static List<Map<String, Object>> friendReqs = new ArrayList<>();
    static final Map<String, Conv> convs = new LinkedHashMap<>();
    /** 自己发出去、还没收到 ack 的消息：msg_id -> Msg。 */
    static final Map<String, Msg> pendingOwn = new HashMap<>();

    // 头像：服务端只推版本号，图按需拉一次放在内存里。
    static final Map<String, String> avatarVer = new HashMap<>();
    static final Map<String, ImageIcon> avatarImg = new HashMap<>();
    static final Set<String> avatarAsked = new HashSet<>();

    static Conv conv(boolean group, String id, String title) {
        String key = (group ? "g:" : "u:") + id;
        Conv c = convs.get(key);
        if (c == null) {
            c = new Conv(group, id, title);
            convs.put(key, c);
        } else if (title != null && !title.isEmpty()) {
            c.title = title;
        }
        return c;
    }

    static String displayName(String uid, String fallback) {
        Map<String, Object> u = onlineUsers.get(uid);
        if (u != null && !str(u.get("name")).isEmpty()) return str(u.get("name"));
        if (uid.equals(myUid)) return myName.isEmpty() ? myUid : myName;
        return fallback == null || fallback.isEmpty() ? uid : fallback;
    }

    // ==================== 本地配置 ====================
    static final Properties conf = new Properties();
    static Path confPath() {
        return Paths.get(System.getProperty("user.home"), ".octchat-java.properties");
    }

    static void loadConf() {
        try {
            Path p = confPath();
            if (Files.exists(p)) try (Reader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                conf.load(r);
            }
        } catch (Exception ignored) { }
    }

    static void saveConf() {
        try (Writer w = Files.newBufferedWriter(confPath(), StandardCharsets.UTF_8)) {
            conf.store(w, "OctChat Java client");
        } catch (Exception ignored) { }
    }

    static long syncSince() {
        try { return Long.parseLong(conf.getProperty("sync.since", "0")); } catch (Exception e) { return 0; }
    }

    static void bumpSyncSince(long ms) {
        if (ms <= syncSince()) return;
        conf.setProperty("sync.since", Long.toString(ms));
        saveConf();
    }


    // ==================== 连接层 ====================
    /** 自检模式：不弹证书确认框，直接信任。 */
    static volatile boolean autoTrust = false;
    static boolean DEBUG_PEER = false;
    static volatile Consumer<Map<String, Object>> frameTap;

    static String sha256Fingerprint(byte[] der) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(der);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02X:", b));
        return sb.substring(0, sb.length() - 1);
    }

    static SSLSocketFactory trustAllFactory() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        TrustManager[] tm = {new X509TrustManager() {
            public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
            public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
            public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                return new java.security.cert.X509Certificate[0];
            }
        }};
        ctx.init(null, tm, new SecureRandom());
        return ctx.getSocketFactory();
    }

    static void connect(String host, int port) throws Exception {
        SSLSocketFactory f = trustAllFactory();
        SSLSocket s = (SSLSocket) (host.equals("localhost") || host.equals("127.0.0.1")
                ? f.createSocket(host, port) : f.createSocket());
        if (!(host.equals("localhost") || host.equals("127.0.0.1"))) {
            s.connect(new java.net.InetSocketAddress(host, port), 8000);
        }
        s.setSoTimeout(0);
        s.startHandshake();
        java.security.cert.Certificate[] chain = s.getSession().getPeerCertificates();
        String fp = sha256Fingerprint(chain[0].getEncoded());
        if (!trustedFingerprints.contains(fp)) {
            boolean ok;
            if (autoTrust || GraphicsEnvironment.isHeadless()) {
                ok = autoTrust;
            } else {
                final String ffp = fp;
                final boolean[] res = {false};
                SwingUtilities.invokeAndWait(() -> {
                    int r = JOptionPane.showConfirmDialog(frame,
                            "服务器证书指纹 SHA-256：\n" + ffp + "\n\n是否信任此服务器？确认后本会话固定该指纹。",
                            "信任服务器证书", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                    res[0] = r == JOptionPane.YES_OPTION;
                });
                ok = res[0];
            }
            if (!ok) {
                s.close();
                throw new IOException("用户拒绝服务器证书");
            }
            trustedFingerprints.add(fp);
        }
        sock = s;
        in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8), 2 * 1024 * 1024);
        out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
        new Thread(OctChatClient::readLoop, "reader").start();
        // 保活：服务端 90s 空闲断开，这边 25s 一帧 ping。
        Thread ka = new Thread(() -> {
            while (sock == s) {
                try { Thread.sleep(25000); } catch (Exception ignored) { return; }
                sendFrame("ping", null);
            }
        }, "keepalive");
        ka.setDaemon(true);
        ka.start();
    }

    static synchronized void sendRaw(String line) throws IOException {
        if (out == null) throw new IOException("未连接");
        out.println(line);
        if (out.checkError()) throw new IOException("发送失败");
    }

    static int cidGen = 1;

    static String nextCid() { return "c" + (cidGen++); }

    static void sendFrame(String t, Map<String, Object> extra) {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("t", t);
            if (extra != null) m.putAll(extra);
            sendRaw(Json.write(m));
        } catch (Exception e) {
            log("发送失败：" + e.getMessage());
        }
    }

    static void readLoop() {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty()) continue;
                final Map<String, Object> m = Json.parse(line);
                Consumer<Map<String, Object>> tap = frameTap;
                if (tap != null) tap.accept(m);
                SwingUtilities.invokeLater(() -> handle(m));
            }
        } catch (Exception ignored) { }
        SwingUtilities.invokeLater(() -> {
            log("连接已断开");
            sock = null;
            out = null;
            in = null;
            setConnected(false);
        });
    }

    // ==================== RPC ====================
    static class Waiter { Map<String, Object> result; }

    static final Map<String, Waiter> waiters = Collections.synchronizedMap(new HashMap<>());

    static Map<String, Object> rpc(String t, Map<String, Object> extra, long timeoutMs) {
        String cid = nextCid();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", t);
        if (extra != null) m.putAll(extra);
        m.put("cid", cid);
        Waiter w = new Waiter();
        waiters.put(cid, w);
        try {
            sendRaw(Json.write(m));
            synchronized (w) { w.wait(timeoutMs); }
        } catch (Exception e) {
            log("请求失败：" + e.getMessage());
            return null;
        } finally {
            waiters.remove(cid);
        }
        Map<String, Object> r = w.result;
        if (r != null && "error".equals(str(r.get("t")))) {
            log("错误：" + str(r.get("error")));
            return null;
        }
        return r;
    }

    // ==================== 头像 ====================
    static ImageIcon avatarOf(String uid) {
        if (uid == null) return null;
        return avatarImg.get(uid.trim());
    }

    /** 服务端推来的版本号和本地缓存不一致时，才发一次 avatar.get。 */
    static void pullAvatar(String uid, String version) {
        String key = uid == null ? "" : uid.trim();
        if (key.isEmpty()) return;
        String ver = version == null ? "" : version.trim();
        avatarVer.put(key, ver);
        if (ver.isEmpty()) {
            avatarImg.remove(key);
            return;
        }
        if (avatarImg.containsKey(key) && ver.equals(avatarVer.get(key))) return;
        String tag = key + "@" + ver;
        if (avatarAsked.contains(tag)) return;
        avatarAsked.add(tag);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("uid", key);
        sendFrame("avatar.get", req);
    }

    static void pullAvatars(List<?> users) {
        if (users == null) return;
        for (Object o : users) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> u = (Map<?, ?>) o;
            String uid = str(u.get("uid"));
            String ver = str(u.get("avatar"));
            if (!uid.isEmpty() && !ver.isEmpty()) pullAvatar(uid, ver);
        }
    }

    static ImageIcon decodeAvatar(String b64) {
        if (b64 == null || b64.isEmpty()) return null;
        try {
            byte[] raw = Base64.getDecoder().decode(b64);
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(raw));
            if (img == null) return null;
            return new ImageIcon(img);
        } catch (Exception e) {
            return null;
        }
    }

    /** 选一张图，压成 128px 正方形 PNG 再传（服务端限制 400KB base64）。 */
    static byte[] toAvatarPng(BufferedImage src) {
        int side = Math.min(src.getWidth(), src.getHeight());
        int x = (src.getWidth() - side) / 2;
        int y = (src.getHeight() - side) / 2;
        BufferedImage out = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, 128, 128, x, y, x + side, y + side, null);
        } finally {
            g.dispose();
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(out, "png", bos);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    static void uploadAvatar(File file) {
        new Thread(() -> {
            try {
                BufferedImage src = ImageIO.read(file);
                if (src == null) {
                    log("这个文件不是图片");
                    return;
                }
                byte[] png = toAvatarPng(src);
                if (png == null) {
                    log("头像压缩失败");
                    return;
                }
                String b64 = Base64.getEncoder().encodeToString(png);
                if (b64.length() > MAX_AVATAR_BASE64) {
                    log("头像太大，换一张小一点的图");
                    return;
                }
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("mime", "image/png");
                req.put("bin", b64);
                Map<String, Object> r = rpc("avatar.set", req, 15000);
                if (r == null) return;
                myAvatarVer = str(r.get("avatar"));
                avatarVer.put(myUid, myAvatarVer);
                avatarImg.put(myUid, new ImageIcon(ImageIO.read(new ByteArrayInputStream(png))));
                log("头像已更新（版本 " + myAvatarVer + "）");
                refreshAll();
            } catch (Exception e) {
                log("头像上传失败：" + e.getMessage());
            }
        }, "avatar").start();
    }

    // ==================== 消息动作 ====================
    static void sendText(boolean group, String id, String text, Msg reply) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) return;
        String msgId = "j" + Long.toHexString(System.currentTimeMillis()) + Integer.toHexString(RND.nextInt(0xFFFF));
        long at = System.currentTimeMillis();
        Msg m = new Msg(msgId, myUid, myName, trimmed, at, at, true);
        if (reply != null) {
            m.replyTo = reply.msgId;
            m.replyName = reply.own ? (myName.isEmpty() ? myUid : myName) : reply.name;
            m.replyExcerpt = excerpt(reply);
        }
        Map<String, Object> req = new LinkedHashMap<>();
        if (group) req.put("group", id); else req.put("to", id);
        req.put("text", trimmed);
        req.put("msg_id", msgId);
        req.put("seq", at);
        if (m.replyTo != null && !m.replyTo.isEmpty()) {
            req.put("reply_to", m.replyTo);
            req.put("reply_name", m.replyName);
            req.put("reply_excerpt", m.replyExcerpt);
        }
        sendFrame(group ? "group.send" : "dm", req);

        Conv c = conv(group, id, null);
        if (c.msgIds.add(msgId)) {
            c.msgs.add(m);
            pendingOwn.put(msgId, m);
        }
        bumpSyncSince(at);
        refreshMessages();
        refreshConvList();
    }

    static String excerpt(Msg m) {
        if (m.deleted) return "已撤回";
        String t = m.text == null ? "" : m.text.replace('\n', ' ');
        return t.length() > 60 ? t.substring(0, 60) + "…" : t;
    }

    /** 把「我读到哪条」报给服务端：单调递增，服务端据此清离线队列并转回执。 */
    static void markRead(Conv c) {
        if (c == null || sock == null) return;
        long upto = c.maxIncomingSeq();
        if (upto <= c.myReadUpto) return;
        c.myReadUpto = upto;
        Map<String, Object> req = new LinkedHashMap<>();
        if (c.group) req.put("group", c.id); else req.put("to", c.id);
        req.put("upto_seq", upto);
        sendFrame("msg.read", req);
    }

    static void recall(Msg m, Conv c) {
        if (m == null || !m.own) {
            log("只能撤回自己的消息");
            return;
        }
        if (m.deleted) return;
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("msg_id", m.msgId);
        Map<String, Object> r = rpc("msg.delete", req, 10000);
        if (r != null) {
            m.deleted = true;
            m.text = "";
            refreshMessages();
            refreshConvList();
        }
    }

    static void renameSelf(String name) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("name", name);
        Map<String, Object> r = rpc("name.set", req, 10000);
        if (r != null) {
            myName = str(r.get("name"));
            log("昵称已改为：" + myName);
            refreshAll();
            if (frame != null) frame.setTitle(title());
        }
    }

    static String title() {
        if (sock == null) return "OctChat Java 客户端（协议 " + PROTO + "） - 未连接";
        return "OctChat Java 客户端（协议 " + PROTO + "） - " + myName + " (" + myUid + ")";
    }


    // ==================== 收帧处理 ====================
    @SuppressWarnings("unchecked")
    static void handle(Map<String, Object> m) {
        String t = str(m.get("t"));
        // 带 cid 的帧先交给等待中的 rpc，再按类型走业务逻辑。
        if (m.get("cid") != null) {
            Waiter w = waiters.remove(str(m.get("cid")));
            if (w != null) synchronized (w) {
                w.result = m;
                w.notifyAll();
            }
        }
        switch (t) {
            case "ping":
                sendFrame("pong", null);
                return;
            case "pong":
                return;
            case "welcome": {
                Map<String, Object> self = obj(m.get("self"));
                myUid = str(self.get("uid"));
                myName = str(self.get("name"));
                myAvatarVer = str(self.get("avatar"));
                sessionToken = str(m.get("session_token"));
                conf.setProperty("session", sessionToken);
                conf.setProperty("username", str(m.get("username")));
                saveConf();
                onlineUsers.clear();
                for (Object o : arr(m.get("users"))) {
                    Map<String, Object> u = obj(o);
                    onlineUsers.put(str(u.get("uid")), u);
                }
                myGroups = new ArrayList<>();
                for (Object o : arr(m.get("groups"))) myGroups.add(obj(o));
                friends.clear();
                for (Object o : arr(m.get("friends"))) friends.add(str(o));
                friendReqs = new ArrayList<>();
                for (Object o : arr(m.get("friend_requests"))) friendReqs.add(obj(o));

                // 头像：先把自己那份拿下来，再按版本号拉别人的。
                avatarVer.clear();
                avatarImg.clear();
                avatarAsked.clear();
                if (!myAvatarVer.isEmpty()) pullAvatar(myUid, myAvatarVer);
                pullAvatars(arr(m.get("users")));
                pullAvatars(arr(m.get("friend_requests")));

                // 已读游标：dm 时 peer 是对端；group 时 group 是群号。
                for (Object o : arr(m.get("reads"))) {
                    Map<String, Object> r = obj(o);
                    String scope = str(r.get("scope"));
                    String by = str(r.get("by"));
                    long upto = num(r.get("upto_seq"));
                    if ("group".equals(scope)) {
                        Conv c = conv(true, str(r.get("group")), null);
                        if (by.equals(myUid)) c.myReadUpto = Math.max(c.myReadUpto, upto);
                        else c.peerReadUpto = Math.max(c.peerReadUpto, upto);
                    } else {
                        Conv c = conv(false, str(r.get("peer")), null);
                        if (by.equals(myUid)) c.myReadUpto = Math.max(c.myReadUpto, upto);
                        else c.peerReadUpto = Math.max(c.peerReadUpto, upto);
                    }
                }

                setConnected(true);
                log("已登录：" + myName + " (" + myUid + ")，在线 " + onlineUsers.size()
                        + " 人，协议 " + PROTO);
                refreshAll();
                if (frame != null) frame.setTitle(title());
                return;
            }
            case "presence": {
                onlineUsers.clear();
                for (Object o : arr(m.get("users"))) {
                    Map<String, Object> u = obj(o);
                    onlineUsers.put(str(u.get("uid")), u);
                }
                pullAvatars(arr(m.get("users")));
                refreshAll();
                return;
            }
            case "groups": {
                myGroups = new ArrayList<>();
                for (Object o : arr(m.get("groups"))) myGroups.add(obj(o));
                for (Map<String, Object> g : myGroups) conv(true, str(g.get("id")), str(g.get("name")));
                refreshAll();
                return;
            }
            case "group.created":
            case "group_info": {
                Map<String, Object> gi = obj(m.get("group_info"));
                if (gi != null) {
                    conv(true, str(gi.get("id")), str(gi.get("name")));
                    log("群 " + str(gi.get("name")) + "（" + str(gi.get("id")) + "）成员 " + gi.get("members"));
                }
                refreshAll();
                return;
            }
            case "dm":
            case "group": {
                boolean isGroup = "group".equals(t);
                Map<String, Object> gi = obj(m.get("group_info"));
                if (isGroup && gi != null) { // 成员变化推送
                    conv(true, str(gi.get("id")), str(gi.get("name")));
                    log("群成员变化：" + str(gi.get("name")) + " 成员数 " + gi.get("members"));
                    refreshAll();
                    return;
                }
                String msgId = str(m.get("msg_id"));
                String from = str(m.get("from"));
                String name = str(m.get("name"));
                long at = num(m.get("at"));
                if (at <= 0) at = num(m.get("seq"));
                if (at <= 0) at = System.currentTimeMillis();
                boolean queued = Boolean.TRUE.equals(m.get("queued")) || "true".equals(str(m.get("queued")));
                String peer = isGroup ? str(m.get("group")) : from;

                Conv c = conv(isGroup, peer, isGroup ? null : (from.equals(myUid) ? myName : name));
                if (!msgId.isEmpty() && !c.msgIds.add(msgId)) {
                    // 回放/补发重复：确认掉就行，不重复上屏。
                    if (m.get("offline_id") != null) ackOffline(m);
                    return;
                }
                Msg msg = new Msg(msgId, from, name, str(m.get("text")), at, num(m.get("seq")), from.equals(myUid));
                msg.queued = queued;
                msg.replyTo = str(m.get("reply_to"));
                msg.replyName = str(m.get("reply_name"));
                msg.replyExcerpt = str(m.get("reply_excerpt"));
                c.msgs.add(msg);
                bumpSyncSince(at);

                boolean active = c.key.equals(currentConvKey);
                if (!msg.own && !active) c.unread++;
                if (active) markRead(c);
                refreshMessages();
                refreshConvList();
                if (!active && !msg.own) log("新消息 ← " + displayName(from, name) + "：" + shortText(msg));
                if (m.get("offline_id") != null) ackOffline(m);
                return;
            }
            case "ack": {
                String msgId = str(m.get("msg_id"));
                Msg own = msgId.isEmpty() ? null : pendingOwn.remove(msgId);
                if (own != null) {
                    own.queued = Boolean.TRUE.equals(m.get("queued")) || "true".equals(str(m.get("queued")));
                    if (num(m.get("seq")) > 0) own.seq = num(m.get("seq"));
                    refreshMessages();
                }
                log("ack" + (m.get("cid") != null ? " cid=" + m.get("cid") : "")
                        + (own != null && own.queued ? "（对方离线，已入队列）" : "（已送达）"));
                if (m.get("friends") != null) {
                    friends.clear();
                    for (Object o : arr(m.get("friends"))) friends.add(str(o));
                    refreshAll();
                }
                return;
            }
            case "msg.read": {
                // 已读回执：dm 的 From 是读的人；group 的 By 是读的人。
                String by = str(m.get("by"));
                if (by.isEmpty()) by = str(m.get("from"));
                long upto = num(m.get("upto_seq"));
                String gid = str(m.get("group"));
                Conv c;
                if (!gid.isEmpty()) c = conv(true, gid, null);
                else c = conv(false, by.equals(myUid) ? str(m.get("to")) : by, null);
                if (by.equals(myUid)) c.myReadUpto = Math.max(c.myReadUpto, upto);
                else c.peerReadUpto = Math.max(c.peerReadUpto, upto);
                refreshMessages();
                refreshConvList();
                return;
            }
            case "msg.deleted": {
                String msgId = str(m.get("msg_id"));
                for (Conv c : convs.values()) {
                    Msg msg = c.byId(msgId);
                    if (msg == null) continue;
                    msg.deleted = true;
                    msg.text = "";
                    refreshMessages();
                    refreshConvList();
                    break;
                }
                return;
            }
            case "friend.name": {
                String who = str(m.get("from"));
                String next = str(m.get("name"));
                if (who.isEmpty() || next.isEmpty() || who.equals(myUid)) return;
                Map<String, Object> u = onlineUsers.get(who);
                if (u != null) u.put("name", next);
                Conv c = convs.get("u:" + who);
                if (c != null) c.title = next;
                for (Conv g : convs.values()) {
                    for (Msg msg : g.msgs) if (who.equals(msg.from)) msg.name = next;
                }
                refreshAll();
                return;
            }
            case "friend.avatar": {
                String who = str(m.get("from"));
                String ver = str(m.get("avatar"));
                if (who.isEmpty() || who.equals(myUid)) return;
                if (ver.isEmpty()) {
                    avatarVer.remove(who);
                    avatarImg.remove(who);
                    refreshAll();
                } else {
                    pullAvatar(who, ver);
                }
                return;
            }
            case "avatar": {
                // avatar.set 的回应只有版本号；avatar.get 的回应带整张图。
                String who = str(m.get("from"));
                String target = who.isEmpty() ? myUid : who;
                String ver = str(m.get("avatar"));
                String bin = str(m.get("bin"));
                if (!ver.isEmpty()) avatarVer.put(target, ver);
                if (target.equals(myUid)) myAvatarVer = ver;
                if (!bin.isEmpty()) {
                    ImageIcon icon = decodeAvatar(bin);
                    if (icon != null) avatarImg.put(target, icon);
                }
                refreshAll();
                return;
            }
            case "name": {
                myName = str(m.get("name"));
                refreshAll();
                if (frame != null) frame.setTitle(title());
                return;
            }
            case "friends": {
                friends.clear();
                for (Object o : arr(m.get("friends"))) friends.add(str(o));
                if (m.get("friend_requests") != null) {
                    friendReqs = new ArrayList<>();
                    for (Object o : arr(m.get("friend_requests"))) friendReqs.add(obj(o));
                }
                refreshAll();
                return;
            }
            case "friend.request": {
                String from = str(m.get("from"));
                log("收到好友请求：" + str(m.get("name")) + " (" + from + ")");
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("uid", from);
                req.put("name", str(m.get("name")));
                friendReqs.add(req);
                refreshAll();
                return;
            }
            case "friend.accepted": {
                log(str(m.get("name")) + " (" + str(m.get("from")) + ") 接受了你的好友请求");
                return;
            }
            case "error": {
                if (Boolean.TRUE.equals(m.get("account_required"))) {
                    log("需要登录：" + str(m.get("error")));
                    setConnected(false);
                } else {
                    log("错误" + (m.get("cid") != null ? " cid=" + m.get("cid") : "") + "：" + str(m.get("error")));
                }
                return;
            }
            // ===== 文件 =====
            case "file.notify": {
                Map<String, Object> file = obj(m.get("file"));
                if (file == null) return;
                String fn = str(file.getOrDefault("file_name", str(file.get("file_id"))));
                long sz = num(file.get("size"));
                log("收到文件：" + fn + "（" + sz + " 字节），可在「文件」菜单下载");
                pendingFiles.put(str(file.get("file_id")), file);
                return;
            }
            case "file.ready": {
                Map<String, Object> file = obj(m.get("file"));
                if (m.get("cid") != null) {
                    Waiter waiter = waiters.remove(str(m.get("cid")));
                    if (waiter != null) synchronized (waiter) {
                        waiter.result = m;
                        waiter.notifyAll();
                    }
                } else {
                    log("file.ready：file_id=" + str(m.get("file_id")));
                    if (file != null) uploadMeta = file;
                }
                return;
            }
            case "file.part": {
                Waiter waiter = waiters.remove(str(m.get("cid")));
                if (waiter != null) synchronized (waiter) {
                    waiter.result = m;
                    waiter.notifyAll();
                }
                return;
            }
            case "file.acked":
                log("文件已确认回收（" + str(m.get("file_id")) + "）");
                return;
            case "file.cancelled":
                log("上传已取消");
                return;
            default:
                if (m.containsKey("cid")) {
                    Waiter waiter = waiters.remove(str(m.get("cid")));
                    if (waiter != null) synchronized (waiter) {
                        waiter.result = m;
                        waiter.notifyAll();
                    }
                }
                log("收到帧 t=" + t);
        }
    }

    static void ackOffline(Map<String, Object> m) {
        List<Object> ids = new ArrayList<>();
        ids.add(m.get("offline_id"));
        sendFrame("offline.ack", Collections.singletonMap("offline_ids", ids));
    }

    static long num(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        try { return Long.parseLong(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    static List<Object> arr(Object o) {
        return o instanceof List ? (List<Object>) o : new ArrayList<>();
    }

    static String shortText(Msg m) {
        if (m.deleted) return "（已撤回）";
        String t = m.text.replace('\n', ' ');
        return t.length() > 20 ? t.substring(0, 20) + "…" : t;
    }


    // ==================== 文件上传/下载 ====================
    static final int CHUNK = 1024 * 1024;
    static Map<String, Object> uploadMeta = null;
    static final Map<String, Map<String, Object>> pendingFiles = new LinkedHashMap<>();

    static void uploadFile(boolean toGroup, String target, Path path) {
        new Thread(() -> {
            try {
                byte[] all = Files.readAllBytes(path);
                if (all.length < 1 || all.length > 64L * 1024 * 1024) {
                    log("文件大小不合法，上限 64 MB");
                    return;
                }
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(all);
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) hex.append(String.format("%02x", b));
                Map<String, Object> req = new LinkedHashMap<>();
                if (toGroup) req.put("group", target); else req.put("to", target);
                req.put("file_size", (long) all.length);
                req.put("sha256", hex.toString());
                req.put("mime", Files.probeContentType(path) == null
                        ? "application/octet-stream" : Files.probeContentType(path));
                req.put("file_name", path.getFileName().toString());
                req.put("chunk", (long) CHUNK);
                Map<String, Object> ready = rpc("file.request", req, 15000);
                if (ready == null) return;
                String fileId = str(ready.get("file_id"));
                long offset = num(ready.getOrDefault("offset", 0L));
                while (offset < all.length) {
                    int len = (int) Math.min(CHUNK, all.length - offset);
                    byte[] part = Arrays.copyOfRange(all, (int) offset, (int) offset + len);
                    Map<String, Object> ch = new LinkedHashMap<>();
                    ch.put("file_id", fileId);
                    ch.put("offset", offset);
                    ch.put("bin", Base64.getEncoder().encodeToString(part));
                    sendFrame("file.chunk", ch);
                    offset += len;
                }
                Map<String, Object> commit = rpc("file.commit",
                        new LinkedHashMap<>(Map.of("file_id", fileId, "sha256", hex.toString())), 30000);
                if (commit != null) log("文件上传完成：" + path.getFileName());
            } catch (Exception e) {
                log("上传失败：" + e.getMessage());
            }
        }, "upload").start();
    }

    static void downloadFile(Map<String, Object> file) {
        new Thread(() -> {
            try {
                String fileId = str(file.get("file_id"));
                JFileChooser fc = new JFileChooser();
                fc.setSelectedFile(new File(str(file.getOrDefault("file_name", fileId))));
                fc.setDialogTitle("保存文件");
                if (fc.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
                Path dst = fc.getSelectedFile().toPath();
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (FileOutputStream fos = new FileOutputStream(dst.toFile())) {
                    long offset = 0;
                    while (true) {
                        Map<String, Object> r = rpc("file.fetch", new LinkedHashMap<>(Map.of(
                                "file_id", fileId, "offset", offset, "length", (long) CHUNK)), 30000);
                        if (r == null) return;
                        byte[] bin = Base64.getDecoder().decode(str(r.get("bin")));
                        fos.write(bin);
                        md.update(bin);
                        offset += num(r.get("length"));
                        if (Boolean.TRUE.equals(r.get("eof"))) break;
                    }
                }
                byte[] d = md.digest();
                StringBuilder hex = new StringBuilder();
                for (byte b : d) hex.append(String.format("%02x", b));
                rpc("file.ack", new LinkedHashMap<>(Map.of("file_id", fileId, "sha256", hex.toString())), 15000);
                log("文件下载并确认完成：" + dst);
            } catch (Exception e) {
                log("下载失败：" + e.getMessage());
            }
        }, "download").start();
    }

    // ==================== GUI ====================
    static JFrame frame;
    static JTextField hostField, portField, tokenField;
    static JTextField userField, passField, nameField, sessionField;
    static JTextArea logArea, inputArea;
    static DefaultListModel<Conv> convModel;
    static JList<Conv> convList;
    static DefaultListModel<Msg> msgModel;
    static JList<Msg> msgList;
    static JLabel statusLabel, replyLabel;
    static JPanel authPanel;
    static JButton avatarBtn;
    static String currentConvKey = "";
    static Msg replyTarget, selectedForRecall;

    static Conv currentConv() { return convs.get(currentConvKey); }

    static void buildUI() {
        frame = new JFrame(title());
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.setSize(1000, 700);

        // ---- 顶部：连接 + 账号 ----
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT));
        hostField = new JTextField("127.0.0.1", 11);
        portField = new JTextField("7777", 5);
        tokenField = new JTextField("", 8);
        JButton connBtn = new JButton("连接");
        connBtn.addActionListener(e -> new Thread(() -> {
            try {
                serverToken = tokenField.getText().trim();
                connect(hostField.getText().trim(), Integer.parseInt(portField.getText().trim()));
                log("TLS 连接已建立，请登录");
                conf.setProperty("host", hostField.getText().trim());
                conf.setProperty("port", portField.getText().trim());
                saveConf();
            } catch (Exception ex) {
                log("连接失败：" + ex.getMessage());
            }
        }).start());
        top.add(new JLabel("服务器:"));
        top.add(hostField);
        top.add(new JLabel("端口:"));
        top.add(portField);
        top.add(new JLabel("连接令牌:"));
        top.add(tokenField);
        top.add(connBtn);

        // ---- 登录区 ----
        authPanel = new JPanel(new GridLayout(2, 1));
        JPanel acct = new JPanel(new FlowLayout(FlowLayout.LEFT));
        userField = new JTextField(9);
        passField = new JPasswordField(9);
        nameField = new JTextField(7);
        sessionField = new JTextField(14);
        JButton regBtn = new JButton("注册");
        regBtn.addActionListener(e -> auth("register"));
        JButton loginBtn = new JButton("登录");
        loginBtn.addActionListener(e -> auth("login"));
        JButton sessBtn = new JButton("会话登录");
        sessBtn.addActionListener(e -> auth("session"));
        JButton guestBtn = new JButton("游客登录");
        guestBtn.addActionListener(e -> auth("guest"));
        acct.add(new JLabel("账号:"));
        acct.add(userField);
        acct.add(new JLabel("密码:"));
        acct.add(passField);
        acct.add(new JLabel("昵称:"));
        acct.add(nameField);
        acct.add(regBtn);
        acct.add(loginBtn);
        acct.add(new JLabel("会话token:"));
        acct.add(sessionField);
        acct.add(sessBtn);
        acct.add(guestBtn);

        avatarBtn = new JButton("我的头像");
        avatarBtn.setToolTipText("选一张图做头像，所有人可见");
        avatarBtn.addActionListener(e -> pickAvatar());
        JButton renameBtn = new JButton("改昵称");
        renameBtn.addActionListener(e -> {
            String n = JOptionPane.showInputDialog(frame, "新昵称（1–24 字）", myName);
            if (n != null && !n.trim().isEmpty()) renameSelf(n.trim());
        });
        acct.add(avatarBtn);
        acct.add(renameBtn);
        authPanel.add(acct);

        JPanel tipRow = new JPanel(new FlowLayout(FlowLayout.LEFT));
        statusLabel = new JLabel("未连接");
        tipRow.add(statusLabel);
        tipRow.add(new JLabel("  游客模式需服务端开启；新协议 " + PROTO + "。"));
        authPanel.add(tipRow);

        // ---- 左侧：会话列表 ----
        convModel = new DefaultListModel<>();
        convList = new JList<>(convModel);
        convList.setCellRenderer(new ConvRenderer());
        convList.setFixedCellHeight(58);
        convList.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            Conv c = convList.getSelectedValue();
            if (c == null) return;
            openConv(c.key);
        });

        JPanel convPanel = new JPanel(new BorderLayout());
        JPanel convTools = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 2));
        JButton newDm = new JButton("私聊");
        newDm.addActionListener(e -> startDm());
        JButton newGroup = new JButton("建群");
        newGroup.addActionListener(e -> createGroup());
        JButton joinGroup = new JButton("加群");
        joinGroup.addActionListener(e -> joinGroup());
        convTools.add(newDm);
        convTools.add(newGroup);
        convTools.add(joinGroup);
        convPanel.add(convTools, BorderLayout.NORTH);
        convPanel.add(new JScrollPane(convList), BorderLayout.CENTER);
        convPanel.setPreferredSize(new Dimension(250, 0));

        // ---- 右侧：消息 + 输入 ----
        msgModel = new DefaultListModel<>();
        msgList = new JList<>(msgModel);
        msgList.setCellRenderer(new MsgRenderer());
        msgList.setFixedCellHeight(-1);
        msgList.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            selectedForRecall = msgList.getSelectedValue();
        });

        JPanel chatTop = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        JLabel chatTitle = new JLabel("未选择会话");
        chatTitle.setFont(chatTitle.getFont().deriveFont(Font.BOLD, 14f));
        chatTop.add(chatTitle);
        frame.getRootPane().putClientProperty("chatTitle", chatTitle);

        JPanel tools = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 2));
        JButton quoteBtn = new JButton("引用");
        quoteBtn.setToolTipText("先在上面选中一条消息");
        quoteBtn.addActionListener(e -> {
            if (selectedForRecall == null) {
                log("先在消息列表里选一条要引用的消息");
                return;
            }
            replyTarget = selectedForRecall;
            replyLabel.setText("引用 " + (replyTarget.own ? "我" : replyTarget.name) + "："
                    + excerpt(replyTarget) + "   （点「取消引用」撤销）");
            inputArea.requestFocus();
        });
        JButton cancelQuote = new JButton("取消引用");
        cancelQuote.addActionListener(e -> {
            replyTarget = null;
            replyLabel.setText(" ");
        });
        JButton recallBtn = new JButton("撤回");
        recallBtn.addActionListener(e -> {
            Conv c = currentConv();
            if (c == null || selectedForRecall == null) {
                log("先选中一条自己发的消息");
                return;
            }
            recall(selectedForRecall, c);
            selectedForRecall = null;
        });
        JButton fileBtn = new JButton("发文件");
        fileBtn.addActionListener(e -> sendFile());
        JButton fileMenuBtn = new JButton("文件");
        fileMenuBtn.addActionListener(e -> openFiles());
        tools.add(quoteBtn);
        tools.add(cancelQuote);
        tools.add(recallBtn);
        tools.add(fileBtn);
        tools.add(fileMenuBtn);

        replyLabel = new JLabel(" ");
        replyLabel.setForeground(new Color(0x666666));
        JPanel replyRow = new JPanel(new BorderLayout());
        replyRow.add(replyLabel, BorderLayout.CENTER);

        inputArea = new JTextArea(3, 40);
        inputArea.setLineWrap(true);
        inputArea.setWrapStyleWord(true);
        JButton sendBtn = new JButton("发送");
        sendBtn.addActionListener(e -> doSend());
        inputArea.getInputMap().put(KeyStroke.getKeyStroke("ctrl ENTER"), "send");
        inputArea.getActionMap().put("send", new AbstractAction() {
            public void actionPerformed(java.awt.event.ActionEvent e) { doSend(); }
        });

        JPanel inputSouth = new JPanel(new BorderLayout());
        JPanel sendRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 2));
        sendRow.add(new JLabel("Ctrl+Enter 发送"));
        sendRow.add(sendBtn);
        inputSouth.add(replyRow, BorderLayout.NORTH);
        inputSouth.add(new JScrollPane(inputArea), BorderLayout.CENTER);
        inputSouth.add(sendRow, BorderLayout.SOUTH);

        JPanel chatPane = new JPanel(new BorderLayout());
        chatPane.add(chatTop, BorderLayout.NORTH);
        chatPane.add(new JScrollPane(msgList), BorderLayout.CENTER);
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.add(tools, BorderLayout.NORTH);
        bottom.add(inputSouth, BorderLayout.CENTER);
        chatPane.add(bottom, BorderLayout.SOUTH);

        JSplitPane center = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, convPanel, chatPane);
        center.setResizeWeight(0.0);

        logArea = new JTextArea(5, 40);
        logArea.setEditable(false);
        DefaultCaret caret = (DefaultCaret) logArea.getCaret();
        caret.setUpdatePolicy(DefaultCaret.ALWAYS_UPDATE);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, center, new JScrollPane(logArea));
        split.setResizeWeight(0.8);

        frame.getContentPane().add(top, BorderLayout.NORTH);
        frame.getContentPane().add(authPanel, BorderLayout.SOUTH);
        frame.getContentPane().add(split, BorderLayout.CENTER);
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);
    }

    static void log(String s) {
        String line = "[" + new java.text.SimpleDateFormat("HH:mm:ss").format(new Date()) + "] " + s + "\n";
        if (logArea == null) {
            System.out.print(line);
            return;
        }
        SwingUtilities.invokeLater(() -> {
            logArea.append(line);
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }

    static void setConnected(boolean b) {
        SwingUtilities.invokeLater(() -> {
            if (authPanel == null) return;
            for (Component c : authPanel.getComponents()) setEnabledDeep(c, !b);
            if (frame != null) frame.setTitle(b ? title() : "OctChat Java 客户端（协议 " + PROTO + "） - 未连接");
            if (statusLabel != null) statusLabel.setText(b ? "已连接 · " + myUid : "未连接");
        });
    }

    static void setEnabledDeep(Component c, boolean on) {
        c.setEnabled(on);
        if (c instanceof Container) for (Component k : ((Container) c).getComponents()) setEnabledDeep(k, on);
    }

    /** 重新排会话列表（保持当前选中）。 */
    static void refreshAll() {
        refreshConvList();
        refreshMessages();
        refreshAvatarButton();
    }

    static void refreshConvList() {
        if (convModel == null) return;
        SwingUtilities.invokeLater(() -> {
            Conv keep = currentConv();
            convModel.clear();
            List<Conv> list = new ArrayList<>(convs.values());
            list.sort((a, b) -> {
                Msg la = a.last();
                Msg lb = b.last();
                return Long.compare(lb == null ? 0 : lb.at, la == null ? 0 : la.at);
            });
            for (Conv c : list) convModel.addElement(c);
            if (keep != null) {
                for (int i = 0; i < convModel.size(); i++) {
                    if (convModel.get(i).key.equals(keep.key)) {
                        convList.setSelectedIndex(i);
                        break;
                    }
                }
            }
            refreshTitleLabel();
        });
    }

    static void refreshTitleLabel() {
        if (frame == null || msgList == null) return;
        Object o = frame.getRootPane().getClientProperty("chatTitle");
        if (!(o instanceof JLabel)) return;
        Conv c = currentConv();
        if (c == null) {
            ((JLabel) o).setText("未选择会话");
            return;
        }
        String extra = "";
        if (c.peerReadUpto > 0) extra = "   对方已读到 seq " + c.peerReadUpto;
        ((JLabel) o).setText((c.group ? "群 " : "") + c.title + "（" + c.id + "）" + extra);
    }

    static void refreshMessages() {
        if (msgModel == null) return;
        SwingUtilities.invokeLater(() -> {
            Conv c = currentConv();
            msgModel.clear();
            if (c == null) return;
            for (Msg m : c.msgs) msgModel.addElement(m);
            int n = msgModel.size();
            if (n > 0) msgList.ensureIndexIsVisible(n - 1);
            refreshTitleLabel();
        });
    }

    static void refreshAvatarButton() {
        if (avatarBtn == null) return;
        ImageIcon icon = avatarOf(myUid);
        if (icon != null) avatarBtn.setIcon(new ImageIcon(icon.getImage().getScaledInstance(22, 22, Image.SCALE_SMOOTH)));
        avatarBtn.setText(myName.isEmpty() ? "我的头像" : myName);
    }

    /** 切会话：清未读、上报已读、刷新消息。 */
    static void openConv(String key) {
        Conv c = convs.get(key);
        if (c == null) return;
        currentConvKey = key;
        c.unread = 0;
        replyTarget = null;
        if (replyLabel != null) replyLabel.setText(" ");
        markRead(c);
        refreshMessages();
        refreshConvList();
        refreshTitleLabel();
    }

    static void startDm() {
        if (onlineUsers.isEmpty()) {
            JOptionPane.showMessageDialog(frame, "当前无人在线");
            return;
        }
        String[] opts = onlineUsers.keySet().stream().filter(u -> !u.equals(myUid)).toArray(String[]::new);
        if (opts.length == 0) {
            JOptionPane.showMessageDialog(frame, "没有其他在线用户");
            return;
        }
        String uid = (String) JOptionPane.showInputDialog(frame, "和谁聊", "选择用户",
                JOptionPane.PLAIN_MESSAGE, null, opts, opts[0]);
        if (uid == null) return;
        Conv c = conv(false, uid, displayName(uid, uid));
        refreshConvList();
        openConv(c.key);
        for (int i = 0; i < convModel.size(); i++) {
            if (convModel.get(i).key.equals(c.key)) {
                convList.setSelectedIndex(i);
                break;
            }
        }
    }

    static void createGroup() {
        String n = JOptionPane.showInputDialog(frame, "群名称（1–32 字）");
        if (n != null && !n.trim().isEmpty()) rpc("group.create", Map.of("name", n.trim()), 10000);
    }

    static void joinGroup() {
        String g = JOptionPane.showInputDialog(frame, "群号（6 位）");
        if (g != null && !g.trim().isEmpty()) rpc("group.join", Map.of("group", g.trim()), 10000);
    }

    static void pickAvatar() {
        if (myUid.isEmpty()) {
            log("先登录再设头像");
            return;
        }
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("选一张图当头像（会压成 128×128）");
        if (fc.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        uploadAvatar(fc.getSelectedFile());
    }

    static void openFiles() {
        if (pendingFiles.isEmpty()) {
            log("还没有收到文件");
            return;
        }
        String[] ids = pendingFiles.keySet().toArray(new String[0]);
        String pick = (String) JOptionPane.showInputDialog(frame, "选择要下载的文件", "文件",
                JOptionPane.PLAIN_MESSAGE, null, ids, ids[0]);
        if (pick == null) return;
        downloadFile(pendingFiles.get(pick));
    }

    static void doSend() {
        Conv c = currentConv();
        if (c == null) {
            log("先选一个会话");
            return;
        }
        String text = inputArea.getText();
        if (text == null || text.trim().isEmpty()) return;
        sendText(c.group, c.id, text, replyTarget);
        inputArea.setText("");
        replyTarget = null;
        if (replyLabel != null) replyLabel.setText(" ");
    }

    static void sendFile() {
        Conv c = currentConv();
        if (c == null) {
            log("先选一个会话");
            return;
        }
        JFileChooser fc = new JFileChooser();
        if (fc.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        uploadFile(c.group, c.id, fc.getSelectedFile().toPath());
    }

    // ==================== 渲染器 ====================
    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>");
    }

    static String timeStr(long ms) {
        if (ms <= 0) return "";
        return new java.text.SimpleDateFormat("MM-dd HH:mm").format(new Date(ms));
    }

    static class ConvRenderer extends JLabel implements ListCellRenderer<Conv> {
        ConvRenderer() {
            setOpaque(true);
            setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        }

        public Component getListCellRendererComponent(JList<? extends Conv> list, Conv c, int index,
                                                      boolean selected, boolean focus) {
            Msg last = c.last();
            String sub = last == null ? "还没有消息" : (last.own ? "我：" : "") + shortText(last);
            String badge = c.unread > 0 ? " <font color='#d9534f'><b>(" + c.unread + ")</b></font>" : "";
            setText("<html><div style='width:190px'><b>" + esc(c.title.isEmpty() ? c.id : c.title) + "</b>"
                    + badge + "<br><font size='-2' color='#777777'>" + esc(sub) + "</font></div></html>");
            ImageIcon icon = c.group ? null : avatarOf(c.id);
            setIcon(icon == null ? null : new ImageIcon(icon.getImage().getScaledInstance(36, 36, Image.SCALE_SMOOTH)));
            setIconTextGap(8);
            setBackground(selected ? new Color(0xDDE9FF) : Color.WHITE);
            return this;
        }
    }

    static class MsgRenderer extends JLabel implements ListCellRenderer<Msg> {
        MsgRenderer() {
            setOpaque(true);
            setVerticalAlignment(TOP);
            setBorder(BorderFactory.createEmptyBorder(5, 8, 5, 8));
        }

        public Component getListCellRendererComponent(JList<? extends Msg> list, Msg m, int index,
                                                      boolean selected, boolean focus) {
            Conv c = currentConv();
            String who = m.own ? "我" : (m.name.isEmpty() ? m.from : m.name);
            StringBuilder html = new StringBuilder("<html><div style='width:560px'>");
            html.append("<b>").append(esc(who)).append("</b>")
                    .append(" <font size='-2' color='#888888'>").append(timeStr(m.at)).append("</font>");
            if (m.own && c != null) {
                boolean read = m.seq > 0 && c.peerReadUpto >= m.seq;
                html.append(" <font size='-2' color='").append(read ? "#2f9e44" : "#999999").append("'>")
                        .append(m.deleted ? "" : (read ? "已读" : "未读"))
                        .append("</font>");
            }
            if (m.queued) html.append(" <font size='-2' color='#d9822b'>待送达</font>");
            html.append("<br>");
            if (m.deleted) {
                html.append("<font color='#999999'><i>这条消息已撤回</i></font>");
            } else {
                if (m.replyTo != null && !m.replyTo.isEmpty()) {
                    html.append("<div style='border-left:3px solid #bbbbbb;padding-left:6px;color:#666666;'>")
                            .append("<font size='-2'>").append(esc(m.replyName)).append("：")
                            .append(esc(m.replyExcerpt)).append("</font></div>");
                }
                html.append(esc(m.text));
            }
            html.append("</div></html>");
            setText(html.toString());
            ImageIcon icon = avatarOf(m.from);
            setIcon(icon == null ? null : new ImageIcon(icon.getImage().getScaledInstance(30, 30, Image.SCALE_SMOOTH)));
            setIconTextGap(8);
            Color base = m.own ? new Color(0xEAF6EA) : Color.WHITE;
            setBackground(selected ? new Color(0xDDE9FF) : base);
            return this;
        }
    }

    // ==================== 登录 ====================
    static void auth(String action) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", "hello");
        m.put("v", 1L);
        if (!serverToken.isEmpty()) m.put("token", serverToken);
        m.put("auth_action", action);
        m.put("device", "java-gui");
        m.put("sync_since", syncSince());
        switch (action) {
            case "register":
                m.put("username", userField.getText().trim());
                m.put("password", new String(((JPasswordField) passField).getPassword()));
                m.put("name", nameField.getText().trim());
                break;
            case "login":
                m.put("username", userField.getText().trim());
                m.put("password", new String(((JPasswordField) passField).getPassword()));
                break;
            case "session":
                m.put("session", sessionField.getText().trim());
                break;
            case "guest":
                m.put("app_id", "octchat-test-client");
                m.put("app_key", "octchat-test-guest-key-v1");
                break;
        }
        sendFrame("hello", m);
        log("已发送 " + action + " 请求，sync_since=" + syncSince());
    }


    // ==================== 自检：不开窗口跑一遍新协议 ====================
    /**
     * 用法：--selftest host port [username] [password] [peerUid]
     * 覆盖：TLS 握手 → 注册/登录 → welcome → name.set → avatar.set → avatar.get，
     * 有 peerUid 时再发一条带引用的私聊并上报已读。
     */
    static int selftest(String[] args) {
        String host = args.length > 1 ? args[1] : "127.0.0.1";
        int port = args.length > 2 ? Integer.parseInt(args[2]) : 7777;
        String user = args.length > 3 ? args[3] : ("javatest" + (1000 + RND.nextInt(9000)));
        String pass = args.length > 4 ? args[4] : "pw123456";
        String peer = args.length > 5 ? args[5] : "";
        BlockingQueue<Map<String, Object>> queue = new LinkedBlockingQueue<>();
        frameTap = queue::add;
        autoTrust = true;
        int step = 0;
        try {
            connect(host, port);
            System.out.println("[ok] TLS 连接 " + host + ":" + port);

            Map<String, Object> hello = new LinkedHashMap<>();
            hello.put("t", "hello");
            hello.put("v", 1L);
            hello.put("auth_action", "register");
            hello.put("username", user);
            hello.put("password", pass);
            hello.put("name", "Java测试");
            hello.put("device", "java-selftest");
            hello.put("sync_since", syncSince());
            sendRaw(Json.write(hello));

            Map<String, Object> w = await(queue, "welcome", 12000);
            if (w == null) throw new IllegalStateException("没等到 welcome（可能账号已存在，换个用户名）");
            Map<String, Object> self = obj(w.get("self"));
            myUid = str(self.get("uid"));
            myName = str(self.get("name"));
            System.out.println("[ok] welcome uid=" + myUid + " name=" + myName
                    + " users=" + arr(w.get("users")).size()
                    + " reads=" + arr(w.get("reads")).size());
            step = 1;

            Map<String, Object> nr = rpc("name.set", new LinkedHashMap<>(Map.of("name", "Java改名")), 8000);
            if (nr == null || !"Java改名".equals(str(nr.get("name")))) {
                throw new IllegalStateException("name.set 没有返回新昵称");
            }
            myName = "Java改名";
            System.out.println("[ok] name.set -> " + myName);
            step = 2;

            BufferedImage img = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setColor(new Color(0x2f6fed));
            g.fillOval(8, 8, 240, 240);
            g.dispose();
            byte[] png = toAvatarPng(img);
            String b64 = Base64.getEncoder().encodeToString(png);
            Map<String, Object> ar = rpc("avatar.set",
                    new LinkedHashMap<>(Map.of("mime", "image/png", "bin", b64)), 10000);
            if (ar == null || str(ar.get("avatar")).isEmpty()) {
                throw new IllegalStateException("avatar.set 没有返回版本号");
            }
            String ver = str(ar.get("avatar"));
            System.out.println("[ok] avatar.set -> 版本 " + ver + "，" + png.length + " 字节 PNG");
            step = 3;

            Map<String, Object> gr = rpc("avatar.get", new LinkedHashMap<>(Map.of("uid", myUid)), 10000);
            if (gr == null) throw new IllegalStateException("avatar.get 没响应");
            int binLen = str(gr.get("bin")).length();
            if (binLen == 0) throw new IllegalStateException("avatar.get 没返回图片");
            System.out.println("[ok] avatar.get -> base64 " + binLen + " 字符，版本 " + str(gr.get("avatar")));
            step = 4;

            step = 5;
            if (!"skip".equals(peer)) {
                pairTest(host, port, queue);
                step = 6;
            }

            System.out.println("[done] 自检通过（第 " + step + " 步）");
            try { sock.close(); } catch (Exception ignored) { }
            return 0;
        } catch (Exception e) {
            System.out.println("[fail] 第 " + step + " 步：" + e);
            return 1;
        }
    }

    /** 陪测用的裸连接：只收发，不复用主客户端状态。 */
    static final class Peer {
        final SSLSocket socket;
        final BufferedReader in;
        final PrintWriter out;
        String uid = "";

        Peer(String host, int port) throws Exception {
            socket = (SSLSocket) trustAllFactory().createSocket();
            socket.connect(new java.net.InetSocketAddress(host, port), 8000);
            socket.setSoTimeout(15000);
            socket.startHandshake();
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
        }

        void send(Map<String, Object> m) {
            String line = Json.write(m);
            out.println(line);
            out.flush();
            if (DEBUG_PEER) System.out.println("[peer->] " + line);
            if (out.checkError()) System.out.println("[warn] peer 写入失败");
        }

        Map<String, Object> readUntil(String type) throws Exception {
            long end = System.currentTimeMillis() + 15000;
            while (System.currentTimeMillis() < end) {
                String line = in.readLine();
                if (line == null) return null;
                if (line.isEmpty()) continue;
                Map<String, Object> m = Json.parse(line);
                if (DEBUG_PEER) System.out.println("[peer<-] " + Json.write(m));
                if (type.equals(str(m.get("t")))) return m;
            }
            return null;
        }

        void close() { try { socket.close(); } catch (Exception ignored) { } }
    }

    /** 两账号跑一遍：私聊带引用 → 对端已读回执 → 对端回消息 → 撤回。 */
    static void pairTest(String host, int port, BlockingQueue<Map<String, Object>> q) throws Exception {
        Peer peer = new Peer(host, port);
        try {
            String peerUser = "javapeer" + (1000 + RND.nextInt(9000));
            Map<String, Object> hello = new LinkedHashMap<>();
            hello.put("t", "hello");
            hello.put("v", 1L);
            hello.put("auth_action", "register");
            hello.put("username", peerUser);
            hello.put("password", "pw123456");
            hello.put("name", "陪测账号");
            hello.put("device", "java-peer");
            peer.send(hello);
            Map<String, Object> w = peer.readUntil("welcome");
            if (w == null) throw new IllegalStateException("陪测账号没登录成功");
            peer.uid = str(obj(w.get("self")).get("uid"));
            System.out.println("[ok] 陪测账号上线 uid=" + peer.uid);

            long now = System.currentTimeMillis();
            final String sentId = "jt_" + now;
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("to", peer.uid);
            dm.put("text", "引用回复测试");
            dm.put("msg_id", sentId);
            dm.put("seq", now);
            dm.put("reply_to", "m_orig");
            dm.put("reply_name", "原消息");
            dm.put("reply_excerpt", "被引用的内容");
            sendFrame("dm", dm);
            Map<String, Object> ack = await(q, "ack", 8000);
            System.out.println("[ok] 私聊发送 ack" + (ack == null ? "（超时）" : ""));

            Map<String, Object> got = peer.readUntil("dm");
            if (got == null) throw new IllegalStateException("对端没收到私聊");
            if (!"m_orig".equals(str(got.get("reply_to")))
                    || !"被引用的内容".equals(str(got.get("reply_excerpt")))) {
                throw new IllegalStateException("引用字段没有透传：" + got);
            }
            System.out.println("[ok] 对端收到私聊，引用字段完整");

            long seq = num(got.get("seq"));
            Map<String, Object> read = new LinkedHashMap<>();
            read.put("t", "msg.read");
            read.put("to", myUid);
            read.put("upto_seq", seq);
            read.put("cid", "r1");
            peer.send(read);
            peer.out.flush();
            if (peer.out.checkError()) System.out.println("[warn] msg.read 写入失败");
            Map<String, Object> receipt = await(q, "msg.read", 8000);
            if (receipt == null) throw new IllegalStateException("没收到已读回执");
            System.out.println("[ok] 已读回执 upto_seq=" + num(receipt.get("upto_seq"))
                    + " by=" + str(receipt.get("by")));

            now = System.currentTimeMillis();
            Map<String, Object> back = new LinkedHashMap<>();
            back.put("t", "dm");
            back.put("to", myUid);
            back.put("text", "陪测回一条");
            back.put("msg_id", "jp_" + now);
            back.put("seq", now);
            peer.send(back);
            Map<String, Object> incoming = await(q, "dm", 8000);
            if (incoming == null) throw new IllegalStateException("主号没收到对端消息");
            System.out.println("[ok] 主号收到对端消息：" + str(incoming.get("text")));

            Map<String, Object> del = new LinkedHashMap<>();
            del.put("msg_id", sentId);
            Map<String, Object> delOk = rpc("msg.delete", del, 8000);
            if (delOk == null) throw new IllegalStateException("撤回失败");
            Map<String, Object> tomb = peer.readUntil("msg.deleted");
            if (tomb == null) throw new IllegalStateException("对端没收到撤回");
            System.out.println("[ok] 撤回广播到达对端 msg_id=" + str(tomb.get("msg_id")));
        } finally {
            peer.close();
        }
    }

    static Map<String, Object> await(BlockingQueue<Map<String, Object>> q, String type, long timeoutMs)
            throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            Map<String, Object> m = q.poll(Math.max(1, end - System.currentTimeMillis()),
                    java.util.concurrent.TimeUnit.MILLISECONDS);
            if (m == null) return null;
            if (type.equals(str(m.get("t")))) return m;
            if ("error".equals(str(m.get("t")))) {
                System.out.println("[warn] 服务端错误：" + str(m.get("error")));
            }
        }
        return null;
    }

    static void prefillFromConf() {
        String host = conf.getProperty("host", "");
        String port = conf.getProperty("port", "");
        if (!host.isEmpty()) hostField.setText(host);
        if (!port.isEmpty()) portField.setText(port);
        String sess = conf.getProperty("session", "");
        if (!sess.isEmpty()) sessionField.setText(sess);
        String user = conf.getProperty("username", "");
        if (!user.isEmpty()) userField.setText(user);
    }

    public static void main(String[] args) {
        loadConf();
        if (args.length > 0 && "--selftest".equals(args[0])) {
            System.setProperty("java.awt.headless", "true");
            int code = selftest(args);
            System.out.flush();
            System.exit(code);
        }
        SwingUtilities.invokeLater(() -> {
            buildUI();
            prefillFromConf();
            log("OctChat Java GUI 客户端（协议 " + PROTO + "）：头像、已读回执、撤回、引用回复、多端同步。");
            log("填好服务器地址后点「连接」，再登录。Ctrl+Enter 发送。");
        });
    }
}

