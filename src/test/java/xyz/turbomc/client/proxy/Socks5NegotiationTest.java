package xyz.turbomc.client.proxy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Socks5Negotiation 单测：RFC 1928 方法协商 / RFC 1929 认证 / CONNECT 回包 / 分片与失败路径。 */
class Socks5NegotiationTest {

	private static final byte[] REPLY_OK_IPV4 = bytes(5, 0, 0, 1, 0, 0, 0, 0, 0, 0);
	private static final byte[] CONNECT_V4 = bytes(5, 1, 0, 1, 10, 0, 0, 5, 0x63, 0xDD); // 10.0.0.5:25565

	private static byte[] bytes(int... values) {
		byte[] out = new byte[values.length];
		for (int i = 0; i < values.length; i++) {
			out[i] = (byte) values[i];
		}
		return out;
	}

	private static InetSocketAddress ipv4Target() throws UnknownHostException {
		return new InetSocketAddress(InetAddress.getByAddress(new byte[]{10, 0, 0, 5}), 25565);
	}

	private static Socks5Negotiation started(InetSocketAddress target, String user, String pass) {
		Socks5Negotiation n = new Socks5Negotiation(target, user, pass);
		n.drainOutbound(); // greeting
		return n;
	}

	@Test
	@DisplayName("greeting：无凭据只提供 0x00，有凭据同时提供 0x00 与 0x02")
	void greeting() throws Exception {
		Socks5Negotiation noAuth = new Socks5Negotiation(ipv4Target(), null, null);
		assertArrayEquals(bytes(5, 1, 0), noAuth.drainOutbound());
		assertEquals(Socks5Negotiation.Status.NEED_INPUT, noAuth.status());
		assertArrayEquals(new byte[0], noAuth.drainOutbound());

		Socks5Negotiation withAuth = new Socks5Negotiation(ipv4Target(), "user", "pw");
		assertArrayEquals(bytes(5, 2, 0, 2), withAuth.drainOutbound());
	}

