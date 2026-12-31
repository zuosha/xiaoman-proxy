package com.xiaoman.proxy;

/**
 * NodeConfig 纯 JVM 单元测试（假参数）。运行：./test.sh
 * 可选参数：rule|global 时把对应配置 JSON 打到 stdout（供 sing-box check / 与 JS 版对比）。
 */
public final class NodeConfigTest {

    private static int passed = 0;

    // 假节点：文档保留地址 203.0.113.10、全零 UUID、全零公钥
    private static final String FAKE_LINK =
            "vless://00000000-0000-0000-0000-000000000000@203.0.113.10:443"
                    + "?encryption=none&flow=xtls-rprx-vision&security=reality"
                    + "&sni=www.microsoft.com&fp=chrome"
                    + "&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
                    + "&sid=0123456789abcdef&type=tcp"
                    + "#%E6%B5%8B%E8%AF%95%E8%8A%82%E7%82%B9";

    public static void main(String[] args) {
        NodeConfig.Node node = NodeConfig.parseVlessLink(FAKE_LINK);
        if (args.length > 0 && ("rule".equals(args[0]) || "global".equals(args[0]))) {
            System.out.println(NodeConfig.buildConfig(node, args[0]));
            return;
        }

        // ---- 解析 ----
        checkEquals("测试节点", node.name, "节点名百分号解码");
        checkEquals("203.0.113.10", node.server, "server");
        checkEquals(443, node.port, "port");
        checkEquals("00000000-0000-0000-0000-000000000000", node.uuid, "uuid");
        checkEquals("xtls-rprx-vision", node.flow, "flow");
        checkEquals("www.microsoft.com", node.sni, "sni");
        checkEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", node.publicKey, "pbk");
        checkEquals("0123456789abcdef", node.shortId, "sid");
        checkEquals("chrome", node.fingerprint, "fp");

        // 无端口/无 fp/无节点名时取默认值
        NodeConfig.Node defaults = NodeConfig.parseVlessLink(
                "vless://00000000-0000-0000-0000-000000000000@example.com"
                        + "?security=reality&sni=example.com&pbk=AAAA");
        checkEquals(443, defaults.port, "默认端口 443");
        checkEquals("chrome", defaults.fingerprint, "默认 fp=chrome");
        checkEquals("我的服务器", defaults.name, "默认节点名");
        checkEquals("", defaults.flow, "无 flow 为空");
        checkEquals("", defaults.shortId, "无 sid 为空");

        // ---- 解析拒绝 ----
        expectReject("https://example.com", "不是 vless://");
        expectReject("vless://not-a-uuid@203.0.113.10:443?security=reality"
                + "&sni=www.microsoft.com&pbk=AAAA", "UUID 无效");
        expectReject("vless://00000000-0000-0000-0000-000000000000@203.0.113.10:443"
                + "?security=tls&sni=www.microsoft.com&pbk=AAAA", "非 reality 拒绝");
        expectReject("vless://00000000-0000-0000-0000-000000000000@203.0.113.10:443"
                + "?security=reality&sni=www.microsoft.com", "缺 pbk 拒绝");
        expectReject("vless://00000000-0000-0000-0000-000000000000@203.0.113.10:443"
                + "?security=reality&pbk=AAAA", "缺 sni 拒绝");
        expectReject("vless://00000000-0000-0000-0000-000000000000@203.0.113.10:99999"
                + "?security=reality&sni=www.microsoft.com&pbk=AAAA", "端口越界拒绝");

        // ---- rule 配置 ----
        String rule = NodeConfig.buildConfig(node, "rule");
        contains(rule, "\"type\":\"tun\",\"tag\":\"tun-in\"", "tun 入站");
        contains(rule, "\"address\":[\"172.19.0.1/30\"]", "tun 只给 IPv4 地址");
        notContains(rule, "fdfe:dcba", "tun 无 IPv6 地址");
        contains(rule, "\"mtu\":1400,\"auto_route\":true,\"strict_route\":true,"
                + "\"stack\":\"system\"", "tun MTU 1400");
        contains(rule, "\"type\":\"vless\",\"tag\":\"proxy\",\"server\":\"203.0.113.10\","
                + "\"server_port\":443", "vless 出站");
        contains(rule, "\"flow\":\"xtls-rprx-vision\"", "flow 写入");
        contains(rule, "\"utls\":{\"enabled\":true,\"fingerprint\":\"chrome\"}", "utls");
        contains(rule, "\"reality\":{\"enabled\":true,\"public_key\":"
                + "\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\","
                + "\"short_id\":\"0123456789abcdef\"", "reality");
        contains(rule, "{\"type\":\"udp\",\"tag\":\"remote-dns\",\"server\":\"8.8.8.8\","
                + "\"detour\":\"proxy\"}", "remote dns 为 UDP 经代理");
        contains(rule, "\"final\":\"remote-dns\",\"strategy\":\"ipv4_only\"", "dns ipv4_only");
        contains(rule, "\"rules\":[{\"rule_set\":[\"geosite-cn\"],\"server\":\"local-dns\"}]",
                "dns 规则（rule 模式）");
        contains(rule, "{\"action\":\"sniff\"},{\"protocol\":\"dns\",\"action\":\"hijack-dns\"},"
                + "{\"ip_cidr\":[\"203.0.113.10/32\"],\"outbound\":\"direct\"},"
                + "{\"ip_is_private\":true,\"outbound\":\"direct\"}",
                "路由基础规则+服务器IP直连");
        contains(rule, "{\"rule_set\":[\"geoip-cn\",\"geosite-cn\"],\"outbound\":\"direct\"}",
                "国内直连规则");
        contains(rule, "\"tag\":\"geosite-cn\"", "geosite rule-set");
        contains(rule, "\"tag\":\"geoip-cn\"", "geoip rule-set");
        contains(rule, "\"download_detour\":\"proxy\",\"update_interval\":\"7d\"",
                "rule-set 下载走代理+7d更新");
        contains(rule, "\"final\":\"proxy\",\"auto_detect_interface\":true", "route final");
        contains(rule, "\"default_domain_resolver\":{\"server\":\"local-dns\"}", "域名解析器");
        contains(rule, "\"experimental\":{\"cache_file\":{\"enabled\":true,\"store_dns\":true}}", "cache_file+store_dns");

        // ---- global 配置 ----
        String global = NodeConfig.buildConfig(node, "global");
        notContains(global, "rule_set", "global 无 rule-set");
        notContains(global, "geosite-cn", "global 无 geosite");
        contains(global, "{\"ip_is_private\":true,\"outbound\":\"direct\"}",
                "global 私网仍直连");
        contains(global, "\"final\":\"proxy\"", "global final proxy");

        // ---- 无 flow 时省略字段 ----
        String noFlow = NodeConfig.buildConfig(defaults, "rule");
        notContains(noFlow, "\"flow\"", "无 flow 省略字段");
        contains(noFlow, "\"short_id\":\"\"", "无 sid 写空串");

        // ---- v2 稳定性字段 ----
        contains(rule, "\"connect_timeout\":\"10s\",\"tcp_keep_alive\":\"30s\"",
                "proxy 拨号超时+keepalive");
        contains(rule, "{\"type\":\"direct\",\"tag\":\"direct\","
                + "\"connect_timeout\":\"10s\"}", "direct 拨号超时");
        contains(global, "{\"ip_cidr\":[\"203.0.113.10/32\"],\"outbound\":\"direct\"}",
                "global 也有服务器直连");
        String withLog = NodeConfig.buildConfig(node, "rule", "/data/logs/sing-box.log");
        contains(withLog, "\"log\":{\"level\":\"info\",\"timestamp\":true,"
                + "\"output\":\"/data/logs/sing-box.log\"}", "日志落盘路径");
        notContains(rule, "\"output\"", "默认不写日志文件");
        // 域名服务器走 domain 直连规则
        String domainCfg = NodeConfig.buildConfig(defaults, "global");
        contains(domainCfg, "{\"domain\":[\"example.com\"],\"outbound\":\"direct\"}",
                "域名服务器直连规则");
        checkEquals(true, NodeConfig.isIpv4Literal("203.0.113.10"), "IPv4 字面量识别");
        checkEquals(false, NodeConfig.isIpv4Literal("example.com"), "域名非 IPv4");
        checkEquals(false, NodeConfig.isIpv4Literal("1.2.3"), "三段非 IPv4");

        // ---- JSON 转义 ----
        checkEquals("\"a\\\"b\\\\c\"", NodeConfig.jsonString("a\"b\\c"), "JSON 转义引号反斜杠");

        System.out.println("ALL TESTS PASSED (" + passed + " checks)");
    }

    private static void checkEquals(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": 期望 <" + expected + "> 实际 <" + actual + ">");
        }
        passed++;
        System.out.println("ok - " + label);
    }

    private static void contains(String text, String needle, String label) {
        if (!text.contains(needle)) {
            throw new AssertionError(label + ": 配置里找不到 " + needle + "\n" + text);
        }
        passed++;
        System.out.println("ok - " + label);
    }

    private static void notContains(String text, String needle, String label) {
        if (text.contains(needle)) {
            throw new AssertionError(label + ": 配置里不该有 " + needle + "\n" + text);
        }
        passed++;
        System.out.println("ok - " + label);
    }

    private static void expectReject(String link, String label) {
        try {
            NodeConfig.parseVlessLink(link);
        } catch (IllegalArgumentException e) {
            passed++;
            System.out.println("ok - " + label + "（" + e.getMessage() + "）");
            return;
        }
        throw new AssertionError(label + ": 应拒绝但解析成功了");
    }
}
