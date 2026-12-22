package xyz.turbomc.client.proxy;

import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * SOCKS5 客户端握手状态机（RFC 1928 + RFC 1929），纯字节处理、不依赖 Netty，便于单测。
 *
 * <p>用法：构造 → {@link #drainOutbound()} 取 greeting 发出 → 把收到的每一段字节交给
 * {@link #feed(byte[], int, int)} → 每次 feed 后再 drain（用户名密码子协商或 CONNECT 请求）。
 * {@link #status()} 变为 {@link Status#DONE} 后，{@link #leftover()} 是代理 CONNECT 回包之后
 * 多出来的字节（目标服务器提前发来的数据），必须原样转交上层；{@link Status#FAILED} 时
 * {@link #error()} 是给用户看的原因。</p>
 */
public final class Socks5Negotiation {
	public enum Status { NEED_INPUT, DONE, FAILED }

	private static final int VERSION = 0x05;
	private static final int METHOD_NO_AUTH = 0x00;
	private static final int METHOD_USER_PASS = 0x02;
	private static final int METHOD_NONE_ACCEPTABLE = 0xFF;
	private static final int CMD_CONNECT = 0x01;

	private enum State { WAIT_METHOD, WAIT_AUTH, WAIT_CONNECT, DONE, FAILED }

	private final byte[] user;
	private final byte[] pass;
	private final byte[] connectRequest;
	private final ByteArrayOutputStream outbound = new ByteArrayOutputStream(64);

	private State state = State.WAIT_METHOD;
	private byte[] buffer = new byte[64];
	private int start;
	private int end;
	private String error;

	/**
	 * @param target  真实目标（MC 已解析好的地址；未解析时按域名交给代理解析）
	 * @param username 用户名；null 表示不做用户名密码认证
	 * @param password 密码；user 非 null 时可为 null/空串
	 */
	public Socks5Negotiation(InetSocketAddress target, String username, String password) {
		if (target == null) {
			throw new IllegalArgumentException("目标地址不能为空");
		}
		this.user = username == null ? null : username.getBytes(StandardCharsets.UTF_8);
		this.pass = password == null ? null : password.getBytes(StandardCharsets.UTF_8);
		if (user != null) {
			if (user.length == 0 || user.length > 255) {
				throw new IllegalArgumentException("SOCKS5 用户名长度必须在 1–255 字节之间");
			}
			if (pass != null && pass.length > 255) {
				throw new IllegalArgumentException("SOCKS5 密码不能超过 255 字节");
			}
		} else if (pass != null) {
			throw new IllegalArgumentException("提供了密码却没有用户名");
		}
		this.connectRequest = buildConnectRequest(target);

		// greeting：有凭据时同时提供「无认证」与「用户名密码」，由代理挑；没凭据只提供「无认证」
		outbound.write(VERSION);
		if (user != null) {
			outbound.write(2);
			outbound.write(METHOD_NO_AUTH);
			outbound.write(METHOD_USER_PASS);
		} else {
			outbound.write(1);
			outbound.write(METHOD_NO_AUTH);
		}
	}

	private static byte[] buildConnectRequest(InetSocketAddress target) {
		ByteArrayOutputStream request = new ByteArrayOutputStream(32);
		request.write(VERSION);
		request.write(CMD_CONNECT);
		request.write(0x00);
		InetAddress address = target.getAddress();
		if (address instanceof Inet4Address || address instanceof Inet6Address) {
			byte[] raw = address.getAddress();
			request.write(raw.length == 4 ? 0x01 : 0x04);
			request.write(raw, 0, raw.length);
		} else {
			// MC 已解析地址时走上面的 IP 分支；ping 等未解析地址按域名交给代理解析
			String host = target.getHostString();
			if (host.startsWith("[") && host.endsWith("]")) {
				host = host.substring(1, host.length() - 1);
			}
			byte[] raw = host.getBytes(StandardCharsets.UTF_8);
			if (raw.length == 0 || raw.length > 255) {
				throw new IllegalArgumentException("目标域名长度超出 SOCKS5 域名字段上限（1–255 字节）");
			}
			request.write(0x03);
			request.write(raw.length);
			request.write(raw, 0, raw.length);
		}
		request.write((target.getPort() >> 8) & 0xFF);
		request.write(target.getPort() & 0xFF);
		return request.toByteArray();
	}

	/** 喂入代理发回的字节（可任意分片）；解析出下一步要发的内容可通过 {@link #drainOutbound()} 取走。 */
	public void feed(byte[] data, int off, int len) {
		if (data == null || len <= 0) {
			return;
		}
		append(data, off, len);
		pump();
	}

	public Status status() {
		return switch (state) {
			case DONE -> Status.DONE;
			case FAILED -> Status.FAILED;
			default -> Status.NEED_INPUT;
		};
	}

	/** 失败原因（仅 FAILED 时非 null）。 */
	public String error() {
		return error;
	}

	/** 取走累积的待发送字节并清空；没有时返回空数组。 */
	public byte[] drainOutbound() {
		if (outbound.size() == 0) {
			return new byte[0];
		}
		byte[] data = outbound.toByteArray();
		outbound.reset();
		return data;
	}

	/** DONE 之后尚未消费的字节（目标服务器的数据），只能取一次；消费后清空。 */
	public byte[] leftover() {
		int remaining = available();
		if (remaining <= 0) {
			return new byte[0];
		}
		byte[] data = new byte[remaining];
		System.arraycopy(buffer, start, data, 0, remaining);
		start = 0;
		end = 0;
		return data;
	}

	private void pump() {
		while (true) {
			if (state == State.WAIT_METHOD) {
				if (available() < 2) {
					return;
				}
				int ver = peek(0);
				int method = peek(1);
				consume(2);
				if (ver != VERSION) {
					fail("SOCKS5 代理回包版本错误: " + ver);
					return;
				}
				if (method == METHOD_NO_AUTH) {
					enqueueConnect();
				} else if (method == METHOD_USER_PASS) {
					if (user == null) {
						fail("代理要求用户名密码认证，但该账号的规则没有提供凭据");
						return;
					}
					// RFC 1929：VER(0x01) ULEN UNAME PLEN PASSWD
					outbound.write(0x01);
					outbound.write(user.length);
					outbound.write(user, 0, user.length);
					outbound.write(pass == null ? 0 : pass.length);
					if (pass != null) {
						outbound.write(pass, 0, pass.length);
					}
					state = State.WAIT_AUTH;
				} else if (method == METHOD_NONE_ACCEPTABLE) {
					fail("代理不接受客户端提供的认证方式（无认证 / 用户名密码）");
					return;
				} else {
					fail("代理选择了不支持的认证方式: 0x" + Integer.toHexString(method));
					return;
				}
			} else if (state == State.WAIT_AUTH) {
				if (available() < 2) {
					return;
				}
				int ver = peek(0);
				int code = peek(1);
				consume(2);
				if (ver != 0x01) {
					fail("用户名密码认证回包版本错误: " + ver);
					return;
				}
				if (code != 0x00) {
					fail("代理用户名密码认证失败（status=" + code + "）");
					return;
				}
				enqueueConnect();
			} else if (state == State.WAIT_CONNECT) {
				if (available() < 4) {
					return;
				}
				int ver = peek(0);
				int rep = peek(1);
				int atyp = peek(3);
				if (ver != VERSION) {
					fail("SOCKS5 CONNECT 回包版本错误: " + ver);
					return;
				}
				if (rep != 0x00) {
					fail("代理 CONNECT 失败: " + replyText(rep));
					return;
				}
				int addrLen;
				if (atyp == 0x01) {
					addrLen = 4;
				} else if (atyp == 0x04) {
					addrLen = 16;
				} else if (atyp == 0x03) {
					if (available() < 5) {
						return;
					}
					addrLen = 1 + peek(4);
				} else {
					fail("SOCKS5 CONNECT 回包的地址类型不支持: 0x" + Integer.toHexString(atyp));
					return;
				}
				int total = 4 + addrLen + 2; // VER REP RSV ATYP + BND.ADDR + BND.PORT
				if (available() < total) {
					return;
				}
				consume(total);
				state = State.DONE;
				return;
			} else {
				return;
			}
		}
	}

	private void enqueueConnect() {
		outbound.write(connectRequest, 0, connectRequest.length);
		state = State.WAIT_CONNECT;
	}

	private void fail(String message) {
		error = message;
		state = State.FAILED;
	}

	private int available() {
		return end - start;
	}

	private int peek(int index) {
		return buffer[start + index] & 0xFF;
	}

	private void consume(int count) {
		start += count;
		if (start >= end) {
			start = 0;
			end = 0;
		}
	}

	private void append(byte[] data, int off, int len) {
		int remaining = end - start;
		if (remaining + len > buffer.length) {
			if (start > 0) {
				System.arraycopy(buffer, start, buffer, 0, remaining);
				start = 0;
				end = remaining;
			}
			int needed = remaining + len;
			if (needed > buffer.length) {
				int capacity = buffer.length;
				while (capacity < needed) {
					capacity <<= 1;
				}
				byte[] grown = new byte[capacity];
				System.arraycopy(buffer, 0, grown, 0, end);
				buffer = grown;
			}
		}
		System.arraycopy(data, off, buffer, end, len);
		end += len;
	}

	private static String replyText(int rep) {
		return switch (rep) {
			case 0x01 -> "general SOCKS server failure（0x01）";
			case 0x02 -> "connection not allowed by ruleset（0x02）";
			case 0x03 -> "network unreachable（0x03）";
			case 0x04 -> "host unreachable（0x04）";
			case 0x05 -> "connection refused（0x05）";
			case 0x06 -> "TTL expired（0x06）";
			case 0x07 -> "command not supported（0x07）";
			case 0x08 -> "address type not supported（0x08）";
			default -> "rep=0x" + Integer.toHexString(rep);
		};
	}
}
