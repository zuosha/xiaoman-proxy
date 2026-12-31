// 配置生成逻辑测试（假参数，不含任何真实节点信息）
// 运行：node test/config.test.js
// 可选：SING_BOX=/path/to/sing-box node test/config.test.js  → 额外跑 sing-box check
'use strict';
const assert = require('assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFileSync } = require('child_process');
const { parseVlessLink, buildConfig } = require('../shared/config.js');

// 假参数：UUID 为全零占位，公钥为 43 字符 base64url 占位
const FAKE_LINK =
  'vless://00000000-0000-4000-8000-000000000000@203.0.113.10:443' +
  '?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com' +
  '&fp=chrome&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=0123abcd&type=tcp' +
  '#' + encodeURIComponent('测试节点');

let passed = 0;
function ok(name, fn) {
  fn();
  passed++;
  console.log('ok -', name);
}

ok('解析标准 Reality 链接', () => {
  const n = parseVlessLink(FAKE_LINK);
  assert.strictEqual(n.server, '203.0.113.10');
  assert.strictEqual(n.port, 443);
  assert.strictEqual(n.uuid, '00000000-0000-4000-8000-000000000000');
  assert.strictEqual(n.flow, 'xtls-rprx-vision');
  assert.strictEqual(n.sni, 'www.microsoft.com');
  assert.strictEqual(n.shortId, '0123abcd');
  assert.strictEqual(n.name, '测试节点');
});

ok('拒绝非 vless 链接', () => {
  assert.throws(() => parseVlessLink('ss://whatever'), /vless/);
  assert.throws(() => parseVlessLink(''), /vless/);
});

ok('拒绝非 Reality 节点', () => {
  assert.throws(
    () => parseVlessLink(FAKE_LINK.replace('security=reality', 'security=tls')),
    /Reality/
  );
});

ok('拒绝缺 pbk 的链接', () => {
  assert.throws(
    () => parseVlessLink(FAKE_LINK.replace(/&pbk=[^&]+/, '')),
    /pbk/
  );
});

ok('规则模式含国内直连 rule-set', () => {
  const cfg = buildConfig(parseVlessLink(FAKE_LINK), 'rule', 'windows');
  const tags = cfg.route.rule_set.map((r) => r.tag);
  assert.deepStrictEqual(tags.sort(), ['geoip-cn', 'geosite-cn']);
  assert.strictEqual(cfg.route.final, 'proxy');
  assert.strictEqual(cfg.inbounds[0].type, 'tun');
  assert.strictEqual(cfg.outbounds[0].tls.reality.enabled, true);
});

ok('v2 稳定性配置（MTU/IPv4/DNS/直连/拨号）', () => {
  const cfg = buildConfig(parseVlessLink(FAKE_LINK), 'rule', 'android');
  assert.strictEqual(cfg.inbounds[0].mtu, 1400);
  assert.deepStrictEqual(cfg.inbounds[0].address, ['172.19.0.1/30']);
  assert.strictEqual(cfg.dns.strategy, 'ipv4_only');
  assert.deepStrictEqual(cfg.dns.servers[0],
    { type: 'udp', tag: 'remote-dns', server: '8.8.8.8', detour: 'proxy' });
  assert.deepStrictEqual(cfg.route.rules[2],
    { ip_cidr: ['203.0.113.10/32'], outbound: 'direct' });
  assert.strictEqual(cfg.outbounds[0].connect_timeout, '10s');
  assert.strictEqual(cfg.outbounds[0].tcp_keep_alive, '30s');
  assert.strictEqual(cfg.route.rule_set[0].update_interval, '7d');
  assert.strictEqual(cfg.experimental.cache_file.store_dns, true);
  const withLog = buildConfig(parseVlessLink(FAKE_LINK), 'rule', 'android',
    { logOutput: '/tmp/sing-box.log' });
  assert.strictEqual(withLog.log.output, '/tmp/sing-box.log');
  const domain = buildConfig(
    parseVlessLink(FAKE_LINK.replace('203.0.113.10', 'example.com')),
    'global', 'android');
  assert.deepStrictEqual(domain.route.rules[2],
    { domain: ['example.com'], outbound: 'direct' });
});

ok('全局模式无 rule-set、DNS 全走远程', () => {
  const cfg = buildConfig(parseVlessLink(FAKE_LINK), 'global', 'android');
  assert.strictEqual(cfg.route.rule_set, undefined);
  assert.strictEqual(cfg.dns.rules, undefined);
  assert.strictEqual(cfg.dns.final, 'remote-dns');
});

if (process.env.SING_BOX) {
  for (const mode of ['rule', 'global']) {
    for (const platform of ['android', 'windows']) {
      ok(`sing-box check (${mode}/${platform})`, () => {
        const cfg = buildConfig(parseVlessLink(FAKE_LINK), mode, platform);
        const file = path.join(os.tmpdir(), `xiaoman-test-${mode}-${platform}.json`);
        fs.writeFileSync(file, JSON.stringify(cfg, null, 2));
        execFileSync(process.env.SING_BOX, ['check', '-c', file], { stdio: 'pipe' });
      });
    }
  }
} else {
  console.log('skip - sing-box check（未设置 SING_BOX 环境变量）');
}

console.log(`\n全部通过：${passed} 项`);
