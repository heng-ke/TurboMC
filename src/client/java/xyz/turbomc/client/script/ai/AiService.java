package xyz.turbomc.client.script.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import xyz.turbomc.TurboLog;

/** 大模型请求与会话管理：网络在 Java 侧异步提交（Rhino 无 fetch/Worker，密钥不进 sb3），脚本线程由 requestWaitUntil+poll 挂起；不引用 Minecraft 类型，配置经 provider 注入以便纯 JVM 测试。 */
public final class AiService {
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/ai");
	private static final AiService INSTANCE = new AiService();

	/**
	 * 单次请求的输入上限（字符）。
	 *
	 * <p>不是为了省 token，而是防止脚本把整张列表或长段日志拼进去：超出模型上下文时
	 * 接口返回 400，整轮失败，原因还埋在响应体里。8000 字符对聊天场景绰绰有余。</p>
	 */
	private static final int MAX_PROMPT_CHARS = 8000;
	/**
	 * 单次响应体的读取上限。
	 *
	 * <p>正常 {@code chat/completions} 响应远小于此（{@code maxTokens} 默认 300），4 MB 是
	 * 「可把 maxTokens 调到很大」与「错误配置指向大文件」之间的折中：不是为了省内存，
	 * 而是不让一个可配的 URL 决定堆的上限。</p>
	 */
	private static final int MAX_RESPONSE_BYTES = 4 << 20;
	/** 并发上限的硬顶：配置里再大也按这个算，避免脚本写错时开出几十个线程。 */
	private static final int MAX_CONCURRENT_LIMIT = 16;

	/** 单次请求配置快照：baseUrl 不含 /chat/completions，apiKey 可为空，model 空视为未配置；historyTurns <= 0 不带历史。 */
	public record Settings(String baseUrl, String apiKey, String model, double temperature,
						   int maxTokens, int timeoutMs, int historyTurns, int maxConcurrent) {

		/** 未配置时的占位值：任何积木调用都会立刻失败，不产生网络请求。 */
		public static final Settings DISABLED =
				new Settings("", "", "", 0.7, 300, 30000, 8, 2);

		/** 只要有地址和模型就能用：本地部署通常不校验 API Key。 */
		public boolean configured() {
			return baseUrl != null && !baseUrl.isBlank()
					&& model != null && !model.isBlank();
		}

		/**
		 * 覆盖 record 的默认实现。
		 *
		 * <p>默认的 {@code toString()} 会把每个分量原样拼进字符串，包括 {@code apiKey}。
		 * 带密钥的类型应该默认安全，而不是靠「以后别把它打进日志」来保证——
		 * 一行 {@code LOG.debug(TurboLog.TAG + "ai = {}", settings)} 就足以泄露。</p>
		 */
		@Override
		public String toString() {
			return "Settings[baseUrl=" + baseUrl
					+ ", apiKey=" + (apiKey == null || apiKey.isEmpty() ? "" : "***")
					+ ", model=" + model
					+ ", temperature=" + temperature
					+ ", maxTokens=" + maxTokens
					+ ", timeoutMs=" + timeoutMs
					+ ", historyTurns=" + historyTurns
					+ ", maxConcurrent=" + maxConcurrent + "]";
		}
	}

	/** 一条对话消息。只区分 user / assistant 两种角色，system 单独存在会话上。 */
	private record Message(String role, String content) {
	}

	/** 会话当前处于哪一步。{@code IDLE} 表示还没发起过请求。 */
	public enum Phase {
		IDLE, WAITING, OK, FAILED
	}

	/** 会话只读展示状态：prompt/reply/error 均为截断后文本（完整内容看日志）；pendingMs 仅 WAITING 有效，costMs 为最近往返耗时。 */
	public record SessionStatus(String name, Phase phase, int historyTurns, boolean hasSystem,
								long pendingMs, long costMs, String prompt, String reply,
								String error, long updatedAt) {
	}

