package com.xiaoman.proxy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * vless:// 链接解析 + sing-box 配置生成。
 * 与 shared/config.js 等价实现（字段、校验、报错文案保持一致），改那边记得同步这里。
 * 纯 Java、无 Android / org.json 依赖，配置用字符串拼接生成，可在 JVM 上单测。
 */
public final class NodeConfig {

    public static final class Node {
        public final String name;
        public final String server;
        public final int port;
        public final String uuid;
        public final String flow;
        public final String sni;
        public final String publicKey;
        public final String shortId;
        public final String fingerprint;

        Node(String name, String server, int port, String uuid, String flow,
             String sni, String publicKey, String shortId, String fingerprint) {
            this.name = name;
            this.server = server;
            this.port = port;
            this.uuid = uuid;
            this.flow = flow;
            this.sni = sni;
            this.publicKey = publicKey;
            this.shortId = shortId;
            this.fingerprint = fingerprint;
        }
    }

    private static final Pattern UUID_PATTERN =
            Pattern.compile("^[0-9a-fA-F-]{36}$");

    private NodeConfig() {
    }

    /**
     * 解析 vless:// 链接。形如
     * vless://uuid@host:443?encryption=none&flow=xtls-rprx-vision&security=reality
     * &sni=www.microsoft.com&fp=chrome&pbk=XXX&sid=XXX&type=tcp#节点名
     * 只接受 Reality 节点（本应用只连用户自建的这一台）。
     */
    public static Node parseVlessLink(String link) {
        if (link == null) {
            throw new IllegalArgumentException("链接为空");
        }
        String text = link.trim();
        if (!text.toLowerCase(Locale.ROOT).startsWith("vless://")) {
            throw new IllegalArgumentException("不是 vless:// 链接，请粘贴服务器生成的完整链接");
        }
        String rest = text.substring("vless://".length());

        // fragment（节点名）
        String name = "";
        int hashIdx = rest.indexOf('#');
        if (hashIdx >= 0) {
            try {
                name = percentDecode(rest.substring(hashIdx + 1), false);
            } catch (Exception e) {
                name = "";
            }
            rest = rest.substring(0, hashIdx);
        }

        // query
        Map<String, String> query = new LinkedHashMap<>();
        int qIdx = rest.indexOf('?');
        if (qIdx >= 0) {
            String queryString = rest.substring(qIdx + 1);
            rest = rest.substring(0, qIdx);
            for (String pair : queryString.split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String key = eq >= 0 ? pair.substring(0, eq) : pair;
                String value = eq >= 0 ? pair.substring(eq + 1) : "";
                // URLSearchParams 语义：'+' 按空格解码
                query.put(percentDecode(key, true), percentDecode(value, true));
            }
        }

        // authority: uuid@host[:port]，路径部分（/xxx）忽略
        int slashIdx = rest.indexOf('/');
        if (slashIdx >= 0) {
            rest = rest.substring(0, slashIdx);
        }
        int atIdx = rest.lastIndexOf('@');
        if (atIdx < 0) {
            throw new IllegalArgumentException("链接格式不正确，解析失败");
        }
        String uuid = percentDecode(rest.substring(0, atIdx), false);
        String hostPort = rest.substring(atIdx + 1);

        String server;
        int port = 443;
        if (hostPort.startsWith("[")) {
            // IPv6 字面量 [::1]:443
            int close = hostPort.indexOf(']');
            if (close < 0) {
                throw new IllegalArgumentException("链接格式不正确，解析失败");
            }
            server = hostPort.substring(1, close);
            String tail = hostPort.substring(close + 1);
            if (tail.startsWith(":") && tail.length() > 1) {
                port = parsePort(tail.substring(1));
            }
        } else {
            int colonIdx = hostPort.lastIndexOf(':');
            if (colonIdx >= 0) {
                server = hostPort.substring(0, colonIdx);
                String portText = hostPort.substring(colonIdx + 1);
                if (!portText.isEmpty()) {
                    port = parsePort(portText);
                }
            } else {
                server = hostPort;
            }
        }
        server = server.toLowerCase(Locale.ROOT);

        String security = valueOrEmpty(query.get("security")).toLowerCase(Locale.ROOT);
        String publicKey = valueOrEmpty(query.get("pbk"));
        String shortId = valueOrEmpty(query.get("sid"));
        String sni = query.containsKey("sni") && !query.get("sni").isEmpty()
                ? query.get("sni") : valueOrEmpty(query.get("peer"));
        String flow = valueOrEmpty(query.get("flow"));
        String fingerprint = query.containsKey("fp") && !query.get("fp").isEmpty()
                ? query.get("fp") : "chrome";

        if (!UUID_PATTERN.matcher(uuid).matches()) {
            throw new IllegalArgumentException("链接里缺少有效的 UUID");
        }
        if (server.isEmpty()) {
            throw new IllegalArgumentException("链接里缺少服务器地址");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("链接里端口不正确");
        }
        if (!"reality".equals(security)) {
            throw new IllegalArgumentException("只支持 Reality 节点（security=reality）");
        }
        if (publicKey.isEmpty()) {
            throw new IllegalArgumentException("链接里缺少 Reality 公钥（pbk）");
        }
        if (sni.isEmpty()) {
            throw new IllegalArgumentException("链接里缺少 SNI");
        }

        return new Node(name.isEmpty() ? "我的服务器" : name, server, port, uuid,
                flow, sni, publicKey, shortId, fingerprint);
    }

