// 小满专线：vless:// 链接解析 + sing-box 配置生成（共享逻辑）
// Windows 端直接 require 本文件；安卓端有等价的 Java 实现（NodeConfig.java），改这里记得同步那边。
'use strict';

/**
 * 解析 vless:// 链接。
 * 形如 vless://uuid@host:443?encryption=none&flow=xtls-rprx-vision&security=reality
 *      &sni=www.microsoft.com&fp=chrome&pbk=XXX&sid=XXX&type=tcp#节点名
 * 只接受 Reality 节点（本应用只连用户自建的这一台）。
 */
function parseVlessLink(link) {
  if (typeof link !== 'string') throw new Error('链接为空');
  const text = link.trim();
  if (!text.toLowerCase().startsWith('vless://')) {
    throw new Error('不是 vless:// 链接，请粘贴服务器生成的完整链接');
  }
  let url;
  try {
    url = new URL(text);
  } catch (e) {
    throw new Error('链接格式不正确，解析失败');
  }
  const uuid = decodeURIComponent(url.username || '');
  const server = url.hostname || '';
  const port = parseInt(url.port || '443', 10);
  const q = url.searchParams;
  const security = (q.get('security') || '').toLowerCase();
  const publicKey = q.get('pbk') || '';
  const shortId = q.get('sid') || '';
  const sni = q.get('sni') || q.get('peer') || '';
  const flow = q.get('flow') || '';
  const fingerprint = q.get('fp') || 'chrome';
  let name = '';
  try { name = decodeURIComponent((url.hash || '').replace(/^#/, '')); } catch (e) { name = ''; }

  if (!/^[0-9a-fA-F-]{36}$/.test(uuid)) throw new Error('链接里缺少有效的 UUID');
  if (!server) throw new Error('链接里缺少服务器地址');
  if (!port || port < 1 || port > 65535) throw new Error('链接里端口不正确');
  if (security !== 'reality') throw new Error('只支持 Reality 节点（security=reality）');
  if (!publicKey) throw new Error('链接里缺少 Reality 公钥（pbk）');
  if (!sni) throw new Error('链接里缺少 SNI');

  return {
    name: name || '我的服务器',
    server,
    port,
    uuid,
    flow,
    sni,
    publicKey,
    shortId,
    fingerprint,
  };
}

/**
 * 生成 sing-box 配置。
 * node: parseVlessLink 的结果
 * mode: 'rule'（国内直连）| 'global'（全部走代理，局域网除外）
 * platform: 'android' | 'windows'
 */
// 服务器地址直连规则：IP 字面量用 ip_cidr，域名用 domain
function serverDirectRule(server) {
  if (/^\d{1,3}(\.\d{1,3}){3}$/.test(server)) {
    return { ip_cidr: [server + '/32'], outbound: 'direct' };
  }
  if (server.indexOf(':') >= 0) {
    return { ip_cidr: [server + '/128'], outbound: 'direct' };
  }
  return { domain: [server], outbound: 'direct' };
}

function buildConfig(node, mode, platform, options) {
  const logOutput = options && options.logOutput ? options.logOutput : '';
  const ruleMode = mode !== 'global';

  // 远程 DNS 用 UDP 经代理而非 DoH：DoH 是经代理的一条长连接，连接一死
  // 全网 DNS 瘫痪（表现为“没网、断开重连又好”）；UDP 每查询独立封装，
  // 无长连接单点，代理抖动后下一次查询自动走新连接。
  const dnsServers = [
    { type: 'udp', tag: 'remote-dns', server: '8.8.8.8', detour: 'proxy' },
    { type: 'local', tag: 'local-dns' },
  ];
  const dns = {
    servers: dnsServers,
    final: 'remote-dns',
    // 服务器大概率无 IPv6 出口：只查 A 记录，避免 v6 连接长时间挂起
    strategy: 'ipv4_only',
  };
  if (ruleMode) {
    dns.rules = [{ rule_set: ['geosite-cn'], server: 'local-dns' }];
  }

  const routeRules = [
    { action: 'sniff' },
    { protocol: 'dns', action: 'hijack-dns' },
    // 服务器自身直连：防回环，也保证延迟探测/重连拨号不绕代理
    serverDirectRule(node.server),
    { ip_is_private: true, outbound: 'direct' },
  ];
  if (ruleMode) {
    routeRules.push({ rule_set: ['geoip-cn', 'geosite-cn'], outbound: 'direct' });
  }

  const config = {
    log: logOutput
      ? { level: 'info', timestamp: true, output: logOutput }
      : { level: 'info', timestamp: true },
    dns,
    inbounds: [
      {
        type: 'tun',
        tag: 'tun-in',
        // 只给 IPv4 地址（无 v6 出口时 v6 流量进 TUN 只会挂起）；
        // MTU 1400 避开移动网 PMTU 黑洞（9000 会让部分站点挂死无响应）
        address: ['172.19.0.1/30'],
        mtu: 1400,
        auto_route: true,
        strict_route: true,
        stack: 'system',
      },
    ],
    outbounds: [
      {
        type: 'vless',
        tag: 'proxy',
        server: node.server,
        server_port: node.port,
        uuid: node.uuid,
        flow: node.flow || undefined,
        // 拨号超时 + TCP keepalive：及时发现 NAT 映射失效/半开连接
        connect_timeout: '10s',
        tcp_keep_alive: '30s',
        tls: {
          enabled: true,
          server_name: node.sni,
          utls: { enabled: true, fingerprint: node.fingerprint || 'chrome' },
          reality: {
            enabled: true,
            public_key: node.publicKey,
            short_id: node.shortId || '',
          },
        },
      },
      { type: 'direct', tag: 'direct', connect_timeout: '10s' },
    ],
    route: {
      rules: routeRules,
      final: 'proxy',
      auto_detect_interface: true,
      default_domain_resolver: { server: 'local-dns' },
    },
    experimental: {
      // store_dns：DNS 缓存落盘，代理短暂抖动时已解析域名仍可用
      cache_file: { enabled: true, store_dns: true },
    },
  };

  if (ruleMode) {
    config.route.rule_set = [
      {
        type: 'remote',
        tag: 'geosite-cn',
        format: 'binary',
        url: 'https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-cn.srs',
        download_detour: 'proxy',
        update_interval: '7d',
      },
      {
        type: 'remote',
        tag: 'geoip-cn',
        format: 'binary',
        url: 'https://raw.githubusercontent.com/SagerNet/sing-geoip/rule-set/geoip-cn.srs',
        download_detour: 'proxy',
        update_interval: '7d',
      },
    ];
  }

  return config;
}

module.exports = { parseVlessLink, buildConfig };