	/** 全量只读快照：configured 表示 baseUrl+model 已配，attempted 区分从没用过与用了但没配；model 未配置为空串。 */
	public record Snapshot(boolean configured, boolean attempted, String model, int inFlight,
						   int maxConcurrent, List<SessionStatus> sessions) {
	}

	/** 一个会话：system 提示 + 历史 + 在途请求 + 最近回复。 */
	private static final class Session {
		String system = "";
		String last = "";
		/** 在途请求 id；非 null 表示该会话忙，新的请求直接失败而不是排队。 */
		String pending;
		/** 只存 user / assistant，system 单独存，不参与裁剪。 */
		final Deque<Message> history = new ArrayDeque<>();

		// 对外可观测状态（HUD / 面板用），只影响展示，不参与请求逻辑
		/** 本次请求提交时刻；{@code 0} 表示没有在途请求。 */
		long pendingSince;
		/** 最近一次请求从提交到有结论的耗时。 */
		long lastCostMs;
		/** 最近一次有结论的时刻（成功或失败都算）。 */
		long lastAt;
		/** 最近一次提问，已截断。 */
		String lastPrompt = "";
		/** 最近一次失败原因；成功时清空。 */
		String lastError = "";
	}

	private final Map<String, Session> sessions = new ConcurrentHashMap<>();
	/** key 为请求 id；完成或取消后移除。{@link #isDone(String)} 就是查这里。 */
	private final Map<String, CompletableFuture<HttpResponse<InputStream>>> inFlight = new ConcurrentHashMap<>();

	/** 会话状态版本（只增不减）：用于快照「变了才重建」；任何改写 session.last 的地方都必须调 {@link #touch()}。 */
	private final AtomicLong stateVersion = new AtomicLong();

	private volatile Supplier<Settings> settingsProvider = () -> Settings.DISABLED;
	/** 是否调用过 {@link #ask}。用来区分「从没用过 AI」和「用了但没配好」。 */
	private volatile boolean attempted;
	private volatile HttpClient http;
	private ExecutorService executor;
	/**
	 * 当前 client 的线程池大小与连接超时，用于判断配置变了要不要重建。
	 *
	 * <p>必须在锁外读（快速路径），所以要和 {@code http} 一起 {@code volatile}：
	 * 否则一个线程看到新 client、另一个看到旧参数，双重检查就失效了。</p>
	 */
	private volatile int poolSize;
	private volatile int connectTimeoutMs;
	private int counter;

	/** 构造时所在的线程，也就是「唯一允许调用 {@link #ask} 的线程」。 */
	private final Thread ownerThread = Thread.currentThread();
	/** 越线程调用的提示只打一次。 */
	private final java.util.concurrent.atomic.AtomicBoolean warnedOffThread =
			new java.util.concurrent.atomic.AtomicBoolean();

	private AiService() {
	}

	public static AiService get() {
		return INSTANCE;
	}

	/**
	 * 注入配置来源。
	 *
	 * <p>用 {@link Supplier} 而不是在这里直接读配置文件：配置可能在模组菜单里被改，
	 * 每次请求都取一次最新值，比缓存一份再想办法失效简单。</p>
	 */
	public void settingsProvider(Supplier<Settings> provider) {
		this.settingsProvider = provider == null ? () -> Settings.DISABLED : provider;
	}

