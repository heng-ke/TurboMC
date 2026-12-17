package xyz.turbomc.client.script.runtime;

import java.util.ArrayList;
import java.util.List;

/** 最近聊天的环形缓冲（固定 CAPACITY 条）：供动作层读取而不依赖 ScriptEngine；写入网络线程/读取脚本线程均在锁内，history 返回拷贝。 */
public final class ChatState {
	/** 保留条数。32 条足够覆盖「刚才这几句」，且任何时刻只占 32 个引用。 */
	public static final int CAPACITY = 32;

	private static final Object LOCK = new Object();
	private static final String[] BUFFER = new String[CAPACITY];
	/** 下一个写入位置。 */
	private static int next;
	/** 已存条数，最多 {@link #CAPACITY}。 */
	private static int size;
	/**
	 * 内容版本：每次 {@link #record} / {@link #clear} 自增，只增不减。
	 *
	 * <p>给外部缓存当「变了才重建」的判据（例如 {@code SnapshotPublisher} 每 tick 都要
	 * 一份 chat.history，而它 20 Hz 里绝大多数帧没有变化）。{@code volatile} 是为了让
	 * 写入方（网络线程）的更新对读取方（渲染/主线程）立即可见，不必再抢 LOCK。</p>
	 */
	private static volatile int version;

	private ChatState() {
	}

	/** 记录一条聊天。{@code null} 按空串处理——积木不该拿到 null。 */
	public static void record(String message) {
		String text = message == null ? "" : message;
		synchronized (LOCK) {
			BUFFER[next] = text;
			next = (next + 1) % CAPACITY;
			if (size < CAPACITY) {
				size++;
			}
			version++;
		}
	}

	/** 内容版本；调用方拿它判断「要不要重建缓存」。 */
	public static int version() {
		return version;
	}

	/** 最近一条聊天；从未收到过则为空串。 */
	public static String last() {
		synchronized (LOCK) {
			return size == 0 ? "" : BUFFER[(next - 1 + CAPACITY) % CAPACITY];
		}
	}

	/**
	 * 最近 {@code count} 条聊天，**旧的在前**（可直接按顺序遍历、拼成对话上下文）。
	 *
	 * <p>{@code count} 夹在 1–{@value #CAPACITY}；实际返回条数取 {@code count} 与已存条数的较小值。
	 * 缓冲没满时返回全部已存消息，不会用空串填充。</p>
	 */
	public static List<String> history(int count) {
		int want = Math.max(1, Math.min(CAPACITY, count));
		synchronized (LOCK) {
			int take = Math.min(want, size);
			List<String> out = new ArrayList<>(take);
			for (int i = take; i > 0; i--) {
				out.add(BUFFER[Math.floorMod(next - i, CAPACITY)]);
			}
			return out;
		}
	}

	/** 换工程或停引擎时清空：上一份工程收过的消息不该被下一份读到。 */
	public static void clear() {
		synchronized (LOCK) {
			for (int i = 0; i < CAPACITY; i++) {
				BUFFER[i] = null;
			}
			next = 0;
			size = 0;
			version++;
		}
	}
}
