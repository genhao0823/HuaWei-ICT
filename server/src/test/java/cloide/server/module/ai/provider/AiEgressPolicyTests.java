package cloide.server.module.ai.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloide.server.config.AppProperties;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 验证 AI 个人 Provider 出站地址策略（SSRF 防护）：IP 字面量/域名解析的受限地址
 * 全量拦截，allow-private 开关放行内网网关场景，解析失败按 fail-closed 处理。
 */
class AiEgressPolicyTests {

    private AppProperties appProperties;
    private AiEgressPolicy policy;

    @BeforeEach
    void setUp() {
        appProperties = new AppProperties();
        // 默认即 deny-private：显式赋值以表达用例前置，避免依赖字段默认值。
        appProperties.getAi().setUserProviderEgressPolicy("deny-private");
        policy = new AiEgressPolicy(appProperties);
    }

    /** 公网 IP 字面量直接放行（不经过 DNS）。 */
    @Test
    void publicIpLiteralShouldBeAllowed() {
        assertTrue(policy.check("https://93.184.216.34/v1").allowed());
    }

    /** 环回/私网/云 metadata/ULA/组播/未指定地址的 IPv4 字面量全部拦截。 */
    @Test
    void restrictedIpv4LiteralsShouldBeBlocked() {
        assertTrue(policy.check("https://127.0.0.1/v1").reason().contains("受限地址"));
        assertTrue(policy.check("https://10.1.2.3/v1").reason().contains("受限地址"));
        assertTrue(policy.check("https://172.16.0.9/v1").reason().contains("受限地址"));
        assertTrue(policy.check("https://192.168.1.1/v1").reason().contains("受限地址"));
        assertTrue(policy.check("https://0.0.0.0/v1").reason().contains("受限地址"));
        assertTrue(policy.check("https://169.254.169.254/latest/meta-data").reason().contains("受限地址"));
        assertTrue(policy.check("https://100.100.100.200/v1").reason().contains("受限地址"));
        // 非常规进制写法（0177.0.0.1 等）的解析结果随 JDK 版本语义变化，但 Java 校验与
        // 连接使用同一 getByName 结果，语义自洽，不在此做平台相关断言。
    }

    /** IPv6 环回、ULA 与云 metadata v6 字面量全部拦截。 */
    @Test
    void restrictedIpv6LiteralsShouldBeBlocked() {
        assertTrue(policy.check("https://[::1]/v1").reason().contains("受限地址"));
        assertTrue(policy.check("https://[fd00::1]/v1").reason().contains("受限地址"));
        assertTrue(policy.check("https://[fe80::1]/v1").reason().contains("受限地址"));
        assertTrue(policy.check("https://[fd00:ec2::254]/v1").reason().contains("受限地址"));
    }

    /** 0.0.0.0/8 的两端均拦截，紧邻网段外的公网地址不受影响。 */
    @Test
    void zeroIpv4RangeBoundariesShouldBeBlocked() {
        assertFalse(policy.check("https://0.0.0.0/v1").allowed());
        assertFalse(policy.check("https://0.255.255.255/v1").allowed());
        assertTrue(policy.check("https://1.0.0.0/v1").allowed());
    }

    /** CGNAT 100.64.0.0/10 的上下边界与两侧相邻地址分别拦截、放行。 */
    @Test
    void cgnatIpv4RangeBoundariesShouldBeBlocked() {
        assertFalse(policy.check("https://100.64.0.0/v1").allowed());
        assertFalse(policy.check("https://100.127.255.255/v1").allowed());
        assertTrue(policy.check("https://100.63.255.255/v1").allowed());
        assertTrue(policy.check("https://100.128.0.0/v1").allowed());
    }

    /** 基准测试 198.18.0.0/15 的上下边界与两侧相邻地址分别拦截、放行。 */
    @Test
    void benchmarkingIpv4RangeBoundariesShouldBeBlocked() {
        assertFalse(policy.check("https://198.18.0.0/v1").allowed());
        assertFalse(policy.check("https://198.19.255.255/v1").allowed());
        assertTrue(policy.check("https://198.17.255.255/v1").allowed());
        assertTrue(policy.check("https://198.20.0.0/v1").allowed());
    }

    /** NAT64 well-known 64:ff9b::/96 只覆盖本网段，不能误伤前后相邻地址。 */
    @Test
    void nat64Ipv6RangeBoundariesShouldBeBlocked() {
        assertFalse(policy.check("https://[64:ff9b::]/v1").allowed());
        assertFalse(policy.check("https://[64:ff9b::ffff:ffff]/v1").allowed());
        assertTrue(policy.check("https://[64:ff9a:ffff:ffff:ffff:ffff:ffff:ffff]/v1").allowed());
        assertTrue(policy.check("https://[64:ff9b:0:1::]/v1").allowed());
    }

    /** IPv4 映射写法按内嵌地址执行全部已有与新增检查，公共映射地址仍可放行。 */
    @Test
    void ipv4MappedRestrictedLiteralsShouldBeBlocked() {
        for (String address : List.of(
                "::ffff:127.0.0.1", "::ffff:10.1.2.3", "::ffff:169.254.169.254",
                "::ffff:0.1.2.3", "::ffff:100.64.0.1", "::ffff:198.19.255.255")) {
            assertFalse(policy.check("https://[" + address + "]/v1").allowed(), address);
        }
        assertTrue(policy.check("https://[::ffff:93.184.216.34]/v1").allowed());
    }

    /** localhost 域名经解析落在环回地址，必须拦截。 */
    @Test
    void localhostHostnameShouldBeBlocked() {
        assertFalse(policy.check("https://localhost/v1").allowed());
    }

    /** 无法解析的域名按 fail-closed 拦截（注入确定性失败解析器：本机 DNS 存在 NXDOMAIN 劫持）。 */
    @Test
    void unresolvableHostnameShouldBeBlocked() {
        AiEgressPolicy failingResolverPolicy = new AiEgressPolicy(appProperties) {
            @Override
            java.net.InetAddress[] resolveAllByName(String host) throws java.net.UnknownHostException {
                throw new java.net.UnknownHostException(host);
            }
        };
        assertTrue(failingResolverPolicy.check("https://nonexistent.invalid/v1").reason().contains("无法解析"));
    }

    /** allow-private 开关直接放行私网地址：内网网关场景由运维显式选择。 */
    @Test
    void allowPrivatePolicyShouldPermitPrivateAddresses() {
        appProperties.getAi().setUserProviderEgressPolicy("allow-private");
        assertTrue(policy.check("https://10.0.0.5:8443/v1").allowed());
        assertTrue(policy.check("https://192.168.10.20/v1").allowed());
    }
}