    private static int parsePort(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }

    /** 百分号解码（UTF-8）。plusAsSpace 对应 URLSearchParams 的 query 语义。 */
    static String percentDecode(String text, boolean plusAsSpace) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '%' && i + 2 < text.length()) {
                int hi = Character.digit(text.charAt(i + 1), 16);
                int lo = Character.digit(text.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            if (c == '+' && plusAsSpace) {
                bytes.write(' ');
            } else {
                byte[] encoded = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                bytes.write(encoded, 0, encoded.length);
            }
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * 生成 sing-box 配置 JSON。mode: "rule"（国内直连）| "global"（全部走代理，局域网除外）。
     * 字段与 shared/config.js 的 buildConfig 完全一致（该函数的 platform 参数未实际使用）。
     */
    public static String buildConfig(Node node, String mode) {
        return buildConfig(node, mode, null);
    }

    /**
     * logPath 非空时 sing-box 日志落盘到该文件（安卓传应用私有目录路径）；
     * 对应 shared/config.js 的 options.logOutput。
     */
    public static String buildConfig(Node node, String mode, String logPath) {
        boolean ruleMode = !"global".equals(mode);
        StringBuilder sb = new StringBuilder(2048);
        sb.append('{');
        sb.append("\"log\":{\"level\":\"info\",\"timestamp\":true");
        if (logPath != null && !logPath.isEmpty()) {
            sb.append(",\"output\":").append(jsonString(logPath));
        }
        sb.append("},");

        // dns：远程用 UDP 经代理而非 DoH（DoH 长连接一死全网 DNS 瘫痪）；
        // strategy=ipv4_only（服务器大概率无 IPv6 出口，v6 连接会长时间挂起）
        sb.append("\"dns\":{\"servers\":[");
        sb.append("{\"type\":\"udp\",\"tag\":\"remote-dns\",\"server\":\"8.8.8.8\",\"detour\":\"proxy\"},");
        sb.append("{\"type\":\"local\",\"tag\":\"local-dns\"}");
        sb.append("],\"final\":\"remote-dns\",\"strategy\":\"ipv4_only\"");
        if (ruleMode) {
            sb.append(",\"rules\":[{\"rule_set\":[\"geosite-cn\"],\"server\":\"local-dns\"}]");
        }
        sb.append("},");

        // inbounds
        sb.append("\"inbounds\":[{");
        sb.append("\"type\":\"tun\",\"tag\":\"tun-in\",");
        // 只给 IPv4 地址；MTU 1400 避开移动网 PMTU 黑洞（9000 部分站点挂死）
        sb.append("\"address\":[\"172.19.0.1/30\"],");
        sb.append("\"mtu\":1400,\"auto_route\":true,\"strict_route\":true,\"stack\":\"system\"");
        sb.append("}],");

        // outbounds
        sb.append("\"outbounds\":[{");
        sb.append("\"type\":\"vless\",\"tag\":\"proxy\",");
        sb.append("\"server\":").append(jsonString(node.server)).append(',');
        sb.append("\"server_port\":").append(node.port).append(',');
        sb.append("\"uuid\":").append(jsonString(node.uuid)).append(',');
        if (node.flow != null && !node.flow.isEmpty()) {
            sb.append("\"flow\":").append(jsonString(node.flow)).append(',');
        }
        // 拨号超时 + TCP keepalive：及时发现 NAT 映射失效/半开连接
        sb.append("\"connect_timeout\":\"10s\",\"tcp_keep_alive\":\"30s\",");
        sb.append("\"tls\":{");
        sb.append("\"enabled\":true,");
        sb.append("\"server_name\":").append(jsonString(node.sni)).append(',');
        sb.append("\"utls\":{\"enabled\":true,\"fingerprint\":")
                .append(jsonString(node.fingerprint == null || node.fingerprint.isEmpty()
                        ? "chrome" : node.fingerprint)).append("},");
        sb.append("\"reality\":{\"enabled\":true,\"public_key\":")
                .append(jsonString(node.publicKey))
                .append(",\"short_id\":")
                .append(jsonString(node.shortId == null ? "" : node.shortId))
                .append('}');
        sb.append('}'); // tls
        sb.append("},");
        sb.append("{\"type\":\"direct\",\"tag\":\"direct\",\"connect_timeout\":\"10s\"}");
        sb.append("],");

        // route
        sb.append("\"route\":{\"rules\":[");
        sb.append("{\"action\":\"sniff\"},");
        sb.append("{\"protocol\":\"dns\",\"action\":\"hijack-dns\"},");
        // 服务器自身直连：防回环，延迟探测/重连拨号不绕代理
        sb.append(serverDirectRuleJson(node.server)).append(',');
        sb.append("{\"ip_is_private\":true,\"outbound\":\"direct\"}");
        if (ruleMode) {
            sb.append(",{\"rule_set\":[\"geoip-cn\",\"geosite-cn\"],\"outbound\":\"direct\"}");
        }
        sb.append("],\"final\":\"proxy\",\"auto_detect_interface\":true,");
        sb.append("\"default_domain_resolver\":{\"server\":\"local-dns\"}");
        if (ruleMode) {
            sb.append(",\"rule_set\":[");
            sb.append("{\"type\":\"remote\",\"tag\":\"geosite-cn\",\"format\":\"binary\",");
            sb.append("\"url\":\"https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-cn.srs\",");
            sb.append("\"download_detour\":\"proxy\",\"update_interval\":\"7d\"},");
            sb.append("{\"type\":\"remote\",\"tag\":\"geoip-cn\",\"format\":\"binary\",");
            sb.append("\"url\":\"https://raw.githubusercontent.com/SagerNet/sing-geoip/rule-set/geoip-cn.srs\",");
            sb.append("\"download_detour\":\"proxy\",\"update_interval\":\"7d\"}");
            sb.append(']');
        }
        sb.append("},");

        // store_dns：DNS 缓存落盘，代理短暂抖动时已解析域名仍可用
        sb.append("\"experimental\":{\"cache_file\":{\"enabled\":true,\"store_dns\":true}}");
        sb.append('}');
        return sb.toString();
    }

    /** 服务器直连规则 JSON：IPv4 用 /32、IPv6 用 /128、域名用 domain。 */
    static String serverDirectRuleJson(String server) {
        if (isIpv4Literal(server)) {
            return "{\"ip_cidr\":[" + jsonString(server + "/32")
                    + "],\"outbound\":\"direct\"}";
        }
        if (server != null && server.contains(":")) {
            return "{\"ip_cidr\":[" + jsonString(server + "/128")
                    + "],\"outbound\":\"direct\"}";
        }
        return "{\"domain\":[" + jsonString(server) + "],\"outbound\":\"direct\"}";
    }

    static boolean isIpv4Literal(String server) {
        if (server == null) {
            return false;
        }
        String[] parts = server.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    static String jsonString(String value) {
        if (value == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