	/** 提交一次请求：仅允许客户端主线程调用（并发上限检查与 put 非原子，靠同步 vm.tick 串行保证）；刻意不加锁，入口做线程自检。返回请求 id，失败返回 null。 */
	public String ask(String sessionKey, String text) {
		if (Thread.currentThread() != ownerThread && warnedOffThread.compareAndSet(false, true)) {
			LOG.warn(TurboLog.TAG + "[ai] ask() 被非主线程调用（{}）：并发上限的「检查 + 占位」不是原子操作，"
					+ "多线程调用会超发，请改回主线程（本警告只出现一次）",
					Thread.currentThread().getName());
		}
		String key = normalize(sessionKey);
		attempted = true;
		Settings settings = settingsProvider.get();
		if (settings == null || !settings.configured()) {
			invalidate(key);
			recordError(key, "未配置：请填写接口地址与模型名");
			LOG.warn(TurboLog.TAG + "[ai] 未配置：请在 config/turbomc.json 里填写 ai.baseUrl 与 ai.model");
			return null;
		}
		String prompt = capPrompt(text == null ? "" : text.trim());
		if (prompt.isEmpty()) {
			invalidate(key);
			recordError(key, "输入为空");
			return null;
		}
		Session session = sessions.computeIfAbsent(key, k -> new Session());

		synchronized (session) {
			// 新一轮开始，上一轮的回复立刻失效：
			// 否则本次失败时，脚本里的「会话 X 的最后回复」会把上一次的答案当成这次的
			session.last = "";
			touch();
			if (session.pending != null) {
				// 排队会让历史顺序与服务端实际处理顺序错开，这里选择直接失败
				session.lastError = "上一轮还没结束";
				session.lastAt = System.currentTimeMillis();
				LOG.warn(TurboLog.TAG + "[ai] 会话「{}」已有在途请求，本次忽略", key);
				return null;
			}
			if (inFlight.size() >= Math.max(1, settings.maxConcurrent())) {
				session.lastError = "并发已满（上限 " + settings.maxConcurrent() + "）";
				session.lastAt = System.currentTimeMillis();
				LOG.warn(TurboLog.TAG + "[ai] 并发已达上限 {}，本次忽略", settings.maxConcurrent());
				return null;
			}
			String id;
			synchronized (this) {
				id = "r" + (++counter);
			}
			session.pending = id;
			session.pendingSince = System.currentTimeMillis();
			session.lastPrompt = prompt;
			session.lastError = "";
			HttpRequest request;
			try {
				request = buildRequest(settings, session, prompt);
			} catch (IllegalArgumentException e) {
				// 地址写错是配置问题，不是网络问题：把原因原样放进 lastError，
				// 否则 HUD 只显示「请求构造失败」，用户不知道该去改哪一项
				session.pending = null;
				session.pendingSince = 0;
				String reason = e.getMessage();
				session.lastError = reason == null || reason.isBlank() ? "请求构造失败" : reason;
				session.lastAt = System.currentTimeMillis();
				LOG.warn(TurboLog.TAG + "[ai] 配置错误：{}", e.toString());
				return null;
			} catch (RuntimeException e) {
				session.pending = null;
				session.pendingSince = 0;
				session.lastError = "请求构造失败";
				session.lastAt = System.currentTimeMillis();
				LOG.warn(TurboLog.TAG + "[ai] 请求构造失败：{}", e.toString());
				return null;
			}
			CompletableFuture<HttpResponse<InputStream>> future;
			try {
				future = client(settings).sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
			} catch (RuntimeException e) {
				session.pending = null;
				session.pendingSince = 0;
				session.lastError = "请求提交失败";
				session.lastAt = System.currentTimeMillis();
				LOG.warn(TurboLog.TAG + "[ai] 请求提交失败：{}", e.toString());
				return null;
			}
			inFlight.put(id, future);
			// 历史轮数在这里（主线程）就固定下来：complete() 跑在 I/O 线程上，
			// 不能再回头去读可变的配置对象
			int historyTurns = settings.historyTurns();
			future.whenComplete((response, error) ->
					complete(id, key, session, prompt, historyTurns, response, error));
			return id;
		}
	}

	/** 请求是否已经有结论（成功、失败、超时、被取消都算）。 */
	public boolean isDone(String requestId) {
		return requestId == null || !inFlight.containsKey(requestId);
	}

	/** 会话状态版本；调用方拿它判断「要不要重建缓存」。 */
	public long version() {
		return stateVersion.get();
	}