	@Test
	@DisplayName("无认证全流程：greeting → 选 0x00 → CONNECT → 成功")
	void fullFlowNoAuth() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), null, null);
		n.feed(bytes(5, 0), 0, 2);
		assertEquals(Socks5Negotiation.Status.NEED_INPUT, n.status());
		assertArrayEquals(CONNECT_V4, n.drainOutbound());

		n.feed(REPLY_OK_IPV4, 0, REPLY_OK_IPV4.length);
		assertEquals(Socks5Negotiation.Status.DONE, n.status());
		assertArrayEquals(new byte[0], n.drainOutbound());
		assertArrayEquals(new byte[0], n.leftover());
	}

	@Test
	@DisplayName("认证全流程：选 0x02 → RFC 1929 子协商 → CONNECT → 成功")
	void fullFlowWithAuth() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), "user", "pw");
		n.feed(bytes(5, 2), 0, 2);
		// VER=1, ULEN=4, "user", PLEN=2, "pw"
		assertArrayEquals(bytes(1, 4, 'u', 's', 'e', 'r', 2, 'p', 'w'), n.drainOutbound());
		assertEquals(Socks5Negotiation.Status.NEED_INPUT, n.status());

		n.feed(bytes(1, 0), 0, 2);
		assertArrayEquals(CONNECT_V4, n.drainOutbound());

		n.feed(REPLY_OK_IPV4, 0, REPLY_OK_IPV4.length);
		assertEquals(Socks5Negotiation.Status.DONE, n.status());
	}

	@Test
	@DisplayName("代理选 0x00 时即使带了凭据也直接进入 CONNECT")
	void proxyMayChooseNoAuth() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), "user", "pw");
		n.feed(bytes(5, 0), 0, 2);
		assertArrayEquals(CONNECT_V4, n.drainOutbound());
		assertEquals(Socks5Negotiation.Status.NEED_INPUT, n.status());
	}

	@Test
	@DisplayName("逐字节喂入（最坏分片）：状态机始终正确推进")
	void byteByByteFragmentation() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), "user", "pw");
		byte[] stream = bytes(5, 2, 1, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0);
		int connectSentAt = -1;
		int connectReplyDoneAt = -1;
		for (int i = 0; i < stream.length; i++) {
			n.feed(stream, i, 1);
			byte[] out = n.drainOutbound();
			if (connectSentAt < 0 && out.length == CONNECT_V4.length) {
				connectSentAt = i;
				assertArrayEquals(CONNECT_V4, out);
			}
			if (n.status() == Socks5Negotiation.Status.DONE) {
				connectReplyDoneAt = i;
				break;
			}
		}
		// 第 0 字节只进了方法回包一半；第 1 字节凑齐 (5,2) 触发认证请求；第 3 字节凑齐 (1,0) 触发 CONNECT；
		// 最后一位（第 13 字节）收完 CONNECT 回包才 DONE
		assertEquals(3, connectSentAt);
		assertEquals(13, connectReplyDoneAt);
		assertEquals(Socks5Negotiation.Status.DONE, n.status());
	}

	@Test
	@DisplayName("CONNECT 回包后多出来的字节：作为 leftover 原样交出，只取一次")
	void leftoverBytes() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), null, null);
		n.feed(bytes(5, 0), 0, 2);
		n.drainOutbound();
		byte[] replyAndData = bytes(5, 0, 0, 1, 1, 2, 3, 4, 0x1F, 0x90, 0xAA, 0xBB, 0xCC);
		n.feed(replyAndData, 0, replyAndData.length);
		assertEquals(Socks5Negotiation.Status.DONE, n.status());
		assertArrayEquals(bytes(0xAA, 0xBB, 0xCC), n.leftover());
		assertArrayEquals(new byte[0], n.leftover());
	}

	@Test
	@DisplayName("目标地址编码：域名用 ATYP=3，IPv6 用 ATYP=4")
	void encodesDomainAndIpv6Targets() throws Exception {
		Socks5Negotiation domain = started(
				InetSocketAddress.createUnresolved("mc.example.com", 25565), null, null);
		domain.feed(bytes(5, 0), 0, 2);
		byte[] domainConnect = domain.drainOutbound();
		byte[] expectedDomain = new byte[4 + 1 + "mc.example.com".length() + 2];
		expectedDomain[0] = 5;
		expectedDomain[1] = 1;
		expectedDomain[2] = 0;
		expectedDomain[3] = 3;
		expectedDomain[4] = (byte) "mc.example.com".length();
		System.arraycopy("mc.example.com".getBytes(), 0, expectedDomain, 5, "mc.example.com".length());
		expectedDomain[expectedDomain.length - 2] = 0x63;
		expectedDomain[expectedDomain.length - 1] = (byte) 0xDD;
		assertArrayEquals(expectedDomain, domainConnect);

		byte[] ipv6 = new byte[16];
		ipv6[0] = 0x20;
		ipv6[15] = 0x01;
		Socks5Negotiation v6 = started(
				new InetSocketAddress(InetAddress.getByAddress(ipv6), 25565), null, null);
		v6.feed(bytes(5, 0), 0, 2);
		byte[] v6Connect = v6.drainOutbound();
		assertEquals(4 + 16 + 2, v6Connect.length);
		assertArrayEquals(bytes(5, 1, 0, 4), new byte[]{v6Connect[0], v6Connect[1], v6Connect[2], v6Connect[3]});
		assertEquals(0x20, v6Connect[4] & 0xFF);
		assertEquals(0x01, v6Connect[19] & 0xFF);
	}

	@Test
	@DisplayName("服务器先把剩余数据推过来：CONNECT 回包的域名地址（ATYP=3）要能完整跳过")
	void domainBindAddressInReply() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), null, null);
		n.feed(bytes(5, 0), 0, 2);
		n.drainOutbound();
		// VER REP RSV ATYP=3 LEN=3 "abc" PORT=80，然后一个数据字节 0x7E
		byte[] reply = bytes(5, 0, 0, 3, 3, 'a', 'b', 'c', 0, 80, 0x7E);
		n.feed(reply, 0, reply.length);
		assertEquals(Socks5Negotiation.Status.DONE, n.status());
		assertArrayEquals(bytes(0x7E), n.leftover());
	}

	@Test
	@DisplayName("认证失败 / 没有可用认证方式 / 方法回包版本错误")
	void authFailurePaths() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), "user", "pw");
		n.feed(bytes(5, 0xFF), 0, 2);
		assertEquals(Socks5Negotiation.Status.FAILED, n.status());
		assertTrue(n.error().contains("认证方式"), n.error());

		Socks5Negotiation none = started(ipv4Target(), null, null);
		none.feed(bytes(5, 0x02), 0, 2);
		assertEquals(Socks5Negotiation.Status.FAILED, none.status());
		assertTrue(none.error().contains("没有提供凭据"), none.error());

		Socks5Negotiation unknown = started(ipv4Target(), null, null);
		unknown.feed(bytes(5, 0x01), 0, 2);
		assertEquals(Socks5Negotiation.Status.FAILED, unknown.status());
		assertTrue(unknown.error().contains("不支持的认证方式"), unknown.error());

		Socks5Negotiation badVersion = started(ipv4Target(), null, null);
		badVersion.feed(bytes(4, 0), 0, 2);
		assertEquals(Socks5Negotiation.Status.FAILED, badVersion.status());
		assertTrue(badVersion.error().contains("版本错误"), badVersion.error());
	}

	@Test
	@DisplayName("用户名密码被拒 / 子协商版本错误")
	void userPassRejected() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), "user", "wrong");
		n.feed(bytes(5, 2), 0, 2);
		n.drainOutbound();
		n.feed(bytes(1, 1), 0, 2);
		assertEquals(Socks5Negotiation.Status.FAILED, n.status());
		assertTrue(n.error().contains("认证失败"), n.error());

		Socks5Negotiation bad = started(ipv4Target(), "user", "pw");
		bad.feed(bytes(5, 2), 0, 2);
		bad.drainOutbound();
		bad.feed(bytes(9, 0), 0, 2);
		assertEquals(Socks5Negotiation.Status.FAILED, bad.status());
		assertTrue(bad.error().contains("版本错误"), bad.error());
	}

	@Test
	@DisplayName("CONNECT 被代理拒绝（含常见 REP 码）/ 地址类型非法 / 回包版本错误")
	void connectFailurePaths() throws Exception {
		Socks5Negotiation refused = started(ipv4Target(), null, null);
		refused.feed(bytes(5, 0), 0, 2);
		refused.drainOutbound();
		refused.feed(bytes(5, 5, 0, 1, 0, 0, 0, 0, 0, 0), 0, 10);
		assertEquals(Socks5Negotiation.Status.FAILED, refused.status());
		assertTrue(refused.error().contains("connection refused"), refused.error());

		Socks5Negotiation notAllowed = started(ipv4Target(), null, null);
		notAllowed.feed(bytes(5, 0), 0, 2);
		notAllowed.drainOutbound();
		notAllowed.feed(bytes(5, 2, 0, 1, 0, 0, 0, 0, 0, 0), 0, 10);
		assertEquals(Socks5Negotiation.Status.FAILED, notAllowed.status());
		assertTrue(notAllowed.error().contains("ruleset"), notAllowed.error());

		Socks5Negotiation badAtyp = started(ipv4Target(), null, null);
		badAtyp.feed(bytes(5, 0), 0, 2);
		badAtyp.drainOutbound();
		badAtyp.feed(bytes(5, 0, 0, 9, 0), 0, 5);
		assertEquals(Socks5Negotiation.Status.FAILED, badAtyp.status());
		assertTrue(badAtyp.error().contains("地址类型"), badAtyp.error());

		Socks5Negotiation badVersion = started(ipv4Target(), null, null);
		badVersion.feed(bytes(5, 0), 0, 2);
		badVersion.drainOutbound();
		badVersion.feed(bytes(4, 0, 0, 1), 0, 4);
		assertEquals(Socks5Negotiation.Status.FAILED, badVersion.status());
		assertTrue(badVersion.error().contains("版本错误"), badVersion.error());
	}

	@Test
	@DisplayName("CONNECT 回包分批到达：不足字段长度时保持 NEED_INPUT，不误判成功")
	void partialReplyWaits() throws Exception {
		Socks5Negotiation n = started(ipv4Target(), null, null);
		n.feed(bytes(5, 0), 0, 2);
		n.drainOutbound();
		byte[] reply = bytes(5, 0, 0, 3, 4, 1, 2, 3, 4, 0x12, 0x34);
		for (int i = 0; i < reply.length - 1; i++) {
			n.feed(reply, i, 1);
			assertEquals(Socks5Negotiation.Status.NEED_INPUT, n.status(),
					"在回包不完整时不应提前完成/失败（已喂入 " + (i + 1) + " 字节）");
			assertFalse(n.status() == Socks5Negotiation.Status.DONE);
		}
		n.feed(reply, reply.length - 1, 1);
		assertEquals(Socks5Negotiation.Status.DONE, n.status());
	}

	@Test
	@DisplayName("构造参数校验：目标为空、凭据长度、有密码无用户名")
	void constructorValidation() throws Exception {
		assertThrows(IllegalArgumentException.class, () -> new Socks5Negotiation(null, null, null));
		assertThrows(IllegalArgumentException.class, () -> new Socks5Negotiation(ipv4Target(), "u", "x".repeat(256)));
		assertThrows(IllegalArgumentException.class, () -> new Socks5Negotiation(ipv4Target(), null, "p"));
		assertThrows(IllegalArgumentException.class, () -> new Socks5Negotiation(ipv4Target(), "", null));
		assertThrows(IllegalArgumentException.class,
				() -> new Socks5Negotiation(InetSocketAddress.createUnresolved("x".repeat(300), 25565), null, null));
	}
}