	/** 标脏：{@code session.last} 有任何变化后调用。 */
	private void touch() {
		stateVersion.incrementAndGet();
	}

	/** 会话的最近一次成功回复；没有或上一次失败则为空串。 */
	public String reply(String sessionKey) {
		Session session = sessions.get(normalize(sessionKey));
		if (session == null) {
			return "";
		}
		synchronized (session) {
			return session.last == null ? "" : session.last;
		}
	}

	/**
	 * 各会话的最后一条回复：{@code session → reply}，只含有回复的会话。
	 *
	 * <p>远程模式下 {@code aiReply} 是同步 reporter，只能读快照；把整张表带出去，
	 * 客户端按会话名查表，与游戏内 {@link #reply} 同一份数据。</p>
	 */
	public java.util.Map<String, String> replies() {
		java.util.Map<String, String> out = new java.util.HashMap<>();
		for (java.util.Map.Entry<String, Session> entry : sessions.entrySet()) {
			Session session = entry.getValue();
			if (session == null) {
				continue;
			}
			synchronized (session) {
				if (session.last != null && !session.last.isEmpty()) {
					out.put(entry.getKey(), session.last);
				}
			}
		}
		return out;
	}

	/** 清空历史与最近回复，保留 system 提示。 */
	public void reset(String sessionKey) {
		String key = normalize(sessionKey);
		Session session = sessions.get(key);
		if (session == null) {
			return;
		}
		synchronized (session) {
			session.history.clear();
			session.last = "";
			session.lastError = "";
			session.lastCostMs = 0;
			session.lastPrompt = "";
		}
		touch();
	}

	/**
	 * 设置 system 提示。
	 *
	 * <p><b>顺带清空历史</b>：换了人格之后旧对话与新人格互相矛盾，留着只会让模型前后不一。
	 * 这不是顺手做的优化，是刻意的设计——所以单独写在这里，别被"只改一个字段"重构掉。</p>
	 */
	public void system(String sessionKey, String text) {
		Session session = sessions.computeIfAbsent(normalize(sessionKey), k -> new Session());
		synchronized (session) {
			session.system = text == null ? "" : text;
			session.history.clear();
			session.last = "";
			session.lastError = "";
			session.lastCostMs = 0;
			session.lastPrompt = "";
		}
		touch();
	}

	/**
	 * 取消所有在途请求并清空会话。
	 *
	 * <p>切包、停引擎、工程启动失败都要调：回调落在已停止的 VM 上没有意义，而线程池
	 * 里的连接不取消就是泄漏。</p>
	 */
	public void cancelAll() {
		for (Map.Entry<String, CompletableFuture<HttpResponse<InputStream>>> entry : inFlight.entrySet()) {
			CompletableFuture<HttpResponse<InputStream>> future = entry.getValue();
			if (future != null) {
				future.cancel(true);
			}
		}
		inFlight.clear();
		sessions.clear();
		touch();
	}

	/**
	 * 脚本侧等待的帧数上限。
	 *
	 * <p>必须比 HTTP 超时<b>大</b>：{@code __tmcWaitUntil} 到点会自行 resolve、不通知 Java，
	 * 两边相等时脚本会先往下跑而请求还在飞。多给 40 tick（2 秒）留解析与线程调度时间。</p>
	 */
	public int waitLimitTicks() {
		Settings settings = settingsProvider.get();
		int timeout = settings == null ? Settings.DISABLED.timeoutMs() : settings.timeoutMs();
		return Math.max(40, timeout / 50 + 40);
	}

	/** 只读快照聚合（HUD/面板用）：逐会话短锁拷单条记录，不在渲染线程形成长临界区；文本一律截断。 */
	public Snapshot snapshot() {
		Settings settings = settingsProvider.get();
		boolean configured = settings != null && settings.configured();
		long now = System.currentTimeMillis();
		List<SessionStatus> list = new ArrayList<>();
		for (Map.Entry<String, Session> entry : sessions.entrySet()) {
			Session session = entry.getValue();
			synchronized (session) {
				Phase phase;
				if (session.pending != null) {
					phase = Phase.WAITING;
				} else if (session.lastError != null && !session.lastError.isEmpty()) {
					phase = Phase.FAILED;
				} else if (session.lastAt > 0) {
					phase = Phase.OK;
				} else {
					phase = Phase.IDLE;
				}
				long pendingMs = phase == Phase.WAITING && session.pendingSince > 0
						? now - session.pendingSince
						: 0;
				list.add(new SessionStatus(entry.getKey(), phase, session.history.size() / 2,
						!session.system.isBlank(), pendingMs, session.lastCostMs,
						truncate(session.lastPrompt, 80), truncate(session.last, 80),
						truncate(session.lastError, 80), session.lastAt));
			}
		}
		list.sort(Comparator.comparing(SessionStatus::name));
		return new Snapshot(configured, attempted, settings == null ? "" : settings.model(),
				inFlight.size(), settings == null ? 0 : settings.maxConcurrent(), list);
	}

	// 内部

	/** 记一次「请求根本没发出去」的失败原因，供 HUD / 面板显示。 */
	private void recordError(String key, String message) {
		Session session = sessions.computeIfAbsent(key, k -> new Session());
		synchronized (session) {
			session.lastError = message;
			session.lastAt = System.currentTimeMillis();
		}
	}

	/**
	 * 请求结束时的收尾，运行在 HTTP 回调线程上。
	 *
	 * <p>{@code historyTurns} 是发起请求时在<b>主线程</b>读到的值，随回调一起带进来。
	 * 这里不再读 {@code settingsProvider}：那是可变的配置对象，主线程随时可能在改，
	 * 从 I/O 线程读既不保证可见性，也让「这一轮按几轮历史裁剪」取决于回调时机。</p>
	 */
	private void complete(String id, String key, Session session, String prompt, int historyTurns,
						  HttpResponse<InputStream> response, Throwable error) {
		String reply = null;
		String failure;
		// 响应体只读一次，且限量：baseUrl 可配，指向的不一定是 OpenAI——一个错误配置
		// 指向大文件就能把整段内容读进堆。下面所有判断都复用这一份 body。
		String body = null;
		if (error != null) {
			failure = describe(error);
			// 有异常仍可能带着响应（极少见），流不关会占住连接
			closeQuietly(response);
		} else if (response == null) {
			failure = "没有响应";
		} else {
			String readError = null;
			try {
				body = readBody(response);
			} catch (IOException e) {
				readError = e.getMessage() == null ? e.toString() : e.getMessage();
			} catch (RuntimeException e) {
				readError = e.toString();
			}
			if (readError != null) {
				failure = "响应读取失败：" + readError;
			} else if (response.statusCode() / 100 != 2) {
				failure = "HTTP " + response.statusCode() + " " + truncate(body, 200);
			} else {
				try {
					reply = parseContent(body);
					failure = null;
				} catch (RuntimeException e) {
					failure = "响应解析失败：" + e.getMessage();
				}
			}
		}

		long now = System.currentTimeMillis();
		// 2xx 但正文为空：对脚本来说与失败等价（aiReply 拿到空串）。
		// 不能算「成功」——否则 HUD 上是一个绿色 ✓ 加一串空白，比直接报错更难查。
		boolean emptyReply = reply != null && reply.isBlank();
		if (emptyReply) {
			reply = null;
			// finish_reason 是判断「为什么空」的关键：length = token 不够（推理模型常见），
			// content_filter = 被拦截。只写进日志与面板，不长篇堆到 HUD 上
			String finish = finishReason(body);
			failure = "空回复（接口返回 2xx 但 content 为空"
					+ (finish.isEmpty() ? "" : "，finish_reason=" + finish) + "）";
		}
		String reason = reply == null
				? (emptyReply ? "空回复" : shortReason(response, error))
				: "";
		// remove 必须在 finally 里：块内任何 RuntimeException（appendHistory 拿到 null 等）
		// 都会跳过它，而这个 id 一旦留下，脚本侧 ai: 等待永久挂起，还白占一个并发槽位
		try {
			synchronized (session) {
				session.lastCostMs = session.pendingSince > 0 ? now - session.pendingSince : 0;
				session.pendingSince = 0;
				session.lastAt = now;
				session.pending = null;
				if (reply != null) {
					session.last = reply;
					session.lastError = "";
					appendHistory(session, prompt, reply, historyTurns);
				} else {
					// 失败时清空：宁可让脚本拿到空串，也不要它把上一次的旧回复当成这一次的
					session.last = "";
					// 原因要留下来：HUD 与面板靠它回答「为什么没回话」。
					// 存的是短原因（超时 / HTTP 401 / 连接失败），完整异常链只在日志里
					session.lastError = reason == null || reason.isBlank() ? "未知失败" : reason;
					// 取消是切包/停引擎的预期行为，不是故障——照着打 warn 会把真错误淹掉
					if (!isCancellation(error)) {
						LOG.warn(TurboLog.TAG + "[ai] 会话「{}」请求失败：{}", key, failure);
					}
				}
			}
			touch();
		} finally {
			inFlight.remove(id);
		}
	}

	/** 取 {@code choices[0].finish_reason}；读不到返回空串。 */
	private static String finishReason(String body) {
		if (body == null || body.isEmpty()) {
			return "";
		}
		try {
			JsonElement parsed = JsonParser.parseString(body);
			if (!parsed.isJsonObject()) {
				return "";
			}
			JsonArray choices = parsed.getAsJsonObject().getAsJsonArray("choices");
			if (choices == null || choices.isEmpty()) {
				return "";
			}
			JsonElement reason = choices.get(0).getAsJsonObject().get("finish_reason");
			return reason == null || reason.isJsonNull() ? "" : reason.getAsString();
		} catch (RuntimeException e) {
			return "";
		}
	}

	/**
	 * 给界面用的短失败原因。
	 *
	 * <p>完整异常链（{@code CompletionException：java.net.http.HttpTimeoutException: ...}）
	 * 只写日志；HUD 一行放不下，玩家也不需要类名。这里归成几类人话。</p>
	 */
	private static String shortReason(HttpResponse<InputStream> response, Throwable error) {
		if (error != null) {
			if (isCancellation(error)) {
				return "已取消";
			}
			Throwable current = error;
			for (int depth = 0; current != null && depth < 8; depth++) {
				String name = current.getClass().getSimpleName();
				if (name.contains("Timeout")) {
					return "超时";
				}
				if (name.contains("UnknownHost")) {
					return "域名解析失败";
				}
				if (name.contains("SSL") || name.contains("Certificate")) {
					return "TLS 失败";
				}
				if (name.contains("Connect")) {
					return "连接失败";
				}
				current = current.getCause();
			}
			return "请求失败";
		}
		if (response == null) {
			return "没有响应";
		}
		if (response.statusCode() / 100 != 2) {
			return "HTTP " + response.statusCode();
		}
		return "响应解析失败";
	}

	/** 取消会被包装成 {@code CompletionException}，所以要顺着 cause 链找。 */
	private static boolean isCancellation(Throwable error) {
		Throwable current = error;
		for (int depth = 0; current != null && depth < 8; depth++) {
			if (current instanceof java.util.concurrent.CancellationException) {
				return true;
			}
			current = current.getCause();
		}
		return false;
	}

	/**
	 * 追加一轮对话到会话历史。
	 *
	 * @param turns 发起请求时的 {@code historyTurns} 快照；{@code <= 0} 表示不带历史
	 */
	private static void appendHistory(Session session, String prompt, String reply, int turns) {
		if (turns <= 0) {
			// 明确要求「不带历史」：不存，也就没有裁剪问题
			session.history.clear();
			return;
		}
		session.history.addLast(new Message("user", prompt));
		session.history.addLast(new Message("assistant", reply));
		int limit = turns * 2;
		while (session.history.size() > limit) {
			session.history.removeFirst();
		}
	}

	private HttpRequest buildRequest(Settings settings, Session session, String prompt) {
		JsonObject body = new JsonObject();
		body.addProperty("model", settings.model());
		body.addProperty("temperature", settings.temperature());
		body.addProperty("max_tokens", settings.maxTokens());
		// 流式需要逐帧读 buffer 与增量渲染，一期不做；显式写 false 免得网关按默认值行为不一
		body.addProperty("stream", false);

		JsonArray messages = new JsonArray();
		if (!session.system.isBlank()) {
			messages.add(message("system", session.system));
		}
		for (Message m : session.history) {
			messages.add(message(m.role(), m.content()));
		}
		messages.add(message("user", prompt));
		body.add("messages", messages);

		HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint(settings.baseUrl()))
				.timeout(Duration.ofMillis(Math.max(1000, settings.timeoutMs())))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
		if (settings.apiKey() != null && !settings.apiKey().isBlank()) {
			builder.header("Authorization", "Bearer " + settings.apiKey().trim());
		}
		return builder.build();
	}

	private static JsonObject message(String role, String content) {
		JsonObject object = new JsonObject();
		object.addProperty("role", role);
		object.addProperty("content", content);
		return object;
	}

	/** 接受 {@code https://host/v1} 与 {@code https://host/v1/chat/completions} 两种写法。 */
	static URI endpoint(String baseUrl) {
		String base = baseUrl == null ? "" : baseUrl.trim();
		while (base.endsWith("/")) {
			base = base.substring(0, base.length() - 1);
		}
		if (!base.endsWith("/chat/completions")) {
			base = base + "/chat/completions";
		}
		URI uri = URI.create(base);
		// baseUrl 来自配置文件，可被外部编辑。不校验 scheme 的话，file: / jar: 这类地址
		// 会一路走到 HttpClient 才失败，用户看到的是「请求失败」，而原因其实是配置写错。
		String scheme = uri.getScheme();
		if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
			throw new IllegalArgumentException(
					"AI 地址必须是 http/https：" + (scheme == null ? "缺少协议头" : scheme));
		}
		if (uri.getHost() == null || uri.getHost().isEmpty()) {
			throw new IllegalArgumentException("AI 地址缺少主机名：" + base);
		}
		return uri;
	}

	/** 从 OpenAI 兼容响应里取第一段回复。 */
	static String parseContent(String body) {
		JsonElement parsed = JsonParser.parseString(body);
		if (!parsed.isJsonObject()) {
			throw new IllegalStateException("响应不是 JSON 对象");
		}
		JsonObject root = parsed.getAsJsonObject();
		JsonArray choices = root.getAsJsonArray("choices");
		if (choices == null || choices.isEmpty()) {
			throw new IllegalStateException("没有 choices");
		}
		JsonObject first = choices.get(0).getAsJsonObject();
		JsonObject message = first.getAsJsonObject("message");
		if (message == null) {
			throw new IllegalStateException("choices[0] 没有 message");
		}
		JsonElement content = message.get("content");
		if (content == null || content.isJsonNull()) {
			return "";
		}
		return content.getAsString();
	}

	/** 取（必要时重建）HTTP 客户端：按线程池大小与连接超时重建（两者只在 build 时生效）；旧客户端走 shutdown() 不中断在途请求。 */
	private HttpClient client(Settings settings) {
		int wantedPool = Math.max(1, Math.min(MAX_CONCURRENT_LIMIT, settings.maxConcurrent()));
		int wantedConnect = Math.max(1000, settings.timeoutMs());
		HttpClient current = http;
		if (current != null && wantedPool == poolSize && wantedConnect == connectTimeoutMs) {
			return current;
		}
		synchronized (this) {
			if (http != null && wantedPool == poolSize && wantedConnect == connectTimeoutMs) {
				return http;
			}
			ExecutorService previousExecutor = executor;
			HttpClient previousClient = http;
			executor = Executors.newFixedThreadPool(wantedPool, runnable -> {
				Thread thread = new Thread(runnable, "turbomc-ai");
				// 守护线程：冒烟测试结束时不该被它挂住
				thread.setDaemon(true);
				return thread;
			});
			http = HttpClient.newBuilder()
					.connectTimeout(Duration.ofMillis(wantedConnect))
					.executor(executor)
					.build();
			poolSize = wantedPool;
			connectTimeoutMs = wantedConnect;
			// 旧 client 也要收掉，否则每改一次配置就漏一个选择器线程；
			// 用 shutdown() 而不是 close()：close() 会等所有在途请求结束，脚本线程不能卡在这里
			if (previousClient != null) {
				previousClient.shutdown();
			}
			if (previousExecutor != null) {
				previousExecutor.shutdown();
			}
			return http;
		}
	}

	private static String normalize(String sessionKey) {
		String key = sessionKey == null ? "" : sessionKey.trim();
		return key.isEmpty() ? "main" : key;
	}

	/**
	 * 让某个会话的「最后回复」失效。
	 *
	 * <p>失败路径统一走这里。脚本的常见写法是「让会话回应 X」紧接着「说 会话的最后回复」，
	 * 若失败时留着上一轮的答案，玩家会看到答非所问——问新问题，回上一次的话。</p>
	 */
	private void invalidate(String key) {
		Session session = sessions.get(key);
		if (session == null) {
			return;
		}
		synchronized (session) {
			session.last = "";
		}
		touch();
	}

	/** 截断过长的输入；按码点边界切，不留半个代理对。 */
	private static String capPrompt(String prompt) {
		if (prompt.length() <= MAX_PROMPT_CHARS) {
			return prompt;
		}
		int end = MAX_PROMPT_CHARS;
		if (Character.isHighSurrogate(prompt.charAt(end - 1))) {
			end--;
		}
		LOG.warn(TurboLog.TAG + "[ai] 输入过长（{} 字），已截断到 {} 字", prompt.length(), end);
		return prompt.substring(0, end);
	}

	private static String describe(Throwable error) {
		if (error instanceof java.util.concurrent.CancellationException) {
			return "已取消";
		}
		String message = error.getMessage();
		return error.getClass().getSimpleName() + (message == null ? "" : "：" + message);
	}

	/**
	 * 限量读取响应体。
	 *
	 * <p>用 {@code readNBytes(MAX + 1)} 而不是先看 {@code Content-Length}：后者可被服务端
	 * 少报，只有真读才算数。超限时抛异常而不是截断——半截 JSON 只会变成一条更难懂的解析错误。</p>
	 */
	private static String readBody(HttpResponse<InputStream> response) throws IOException {
		try (InputStream in = response.body()) {
			byte[] data = in.readNBytes(MAX_RESPONSE_BYTES + 1);
			if (data.length > MAX_RESPONSE_BYTES) {
				throw new IOException("响应超过 " + MAX_RESPONSE_BYTES + " 字节");
			}
			return new String(data, StandardCharsets.UTF_8);
		}
	}

	/** 异常分支里响应对象仍可能存在；流没被读走就必须显式关，否则占住连接。 */
	private static void closeQuietly(HttpResponse<InputStream> response) {
		if (response == null) {
			return;
		}
		try {
			response.body().close();
		} catch (IOException | RuntimeException ignored) {
			// 关不掉不影响结论
		}
	}

	private static String truncate(String text, int limit) {
		if (text == null) {
			return "";
		}
		String flat = text.replace('\n', ' ').trim();
		return flat.length() <= limit ? flat : flat.substring(0, limit) + "…";
	}
}
